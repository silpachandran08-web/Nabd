package com.nabd.hms.billing;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.engagement.api.ReferralRewards;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.shared.money.Money;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * COM-059: billing owns the money, so a referral reward is issued here. For each referred patient whose first visit is paid (the visit's invoice is
 * 'paid') engagement decides eligibility and cap (ReferralRewards.qualify); billing then books the reward as a held clinic credit in patient_advances
 * (source referral_reward, expiring after the clinic's expiry days) that the FIN-021 checkout path applies to the patient's next bill. discount and
 * wallet_credit are the configured amount; an add-on is its catalogue price. It is clinic credit only: nothing is paid out and no payment is recorded
 * until the credit is applied. One transaction per attribution (the caller's TenantScope.run), so a failure leaves it waiting for the next hourly sweep.
 */
@Service
class ReferralRewardService {

    private final ReferralRewards rewards;
    private final GatewayRefundRepository advances;
    private final CheckoutRepository checkout;
    private final RegionRules regions;
    private final JdbcTemplate jdbc;
    private final AuditService audit;

    ReferralRewardService(ReferralRewards rewards, GatewayRefundRepository advances, CheckoutRepository checkout, RegionRules regions, JdbcTemplate jdbc, AuditService audit) {
        this.rewards = rewards;
        this.advances = advances;
        this.checkout = checkout;
        this.regions = regions;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<ReferralRewards.Waiting> waiting(int limit) {
        return rewards.waiting(limit);
    }

    /** True when a credit was issued; false when the visit is not paid yet, or the attribution was capped or already decided. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean process(UUID tenantId, ReferralRewards.Waiting w) {
        boolean paid = Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM invoices WHERE tenant_id = ? AND queue_entry_id = ? AND status = 'paid')",
                Boolean.class, tenantId, w.entryId()));
        if (!paid) return false;
        Optional<ReferralRewards.Reward> decided = rewards.qualify(w.attributionId());
        if (decided.isEmpty()) return false;
        ReferralRewards.Reward r = decided.get();
        String currency = regions.region(checkout.findTenantRegion(tenantId).orElse("IN")).currency();
        long amount = r.amountMinor() != null ? r.amountMinor() : addonValue(tenantId, r.addonChargeCode(), currency);
        UUID id = advances.insertReferralCredit(tenantId, r.referrerPatientId(), r.attributionId(), amount, currency, r.expiresAt())
                .orElseGet(() -> advances.referralCreditOf(tenantId, r.attributionId()).orElseThrow());
        rewards.rewarded(r.attributionId(), id);
        audit.record(tenantId, "system", null, "Referral reward", "System", null, "billing.referral_credit_issued", "patient_advance", id, null,
                Map.of("attributionId", r.attributionId().toString(), "rewardType", r.rewardType(), "amountMinor", amount));
        return true;
    }

    /** The free add-on's catalogue price; an unknown or inactive code throws so the whole attribution waits (and the owner can fix the setting). */
    @Transactional(propagation = Propagation.MANDATORY)
    private long addonValue(UUID tenantId, String code, String currency) {
        CheckoutModels.PharmacyChargeRow row = code == null ? null : checkout.findCatalogueCharges(tenantId, List.of(code)).get(code);
        if (row == null || !row.active() || row.baseAmount() == null || row.baseAmount().signum() <= 0) {
            throw new IllegalStateException("The referral add-on charge code is not an active priced charge.");
        }
        return Money.of(row.baseAmount(), currency).amountMinor();
    }
}
