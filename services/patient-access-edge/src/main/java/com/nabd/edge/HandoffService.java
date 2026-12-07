package com.nabd.edge;

import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * ACC-040: while a conversation is in HANDOFF the bot is silent (BookingFlow). Staff give the thread back through here; the
 * next message starts the menu again. StreamConsumer calls this from comms.thread.mode_changed.v1.
 */
@Component
public class HandoffService {

    private final TenantTx tx;

    HandoffService(TenantTx tx) {
        this.tx = tx;
    }

    /** COM-002/COM-030: staff took the thread (comms.thread.mode_changed.v1 mode=human): the bot goes silent from the next message. A
     * conversation that does not exist yet is created in HANDOFF so a patient who messages first is not answered by the bot. */
    public void takeOver(UUID tenantId, String channel, String contactHash) {
        tx.run(tenantId, (j, s) -> j.update("""
                insert into conversations (id, tenant_id, channel, contact_hash, state, expires_at)
                values (?, ?, ?, ?, 'HANDOFF', now() + interval '24 hours')
                on conflict (tenant_id, channel, contact_hash) do update set state = 'HANDOFF',
                       context = case when jsonb_exists(conversations.context, 'lang') then jsonb_build_object('lang', conversations.context->'lang') else '{}'::jsonb end,
                       version = conversations.version + 1, expires_at = now() + interval '24 hours', updated_at = now()""",
                UUID.randomUUID(), tenantId, channel, contactHash));
    }

    /** @return true when the conversation was in HANDOFF and is released */
    public boolean handBack(UUID tenantId, String channel, String contactHash) {
        return tx.run(tenantId, (j, s) -> j.update("""
                update conversations set state = 'START', context = case when jsonb_exists(context, 'lang') then jsonb_build_object('lang', context->'lang') else '{}'::jsonb end,
                       version = version + 1, updated_at = now()
                where tenant_id = ? and channel = ? and contact_hash = ? and state = 'HANDOFF'""", tenantId, channel, contactHash) == 1);
    }
}
