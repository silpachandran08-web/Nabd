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
        takeOver(tenantId, channel, contactHash, 0);
    }

    /** {@code version} is the event's version (Comms' clock millis): a redelivered event older than the last applied one is ignored; 0 = unversioned, always applied. */
    public void takeOver(UUID tenantId, String channel, String contactHash, long version) {
        tx.run(tenantId, (j, s) -> j.update("""
                insert into conversations (id, tenant_id, channel, contact_hash, state, mode_version, expires_at)
                values (?, ?, ?, ?, 'HANDOFF', ?, now() + interval '24 hours')
                on conflict (tenant_id, channel, contact_hash) do update set state = 'HANDOFF',
                       context = case when jsonb_exists(conversations.context, 'lang') then jsonb_build_object('lang', conversations.context->'lang') else '{}'::jsonb end,
                       mode_version = greatest(conversations.mode_version, ?),
                       version = conversations.version + 1, expires_at = now() + interval '24 hours', updated_at = now()
                where ? = 0 or conversations.mode_version < ?""",
                UUID.randomUUID(), tenantId, channel, contactHash, version, version, version, version));
    }

    /** @return true when the conversation was in HANDOFF and is released */
    public boolean handBack(UUID tenantId, String channel, String contactHash) {
        return handBack(tenantId, channel, contactHash, 0);
    }

    public boolean handBack(UUID tenantId, String channel, String contactHash, long version) {
        return tx.run(tenantId, (j, s) -> j.update("""
                update conversations set state = 'START', context = case when jsonb_exists(context, 'lang') then jsonb_build_object('lang', context->'lang') else '{}'::jsonb end,
                       mode_version = greatest(mode_version, ?), version = version + 1, updated_at = now()
                where tenant_id = ? and channel = ? and contact_hash = ? and state = 'HANDOFF' and (? = 0 or mode_version < ?)""",
                version, tenantId, channel, contactHash, version, version) == 1);
    }
}
