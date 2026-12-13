package com.nabd.edge;

import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * ACC-006: staff moved or blocked a booking and sent the patient up to three other times (scheduling.booking.routed.v1 with offerKind
 * "change"). The offer goes to the chat that holds the appointment as buttons {@code co:<offer id, 32 hex>:<epoch>}; a tap books it at Core
 * (which cancels the old booking with reason clinic_initiated). Core decides every outcome; a taken time is answered with the remaining offered
 * times in the same message. Texts hold dates and times only. English copy only (shortcut: WaitlistIntent precedent, COM-020 brings the catalogue).
 * shortcut: the chat is found through visit_notification_state, so only bookings this Edge tracks (reminder taps) are reached; any other
 * patient stays on Core's callback list. Upgrade when the booking flow records appointment -> chat.
 */
@Component
public class ChangeOfferIntent implements Intent {

    private static final Logger log = LoggerFactory.getLogger(ChangeOfferIntent.class);
    private static final Duration BUTTON_TTL = Duration.ofHours(2); // Core's offer lives 2 h
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.ENGLISH); // 16 chars: fits a 20-char button

    private final CoreClient core;
    private final TenantTx tx;
    private final CommsClient comms;
    private final ButtonTokens tokens;
    private final ClinicContent.Provider contents;

    ChangeOfferIntent(CoreClient core, TenantTx tx, CommsClient comms, ButtonTokens tokens, ClinicContent.Provider contents) {
        this.core = core;
        this.tx = tx;
        this.comms = comms;
        this.tokens = tokens;
        this.contents = contents;
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        String a = m.buttonAction();
        if (a == null || !a.startsWith("co:")) {
            return Optional.empty();
        }
        String[] p = a.split(":");
        if (p.length != 3) {
            return Optional.empty();
        }
        Instant slot;
        try {
            slot = Instant.ofEpochSecond(Long.parseLong(p[2]));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        String ref = dashed(p[1]);
        List<Instant> open = slots(c.tenantId(), ref, c.contactHash()); // the offer of this chat only
        if (open == null || !open.contains(slot)) {
            return Optional.of(say(c, "That offer is no longer open."));
        }
        String key = UUID.nameUUIDFromBytes(("co:" + c.tenantId() + ":" + ref + ":" + slot + ":" + (m.messageId() == null ? c.id() : m.messageId()))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        CoreClient.ChangeAccept r = core.acceptChangeOffer(c.tenantId(), key, ref, slot);
        return Optional.of(switch (r.outcome()) {
            case "OK" -> {
                forget(c.tenantId(), ref);
                yield say(c, "Booked: your new appointment is confirmed for " + WHEN.format(slot.atZone(zone(c.tenantId()))) + ". The old one is cancelled.");
            }
            case "TAKEN" -> retaken(c, ref, open, slot, r.next());
            default -> {
                forget(c.tenantId(), ref);
                yield say(c, "Sorry, that offer is no longer open. Please call the clinic.");
            }
        });
    }

    /** The picked time was lost: the same message offers the times of the original offer that are still open as new buttons. */
    private Outcome retaken(Conversation c, String ref, List<Instant> open, Instant taken, Instant next) {
        List<Instant> left = new ArrayList<>(open);
        left.remove(taken);
        // RC8-D3 (REV-CODE-8b M1): never offer Core's nextAlternative: Core's accept() only takes slots of the original offer (400 otherwise).
        if (left.isEmpty()) {
            forget(c.tenantId(), ref);
            return say(c, "Sorry, that time was just taken and no other time is free. Please call the clinic.");
        }
        store(c.tenantId(), ref, c.contactHash(), left);
        Map<String, String> ctx = new HashMap<>(c.context());
        return new Outcome(c.state(), ctx, "Sorry, that time was just taken. Please pick another.", buttons(c.tenantId(), ref, left).stream()
                .map(b -> new FlowHandler.Button(b.action(), b.title())).toList());
    }

    /** scheduling.booking.routed.v1 offerKind=change: sends the offer to the chat that holds the appointment; false when no chat is known. */
    public boolean onOffer(UUID tenantId, String appointmentRef, String offerRef, List<Instant> slots) {
        if (slots.isEmpty()) {
            return false;
        }
        String contact = tx.run(tenantId, (j, s) -> j.query("select contact_hash from visit_notification_state where tenant_id = ? and appointment_ref = ?",
                (rs, i) -> rs.getString(1), tenantId, appointmentRef).stream().findFirst().orElse(null));
        if (contact == null) {
            return false; // no WhatsApp chat on record: the desk keeps the row on its callback list
        }
        store(tenantId, offerRef, contact, slots);
        try {
            comms.send(tenantId, "whatsapp", contact, "Your appointment has to move. Please pick one of these times.", buttons(tenantId, offerRef, slots).stream()
                    .map(b -> new CommsClient.SignedButton(tokens.issue(tenantId, b.action(), BUTTON_TTL), b.title())).toList());
            return true;
        } catch (RuntimeException e) {
            log.warn("change offer not sent for appointment {}", appointmentRef); // Core's offer expiry and the callback list cover it
            return false;
        }
    }

    private record Btn(String action, String title) {
    }

    private List<Btn> buttons(UUID tenantId, String ref, List<Instant> slots) {
        ZoneId z = zone(tenantId);
        return slots.stream().limit(3).map(s -> new Btn("co:" + ref.replace("-", "") + ":" + s.getEpochSecond(), WHEN.format(s.atZone(z)))).toList();
    }

    private void store(UUID tenantId, String ref, String contact, List<Instant> slots) {
        String joined = String.join(",", slots.stream().map(Instant::toString).toList());
        tx.run(tenantId, (j, s) -> j.update("""
                insert into change_offer_chat (tenant_id, offer_ref, contact_hash, slots) values (?, ?, ?, ?)
                on conflict (tenant_id, offer_ref) do update set contact_hash = excluded.contact_hash, slots = excluded.slots""",
                tenantId, ref, contact, joined));
    }

    private void forget(UUID tenantId, String ref) {
        tx.run(tenantId, (j, s) -> j.update("delete from change_offer_chat where tenant_id = ? and offer_ref = ?", tenantId, ref));
    }

    private List<Instant> slots(UUID tenantId, String ref, String contact) {
        String v = tx.run(tenantId, (j, s) -> j.query("select slots from change_offer_chat where tenant_id = ? and offer_ref = ? and contact_hash = ?",
                (rs, i) -> rs.getString(1), tenantId, ref, contact).stream().findFirst().orElse(null));
        return v == null || v.isEmpty() ? null : java.util.Arrays.stream(v.split(",")).map(Instant::parse).toList();
    }

    private ZoneId zone(UUID tenantId) {
        return ZoneId.of(contents.of(tenantId).profile().timeZone());
    }

    private static String dashed(String ref) {
        if (ref.length() != 32) {
            return ref;
        }
        return ref.substring(0, 8) + "-" + ref.substring(8, 12) + "-" + ref.substring(12, 16) + "-" + ref.substring(16, 20) + "-" + ref.substring(20);
    }

    private static Outcome say(Conversation c, String text) {
        return new Outcome(c.state(), new HashMap<>(c.context()), text);
    }
}
