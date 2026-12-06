package com.nabd.hms.organization.setup;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** ADM-029: calendar_profiles and the region defaults it is seeded from. Callers run inside a tenant transaction. */
@Repository
class CalendarProfileRepository {

    record Row(List<String> weekendDays, String breakFrom, String breakTo, boolean showHijri, String hijriVariant, int version) {
    }

    private final JdbcTemplate jdbc;

    CalendarProfileRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Row> find(UUID tenantId) {
        return jdbc.query("SELECT weekend_days, friday_break->>'from', friday_break->>'to', show_hijri, hijri_variant, profile_version FROM calendar_profiles WHERE tenant_id = ?",
                (rs, i) -> new Row(List.of((String[]) rs.getArray(1).getArray()), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getString(5), rs.getInt(6)), tenantId)
                .stream().findFirst();
    }

    /** The region's defaults (version 0 = not saved by the clinic); a region that is not in the table gets no weekend and no Hijri. */
    Row regionDefault(String region) {
        return jdbc.query("SELECT weekend_days, friday_break_default->>'from', friday_break_default->>'to', show_hijri_default FROM regions WHERE code = ?",
                (rs, i) -> new Row(List.of((String[]) rs.getArray(1).getArray()), rs.getString(2), rs.getString(3), rs.getBoolean(4), "umm_al_qura", 0), region)
                .stream().findFirst().orElse(new Row(List.of(), null, null, false, "umm_al_qura", 0));
    }

    /** Upserts and returns the new version. */
    int put(UUID tenantId, List<String> days, String breakFrom, String breakTo, boolean showHijri) {
        return jdbc.queryForObject("""
                INSERT INTO calendar_profiles (tenant_id, weekend_days, friday_break, show_hijri) VALUES (?, ?::text[], CASE WHEN ?::text IS NULL THEN NULL ELSE jsonb_build_object('from', ?::text, 'to', ?::text) END, ?)
                ON CONFLICT (tenant_id) DO UPDATE SET weekend_days = EXCLUDED.weekend_days, friday_break = EXCLUDED.friday_break,
                  show_hijri = EXCLUDED.show_hijri, profile_version = calendar_profiles.profile_version + 1, updated_at = now()
                RETURNING profile_version""", Integer.class, tenantId, days.toArray(new String[0]), breakFrom, breakFrom, breakTo, showHijri);
    }

    /** Provisioning: the region's defaults as the clinic's own row; leaves an existing row alone. */
    void seed(UUID tenantId, Row d) {
        jdbc.update("INSERT INTO calendar_profiles (tenant_id, weekend_days, friday_break, show_hijri) VALUES (?, ?::text[], CASE WHEN ?::text IS NULL THEN NULL ELSE jsonb_build_object('from', ?::text, 'to', ?::text) END, ?) ON CONFLICT (tenant_id) DO NOTHING",
                tenantId, d.weekendDays().toArray(new String[0]), d.breakFrom(), d.breakFrom(), d.breakTo(), d.showHijri());
    }

    void delete(UUID tenantId) {
        jdbc.update("DELETE FROM calendar_profiles WHERE tenant_id = ?", tenantId);
    }
}
