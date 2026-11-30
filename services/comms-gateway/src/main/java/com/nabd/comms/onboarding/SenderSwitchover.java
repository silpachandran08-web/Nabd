package com.nabd.comms.onboarding;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * COM-019: moves a clinic from the shared Nabd number to its own number when that number becomes active. Runs inside the activation
 * transaction (tenant bound, app.sender_admin on), so the move commits with the status change or not at all, and every step is safe to repeat:
 * <ol>
 *   <li>re-point: the clinic's unsent template sends (scheduled or queued) on the shared number now name the new sender. A send already
 *   claimed for the shared number (status 'sending', OutboundClaim) is left alone, so each message goes from exactly one number.
 *   Free-text session replies stay on the number the patient wrote to (their 24h window is on that number);</li>
 *   <li>late replies: the clinic's routes on the shared number end 30 days after the switch (phone_routes.expires_at, InboundRouter);</li>
 *   <li>notice: one 'new number' message per patient active in the last 90 days, BULK lane, deduped by a per-patient idempotency key,
 *   skipping opted-out threads and patients without messaging consent (a missing snapshot counts as no consent, like ConsentSnapshotStore).</li>
 * </ol>
 * STOP state and consent are per clinic, not per number, so they carry over untouched.
 */
public class SenderSwitchover {

    static final Duration LEGACY_ROUTE = Duration.ofDays(30);
    static final Duration ACTIVE_PATIENT = Duration.ofDays(90);
    // shortcut: a thread not linked to a patient (no consent record) gets no notice, as SendGate would refuse it; revisit if unlinked numbers matter
    // shortcut: template copy and per-patient language are not in the catalogue yet ('en' for all), add a catalogue entry before go-live
    static final String NOTICE_TEMPLATE = "clinic_new_number";
    private static final String SHARED = "(SELECT id FROM sender_accounts WHERE kind = 'SHARED')";

    public record Moved(int repointed, int routes, int notices) {}

    private final JdbcTemplate jdbc;

    public SenderSwitchover(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Caller's transaction must have app.tenant_id = tenantId and app.sender_admin = 'on'. */
    public Moved run(UUID tenantId, UUID newSender, Instant at) {
        Timestamp now = Timestamp.from(at);
        int repointed = jdbc.update("UPDATE outbound_messages SET sender_account_id = ?, updated_at = ? WHERE tenant_id = ? AND channel = 'whatsapp' "
                + "AND status IN ('scheduled','queued') AND free_text_enc IS NULL AND (sender_account_id IS NULL OR sender_account_id IN " + SHARED + ")",
                newSender, now, tenantId);
        int routes = jdbc.update("UPDATE phone_routes SET expires_at = ? WHERE tenant_id = ? AND expires_at IS NULL AND sender_account_id IN " + SHARED,
                Timestamp.from(at.plus(LEGACY_ROUTE)), tenantId);
        int notices = jdbc.update("INSERT INTO outbound_messages (id, tenant_id, channel, sender_account_id, patient_ref, to_address_enc, to_hash, template_name, "
                + "language, priority, status, idempotency_key, created_at, updated_at) "
                + "SELECT gen_random_uuid(), tenant_id, 'whatsapp', ?, patient_ref, phone_enc, phone_hash, ?, 'en', 'bulk', 'queued', k, ?, ? FROM ("
                + "  SELECT DISTINCT ON (k) t.*, 'com019:new-number:' || t.patient_ref AS k FROM inbox_threads t "
                + "  WHERE t.tenant_id = ? AND t.last_inbound_at >= ? AND NOT t.opted_out "
                + "  AND EXISTS (SELECT 1 FROM channel_consent_snapshot c WHERE c.tenant_id = t.tenant_id AND c.patient_ref = t.patient_ref "
                + "              AND c.purpose = 'messaging' AND c.granted) "
                + "  ORDER BY k, t.last_inbound_at DESC) p "
                + "ON CONFLICT (tenant_id, idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING",
                newSender, NOTICE_TEMPLATE, now, now, tenantId, Timestamp.from(at.minus(ACTIVE_PATIENT)));
        jdbc.update("UPDATE sender_accounts SET switched_over_at = coalesce(switched_over_at, ?), switchover_notices = coalesce(switchover_notices, 0) + ? WHERE id = ?",
                now, notices, newSender);
        return new Moved(repointed, routes, notices);
    }
}
