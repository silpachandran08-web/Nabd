package com.nabd.comms.sender;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

/**
 * COM-017: which sender does the next notification of a clinic leave from? Its own number once that number is 'active'; until then (pending,
 * verifying, restricted, none at all) the shared Nabd number. Evaluated on every send, so activation takes effect with the very next message.
 */
@Component
public class SenderSelector {

    public record Selected(UUID senderAccountId, String kind) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public SenderSelector(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** Empty only when no shared sender exists either (nothing can be sent). */
    public Optional<Selected> forTenant(UUID tenantId) {
        return tx.execute(st -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
            // RLS shows this clinic's own rows and the SHARED rows; 'TENANT' sorts after 'SHARED', so order by kind DESC puts an active own number first
            return jdbc.query("SELECT id, kind FROM sender_accounts WHERE status = 'active' AND (kind = 'SHARED' OR tenant_id = ?) ORDER BY kind DESC, created_at LIMIT 1",
                    (rs, i) -> new Selected(rs.getObject(1, UUID.class), rs.getString(2)), tenantId).stream().findFirst();
        });
    }
}
