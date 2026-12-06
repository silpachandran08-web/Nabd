package com.nabd.edge;

import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * ADM-053: the tag of the clinic's click-to-WhatsApp link ("CMP-IG-Oct" as the first message), held up to 7 days. The patient's next booking carries it to Core, which
 * stamps it on the appointment only if the clinic created that tag (an unknown tag is ignored there), and it is forgotten once a booking was made.
 */
@Component
public class CampaignCaptures {

    private final TenantTx tx;

    CampaignCaptures(TenantTx tx) {
        this.tx = tx;
    }

    public void save(UUID tenantId, String contactHash, String tag) {
        tx.run(tenantId, (j, s) -> j.update("""
                insert into campaign_captures (tenant_id, contact_hash, tag) values (?, ?, ?)
                on conflict (tenant_id, contact_hash) do update set tag = excluded.tag, expires_at = now() + interval '7 days'""", tenantId, contactHash, tag));
    }

    Optional<String> find(UUID tenantId, String contactHash) {
        return tx.run(tenantId, (j, s) -> j.query("select tag from campaign_captures where tenant_id = ? and contact_hash = ? and expires_at > now()",
                (rs, i) -> rs.getString(1), tenantId, contactHash).stream().findFirst());
    }

    void forget(UUID tenantId, String contactHash) {
        tx.run(tenantId, (j, s) -> j.update("delete from campaign_captures where tenant_id = ? and contact_hash = ?", tenantId, contactHash));
    }
}
