package com.nabd.comms.send;

import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.provider.Provider;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

/**
 * COM-019: the atomic claim a SenderLoop makes before it hands a message to the provider (its requestOf). One row-locked UPDATE moves the
 * message to 'sending' only if it still names this loop's sender, so a send in flight when a clinic switches numbers goes once, from the
 * number that claimed it, and a message re-pointed by SenderSwitchover is skipped by the shared loop and sent by the clinic's own one.
 * 'sending' is claimable again by the same sender so a transient retry goes out. Returns null (SenderLoop skips) when the row is gone,
 * already sent, or belongs to another sender.
 */
public class OutboundClaim {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FieldCrypto crypto;
    private final Clock clock;
    private final com.nabd.comms.sender.ButtonTokens buttons; // COM-043: null = reminders go out without buttons

    public OutboundClaim(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, Clock clock) {
        this(jdbc, tx, crypto, clock, null);
    }

    /** COM-043: with {@code buttons}, an appointment reminder carries Confirm / Reschedule / Cancel quick replies signed for the claimed message's clinic. */
    public OutboundClaim(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, Clock clock, com.nabd.comms.sender.ButtonTokens buttons) {
        this.buttons = buttons;
        this.jdbc = jdbc;
        this.tx = tx;
        this.crypto = crypto;
        this.clock = clock;
    }

    public Provider.OutboundRequest claim(UUID senderId, LaneScheduler.Item it) {
        return tx.execute(st -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, it.tenantId().toString());
            // a plain UPDATE (no join) so a concurrent re-point is re-checked on the locked row
            var row = jdbc.query("UPDATE outbound_messages SET status = 'sending', last_attempt_at = ?, updated_at = ? WHERE id = ? AND channel = 'whatsapp' "
                            + "AND status IN ('queued','sending') AND sender_account_id = ? RETURNING to_address_enc, template_name, language, params_enc, priority",
                    (rs, i) -> new Object[]{rs.getBytes(1), rs.getString(2), rs.getString(3), rs.getBytes(4), rs.getString(5)}, Timestamp.from(clock.instant()), Timestamp.from(clock.instant()), it.messageId(), senderId);
            if (row.isEmpty()) {
                return null;
            }
            String phoneNumberId = jdbc.queryForObject("SELECT phone_number_id FROM sender_accounts WHERE id = ?", String.class, senderId);
            byte[] paramsEnc = (byte[]) row.get(0)[3];
            List<String> params = paramsEnc == null ? List.of() : JSON.readValue(crypto.decrypt(paramsEnc), new TypeReference<List<String>>() { });
            String template = (String) row.get(0)[1];
            Provider.OutboundRequest req = Provider.OutboundRequest.of(it.messageId(), phoneNumberId, crypto.decrypt((byte[]) row.get(0)[0]), template, (String) row.get(0)[2], params,
                    "OTP".equalsIgnoreCase((String) row.get(0)[4]) && params.size() == 1);
            String appointment = Provider.OutboundRequest.appointmentRef(template, params);
            if (buttons == null || appointment == null) {
                return req;
            }
            // the tenant comes from the queued message, never from the text; the Edge (ACC-041) reads these action ids
            return req.withButtons(java.util.List.of(buttons.issue(it.tenantId(), "confirm:" + appointment), buttons.issue(it.tenantId(), "resched:" + appointment),
                    buttons.issue(it.tenantId(), "cancel:" + appointment)));
        });
    }
}
