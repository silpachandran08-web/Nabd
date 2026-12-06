package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Referrals;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** FIN-034: referral sources, fee rules and the by-referrer aggregate. The tenant is bound by the caller's transaction (RLS); every query also names it. */
@Repository
class ReferralSourceRepository {

    /** One referrer's totals in a window; percent/fixedMinor are the referrer's fee rule, if any. */
    record Agg(UUID id, String kind, String name, long visits, long billedVisits, long revenueMinor, BigDecimal percent, Long fixedMinor) {
    }

    private final JdbcTemplate jdbc;

    ReferralSourceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The market flag lives in master (platform table, no RLS). Absent row = off. */
    boolean flagOn(String regionCode, String flag) {
        if (regionCode == null) return false;
        return jdbc.queryForList("SELECT enabled FROM master.market_compliance_flags WHERE region_code = ? AND flag_code = ?", Boolean.class, regionCode, flag)
                .stream().anyMatch(Boolean.TRUE::equals);
    }

    List<Referrals.Source> sources(UUID tenantId) {
        return jdbc.query("SELECT id, kind, name, external_doctor_ref, active FROM referral_sources WHERE tenant_id = ? AND active ORDER BY kind, name, id",
                (rs, n) -> new Referrals.Source(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("name"), rs.getString("external_doctor_ref"),
                        rs.getBoolean("active")), tenantId);
    }

    Referrals.Source insertSource(UUID tenantId, Referrals.SourceRequest r, UUID by) {
        UUID id = jdbc.queryForObject("INSERT INTO referral_sources (tenant_id, kind, name, external_doctor_ref, created_by) VALUES (?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, r.kind(), r.name().trim(), r.externalDoctorRef(), by);
        return new Referrals.Source(id, r.kind(), r.name().trim(), r.externalDoctorRef(), true);
    }

    boolean sourceExists(UUID tenantId, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM referral_sources WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, id));
    }

    Optional<Referrals.FeeRule> feeRule(UUID tenantId, UUID referrerId) {
        return jdbc.query("SELECT referrer_id, percent, fixed_minor FROM referral_fee_rules WHERE tenant_id = ? AND referrer_id = ?",
                (rs, n) -> new Referrals.FeeRule(rs.getObject("referrer_id", UUID.class), rs.getBigDecimal("percent"), (Long) rs.getObject("fixed_minor")),
                tenantId, referrerId).stream().findFirst();
    }

    List<Referrals.FeeRule> feeRules(UUID tenantId) {
        return jdbc.query("SELECT referrer_id, percent, fixed_minor FROM referral_fee_rules WHERE tenant_id = ? ORDER BY referrer_id",
                (rs, n) -> new Referrals.FeeRule(rs.getObject("referrer_id", UUID.class), rs.getBigDecimal("percent"), (Long) rs.getObject("fixed_minor")), tenantId);
    }

    void upsertFeeRule(UUID tenantId, UUID referrerId, BigDecimal percent, Long fixedMinor, UUID by) {
        jdbc.update("INSERT INTO referral_fee_rules (tenant_id, referrer_id, percent, fixed_minor, updated_by) VALUES (?,?,?,?,?) "
                + "ON CONFLICT (tenant_id, referrer_id) DO UPDATE SET percent = EXCLUDED.percent, fixed_minor = EXCLUDED.fixed_minor, "
                + "updated_by = EXCLUDED.updated_by, updated_at = now()", tenantId, referrerId, percent, fixedMinor, by);
    }

    /** Visits (queue entries of the window with a referral source) and the billed total of their invoices (not void or cancelled), per referrer. */
    List<Agg> aggregate(UUID tenantId, LocalDate from, LocalDate to, UUID doctorId) {
        return jdbc.query("""
                SELECT s.id, s.kind, s.name, COUNT(DISTINCT q.id) AS visits, COUNT(DISTINCT i.id) AS billed_visits,
                       COALESCE(SUM(i.total_minor), 0) AS revenue, r.percent, r.fixed_minor
                FROM queue_entries q
                JOIN referral_sources s ON s.tenant_id = q.tenant_id AND s.id = q.referral_source_id
                LEFT JOIN invoices i ON i.tenant_id = q.tenant_id AND i.queue_entry_id = q.id AND i.status NOT IN ('void', 'cancelled')
                LEFT JOIN referral_fee_rules r ON r.tenant_id = q.tenant_id AND r.referrer_id = s.id
                WHERE q.tenant_id = ? AND q.queue_date BETWEEN ? AND ? AND (?::uuid IS NULL OR q.doctor_id = ?)
                GROUP BY s.id, s.kind, s.name, r.percent, r.fixed_minor
                ORDER BY revenue DESC, s.name, s.id
                """, (rs, n) -> new Agg(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("name"), rs.getLong("visits"),
                        rs.getLong("billed_visits"), rs.getLong("revenue"), rs.getBigDecimal("percent"), (Long) rs.getObject("fixed_minor")),
                tenantId, from, to, doctorId, doctorId);
    }
}
