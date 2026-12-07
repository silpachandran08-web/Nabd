package com.nabd.hms.billing;

import com.nabd.hms.billing.ReferralSourceRepository.Agg;
import com.nabd.hms.billing.dto.Payouts;
import com.nabd.hms.billing.dto.Referrals;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * FIN-034: referral sources (everyone), the revenue-by-referrer report (owner) and referral-fee rules. Fee rules, fees in the report and the fee
 * section of a statement exist only where the tenant's market has the control-plane flag referral_fees_allowed on; a missing flag row is off, and
 * every fee path then answers 403 FEATURE_DISABLED_BY_COMPLIANCE or leaves the fee out. Fee = percent of the billed revenue of the referrer's visits,
 * or a fixed amount per billed visit (rounded half-up); what the fee is based on is a product decision still open (DEC-43).
 */
@Service
public class ReferralSourceService {

    public static final String FLAG = "referral_fees_allowed";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final ReferralSourceRepository repo;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final com.nabd.hms.platform.api.ComplianceFlags flags;

    ReferralSourceService(ReferralSourceRepository repo, TenantContext tenantContext, ClinicClock clock, ActorDirectory actors, AuditService audit,
                          com.nabd.hms.platform.api.ComplianceFlags flags) {
        this.flags = flags;
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.actors = actors;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    boolean feesAllowed(UUID tenantId) {
        return flags.enabled(clock.region(tenantId), FLAG);
    }

    private void requireFeesAllowed(UUID tenantId) {
        if (!feesAllowed(tenantId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "feature-disabled-by-compliance", "FEATURE_DISABLED_BY_COMPLIANCE",
                    "Referral fees are not available in your market.", Map.of("code", "FEATURE_DISABLED_BY_COMPLIANCE"));
        }
    }

    // ---- sources ----

    @Transactional(readOnly = true)
    public Referrals.SourceList sources() {
        return new Referrals.SourceList(repo.sources(tenantContext.current()));
    }

    @Transactional
    public Referrals.Source createSource(UUID staffId, String ip, Referrals.SourceRequest req) {
        UUID tenantId = tenantContext.current();
        Referrals.Source s = repo.insertSource(tenantId, req, staffId);
        record(tenantId, staffId, ip, "billing.referral_source_created", "referral_source", s.id(), Map.of("kind", s.kind()));
        return s;
    }

    // ---- report ----

    @Transactional(readOnly = true)
    public Referrals.Report report(UUID staffId, LocalDate from, LocalDate to) {
        UUID tenantId = tenantContext.current();
        requireOwner(tenantId, staffId);
        if (from == null || to == null || to.isBefore(from) || from.plusDays(366).isBefore(to)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "from and to are required, to not before from, at most one year.");
        }
        boolean fees = feesAllowed(tenantId);
        return new Referrals.Report(repo.aggregate(tenantId, from, to, null).stream()
                .map(a -> new Referrals.ReportItem(a.id(), a.kind(), a.name(), a.visits(), a.revenueMinor(), fees ? fee(a) : null)).toList());
    }

    /** The fee section of a statement: null when the market flag is off (the section does not exist), else the doctor's referrers of the month with a rule. */
    @Transactional(readOnly = true)
    public List<Referrals.FeeLine> statementFees(Payouts.Statement st) {
        UUID tenantId = tenantContext.current();
        if (!feesAllowed(tenantId)) return null;
        YearMonth m = YearMonth.parse(st.period());
        return repo.aggregate(tenantId, m.atDay(1), m.atEndOfMonth(), st.doctorId()).stream().filter(a -> fee(a) != null)
                .map(a -> new Referrals.FeeLine(a.id(), a.name(), a.visits(), a.revenueMinor(), fee(a))).toList();
    }

    private static Long fee(Agg a) {
        if (a.percent() != null) return BigDecimal.valueOf(a.revenueMinor()).multiply(a.percent()).divide(HUNDRED, 0, RoundingMode.HALF_UP).longValueExact();
        if (a.fixedMinor() != null) return Math.multiplyExact(a.fixedMinor(), a.billedVisits());
        return null;
    }

    // ---- fee rules (compliance-flagged) ----

    @Transactional(readOnly = true)
    public Referrals.FeeRuleList feeRules(UUID staffId) {
        UUID tenantId = tenantContext.current();
        requireFeesAllowed(tenantId);
        requireOwner(tenantId, staffId);
        return new Referrals.FeeRuleList(repo.feeRules(tenantId));
    }

    @Transactional
    public Referrals.FeeRule setFeeRule(UUID staffId, String ip, UUID referrerId, Referrals.FeeRuleRequest req) {
        UUID tenantId = tenantContext.current();
        requireFeesAllowed(tenantId);
        requireOwner(tenantId, staffId);
        if (!repo.sourceExists(tenantId, referrerId)) throw ApiException.notFound("Referrer not found.");
        if ((req.percent() == null) == (req.fixedMinor() == null)) throw bad("Give exactly one of percent and fixedMinor.");
        if (req.percent() != null && (req.percent().signum() < 0 || req.percent().compareTo(HUNDRED) > 0 || req.percent().scale() > 2)) throw bad("percent is 0 to 100 with at most 2 decimals.");
        if (req.fixedMinor() != null && req.fixedMinor() < 0) throw bad("fixedMinor cannot be negative.");
        repo.upsertFeeRule(tenantId, referrerId, req.percent(), req.fixedMinor(), staffId);
        record(tenantId, staffId, ip, "billing.referral_fee_rule_set", "referral_fee_rule", referrerId,
                Map.of("referrerId", referrerId, "percent", String.valueOf(req.percent()), "fixedMinor", String.valueOf(req.fixedMinor())));
        return repo.feeRule(tenantId, referrerId).orElseThrow();
    }

    private void requireOwner(UUID tenantId, UUID staffId) {
        String role = actors.findActor(tenantId, staffId).map(ActorDirectory.Actor::role).orElse("");
        if (!PayoutService.OWNER_ROLE.equals(role)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "owner-required", "Owner only", "Only the owner can see revenue by referrer or manage referral fees.", Map.of("code", "OWNER_REQUIRED"));
        }
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, String entity, UUID id, Map<String, Object> after) {
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElse(new ActorDirectory.Actor(staffId, "Unknown", "Unknown", false));
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, action, entity, id, null, after);
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
