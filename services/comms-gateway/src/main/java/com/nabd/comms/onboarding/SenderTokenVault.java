package com.nabd.comms.onboarding;

import com.nabd.comms.inbox.FieldCrypto;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * COM-017: the secret store for sender tokens. sender_accounts keeps only the reference; the sealed value (AES-256-GCM) is in sender_secrets,
 * readable only under the sender_admin switch, and is opened here and nowhere else. Also implements the factory's Secrets port, so the
 * per-sender Meta client built by SenderClientFactory gets the clinic's own token.
 * shortcut: a sealed table, not a cloud secret manager; swap {@link #put} and {@link #get} when one exists.
 */
public class SenderTokenVault implements com.nabd.comms.sender.SenderClientFactory.Secrets {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FieldCrypto crypto;

    public SenderTokenVault(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.crypto = crypto;
    }

    public static String tokenRef(UUID senderId) {
        return "comms/sender/" + senderId + "/token";
    }

    public static String pinRef(UUID senderId) {
        return "comms/sender/" + senderId + "/pin";
    }

    /** Inserts or replaces (rotation); joins the caller's transaction when there is one. */
    public void put(UUID senderId, String ref, String value) {
        tx.executeWithoutResult(st -> {
            admin();
            jdbc.update("INSERT INTO sender_secrets (ref, sender_account_id, sealed) VALUES (?,?,?) "
                    + "ON CONFLICT (ref) DO UPDATE SET sealed = EXCLUDED.sealed, rotated_at = now()", ref, senderId, crypto.encrypt(value));
        });
    }

    @Override
    public String get(String ref) {
        return tx.execute(st -> {
            admin();
            return jdbc.queryForList("SELECT sealed FROM sender_secrets WHERE ref = ?", byte[].class, ref).stream().findFirst().map(crypto::decrypt)
                    .orElseThrow(() -> new IllegalStateException("no secret for ref " + ref));
        });
    }

    private void admin() {
        jdbc.queryForObject("SELECT set_config('app.sender_admin', 'on', true)", String.class);
    }
}
