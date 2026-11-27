package com.nabd.comms.sender;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

/**
 * COM-017: an inbound webhook names the phone_number_id it arrived on. A clinic's own number belongs to that clinic: the answer is one indexed
 * lookup (phone_number_id is UNIQUE) and none of the shared-number heuristics run. Only a message on a SHARED sender goes through {@link InboundRouter}.
 */
public class PhoneNumberRouter {

    /** Routing label of a decision made by the number alone. */
    public static final String BY_SENDER = "sender";

    record Target(UUID senderAccountId, String kind, UUID tenantId, String status) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final InboundRouter shared;

    public PhoneNumberRouter(JdbcTemplate jdbc, TransactionTemplate tx, InboundRouter shared) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.shared = shared;
    }

    public InboundRouter.Decision route(String phoneNumberId, byte[] phoneHash, String buttonPayload) {
        Optional<Target> t = lookup(phoneNumberId);
        if (t.isEmpty() || "disabled".equals(t.get().status())) {
            return new InboundRouter.NoRoute();
        }
        if ("TENANT".equals(t.get().kind())) {
            return new InboundRouter.Routed(t.get().tenantId(), BY_SENDER);
        }
        return tx.execute(st -> shared.route(t.get().senderAccountId(), phoneHash, buttonPayload));
    }

    Optional<Target> lookup(String phoneNumberId) {
        return tx.execute(st -> {
            jdbc.queryForObject("SELECT set_config('app.route_lookup', 'on', true)", String.class); // SELECT-only policy, see V43
            return jdbc.query("SELECT id, kind, tenant_id, status FROM sender_accounts WHERE phone_number_id = ?",
                    (rs, i) -> new Target(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4)), phoneNumberId).stream().findFirst();
        });
    }
}
