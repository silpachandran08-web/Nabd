package com.nabd.edge;

import com.nabd.edge.CoreClient.WaitlistResult;
import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * ACC-027: the waitlist in the chat. {@code wl:j} (from the booking flow when no day is free) joins the doctor's waitlist at Core;
 * a freed-slot offer (scheduling.waitlist.offer_made.v1) goes out with {@code wl:t:<entry id, 32 hex>} (take it) and {@code wl:n:<id>}
 * (no thanks). Core decides every outcome (15-minute expiry, first accept wins); this class only relays it. The offer text holds the date
 * and time only. English copy only (shortcut: ReminderIntent precedent, the other languages come with the template catalogue, COM-020).
 */
@Component
public class WaitlistIntent implements Intent {

    private static final Logger log = LoggerFactory.getLogger(WaitlistIntent.class);
    private static final Duration BUTTON_TTL = Duration.ofHours(1); // Core's 15-minute offer expiry is the real limit
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.ENGLISH);

    private final CoreClient core;
    private final TenantTx tx;
    private final CommsClient comms;
    private final ButtonTokens tokens;
    private final ClinicContent.Provider contents;
    private final Clock clock;

    WaitlistIntent(CoreClient core, TenantTx tx, CommsClient comms, ButtonTokens tokens, ClinicContent.Provider contents, Clock clock) {
        this.core = core;
        this.tx = tx;
        this.comms = comms;
        this.tokens = tokens;
        this.contents = contents;
        this.clock = clock;
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        String a = m.buttonAction();
        if (a == null || !a.startsWith("wl:")) {
            return Optional.empty();
        }
        if (a.equals("wl:j")) {
            return Optional.of(join(c, m));
        }
        if (a.startsWith("wl:t:") || a.startsWith("wl:n:")) {
            return Optional.of(answer(c, m, a.charAt(3) == 't', a.substring(5)));
        }
        return Optional.empty();
    }

    private Outcome join(Conversation c, Message m) {
        String ref = c.context().get("who"), doctor = c.context().get("doctorId");
        if (ref == null || doctor == null) {
            return say(c, "Sorry, we could not add you to the waitlist from here. Please call the clinic.");
        }
        LocalDate today = clock.instant().atZone(ZoneId.of(contents.of(c).profile().timeZone())).toLocalDate();
        WaitlistResult r = core.joinWaitlist(c.tenantId(), idem("join", c, m.messageId(), doctor), ref, UUID.fromString(doctor), today);
        return switch (r.outcome()) {
            case OK -> {
                remember(c, r.waitlistRef(), ref);
                yield say(c, "You are on the waitlist, number " + r.position() + ". If a slot opens we will message you here. Reply quickly: an offer is held for 15 minutes.");
            }
            case DUPLICATE -> say(c, "You are already on the waitlist. We will message you here if a slot opens.");
            default -> say(c, "Sorry, we could not add you to the waitlist. Please call the clinic.");
        };
    }

    private Outcome answer(Conversation c, Message m, boolean take, String ref32) {
        String ref = dashed(ref32); // the button carries 32 hex; Core's path wants a UUID
        Row row = row(c.tenantId(), ref, c.contactHash());
        if (row == null || row.slot == null) {
            return say(c, "That offer is no longer open.");
        }
        if (!take) {
            core.declineWaitlistOffer(c.tenantId(), idem("no", c, m.messageId(), ref), ref, row.patientRef, row.slot);
            return say(c, "No problem. You stay on the waitlist for other slots.");
        }
        WaitlistResult r = core.acceptWaitlistOffer(c.tenantId(), idem("yes", c, m.messageId(), ref), ref, row.patientRef, row.slot);
        return switch (r.outcome()) {
            case OK -> {
                forget(c.tenantId(), ref);
                yield say(c, "Booked: your appointment is confirmed for " + WHEN.format(row.slot.atZone(zone(c))) + ".");
            }
            case EXPIRED -> say(c, "Sorry, that offer has expired. You stay on the waitlist.");
            case TAKEN -> say(c, "Sorry, that slot was already taken. You are still on the waitlist.");
            default -> say(c, "Sorry, we could not book that slot. Please call the clinic.");
        };
    }

    /** offer_made.v1: remembers the slot and sends the offer to the chat the patient joined from. Unknown entries (desk) are ignored. */
    public void onOfferMade(UUID tenantId, String entryRef, Instant slot, Instant expiresAt) {
        record Target(String contact) {
        }
        Target t = tx.run(tenantId, (j, s) -> {
            int n = j.update("update waitlist_chat_entries set slot_start = ?, expires_at = ? where tenant_id = ? and waitlist_ref = ?",
                    Timestamp.from(slot), Timestamp.from(expiresAt), tenantId, entryRef);
            return n == 0 ? null : new Target(j.queryForObject("select contact_hash from waitlist_chat_entries where tenant_id = ? and waitlist_ref = ?",
                    String.class, tenantId, entryRef));
        });
        if (t == null) {
            return;
        }
        String id = entryRef.replace("-", "");
        String text = "A slot has opened: " + WHEN.format(slot.atZone(zoneOf(tenantId))) + ". Tap Take it within 15 minutes to book it.";
        try {
            comms.send(tenantId, "whatsapp", t.contact(), text, List.of(
                    new CommsClient.SignedButton(tokens.issue(tenantId, "wl:t:" + id, BUTTON_TTL), "Take it"),
                    new CommsClient.SignedButton(tokens.issue(tenantId, "wl:n:" + id, BUTTON_TTL), "No thanks")));
        } catch (RuntimeException e) {
            log.warn("waitlist offer not sent for entry {}", entryRef); // Core's expiry moves the offer on
        }
    }

    // ---- storage -------------------------------------------------------------------------------------------------------

    private record Row(String patientRef, Instant slot) {
    }

    private void remember(Conversation c, String ref, String patientRef) {
        tx.run(c.tenantId(), (j, s) -> j.update("""
                insert into waitlist_chat_entries (tenant_id, waitlist_ref, contact_hash, patient_ref) values (?, ?, ?, ?)
                on conflict (tenant_id, waitlist_ref) do nothing""", c.tenantId(), ref, c.contactHash(), patientRef));
    }

    private void forget(UUID tenantId, String ref) {
        tx.run(tenantId, (j, s) -> j.update("delete from waitlist_chat_entries where tenant_id = ? and waitlist_ref = ?", tenantId, dashed(ref)));
    }

    /** The entry of this chat only: another contact's tap on a forwarded button finds nothing. */
    private Row row(UUID tenantId, String ref32, String contactHash) {
        return tx.run(tenantId, (j, s) -> j.query("""
                select patient_ref, slot_start from waitlist_chat_entries where tenant_id = ? and waitlist_ref = ? and contact_hash = ?""",
                (rs, i) -> new Row(rs.getString(1), rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant()),
                tenantId, ref32, contactHash).stream().findFirst().orElse(null));
    }

    private static String dashed(String ref) {
        if (ref.length() != 32) {
            return ref;
        }
        return ref.substring(0, 8) + "-" + ref.substring(8, 12) + "-" + ref.substring(12, 16) + "-" + ref.substring(16, 20) + "-" + ref.substring(20);
    }

    private ZoneId zone(Conversation c) {
        return ZoneId.of(contents.of(c).profile().timeZone());
    }

    private ZoneId zoneOf(UUID tenantId) {
        return ZoneId.of(contents.of(tenantId).profile().timeZone());
    }

    private static String idem(String verb, Conversation c, String messageId, String subject) {
        return UUID.nameUUIDFromBytes(("wl:" + verb + ":" + c.tenantId() + ":" + subject + ":" + (messageId == null ? c.id() : messageId))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private static Outcome say(Conversation c, String text) {
        Map<String, String> ctx = new HashMap<>(c.context());
        return new Outcome(c.state(), ctx, text);
    }
}
