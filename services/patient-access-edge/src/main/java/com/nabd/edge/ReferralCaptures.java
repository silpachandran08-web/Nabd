package com.nabd.edge;

import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * COM-059: a friend's referral code from the first chat message ("REF-ABC1234" from the wa.me link), held for 7 days until the new patient's registration
 * finishes; then Core records the attribution (it refuses self-referral, staff and existing patients, which the patient never hears about).
 */
@Component
public class ReferralCaptures {

    private final TenantTx tx;
    private final CoreClient core;

    ReferralCaptures(TenantTx tx, CoreClient core) {
        this.tx = tx;
        this.core = core;
    }

    public void save(UUID tenantId, String contactHash, String code) {
        tx.run(tenantId, (j, s) -> j.update("""
                insert into referral_captures (tenant_id, contact_hash, code) values (?, ?, ?)
                on conflict (tenant_id, contact_hash) do update set code = excluded.code, expires_at = now() + interval '7 days'""", tenantId, contactHash, code));
    }

    Optional<String> find(UUID tenantId, String contactHash) {
        return tx.run(tenantId, (j, s) -> j.query("select code from referral_captures where tenant_id = ? and contact_hash = ? and expires_at > now()",
                (rs, i) -> rs.getString(1), tenantId, contactHash).stream().findFirst());
    }

    /** Registration just created the patient: relay the captured code (if any) to Core, then forget it. A Core outage throws, so the step is retried with the code still held. */
    public void recordFor(UUID tenantId, String contactHash, String patientRef, String idempotencyKey) {
        Optional<String> code = find(tenantId, contactHash);
        if (code.isEmpty()) {
            return;
        }
        core.recordReferral(tenantId, code.get(), patientRef, idempotencyKey);
        tx.run(tenantId, (j, s) -> j.update("delete from referral_captures where tenant_id = ? and contact_hash = ?", tenantId, contactHash));
    }
}
