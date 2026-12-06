package com.nabd.edge;

import com.nabd.edge.FlowHandler.Button;
import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import com.nabd.edge.FlowHandler.State;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * COM-045: Menu -> Packages. Lists the clinic's packages flagged 'sell on WhatsApp' (name, price and the saving against buying the
 * parts, up to 9 rows plus 'Talk to clinic' = one list message). A tap on Buy asks Core for a payment link and sends it; Core creates
 * a pending order and nothing else: the package, the tax invoice and the card are made and sent by Core when the gateway reports
 * payment, in this same chat. The buyer is the oldest adult on the phone (as in booking); Core decides everything else and the Edge
 * keeps no state, so a re-run after a version conflict repeats the same calls (the order is keyed by the message id).
 * English copy only (shortcut: translated wording comes with the template catalogue, as for RecordsFlow). No promotional push:
 * this answers only the patient's own request (DEC-12).
 */
@Component
class PackagesFlow implements Intent {

    static final String BUTTON = "packages";
    static final String BUY = "pb:";
    static final Set<String> WORDS = Set.of("packages", "buy a package", "buy package");
    static final int ROWS = 9;
    private static final int TITLE = 20;
    private static final Pattern URL = Pattern.compile("https://[A-Za-z0-9._~:/?#@!$&'()*+,;=%-]{8,400}");
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{M}\\p{N} .,&'()/+-]{1,60}");

    static final String NONE = "There are no packages for sale here right now. You can talk to the clinic.";
    static final String ASK = "Our packages. Tap one to buy it.";
    static final String EXPIRED = "Your last payment link expired and nothing was charged. You can buy again below, or talk to the clinic.";
    static final String NOBODY = "We could not find your record on this number. Please talk to the clinic.";
    static final String LINK = "Pay here to buy this package: %s\nThe link is valid for 24 hours. Your package card and invoice will arrive in this chat once the payment is received.";
    static final String UNAVAILABLE = "This package is no longer sold here. You can talk to the clinic.";
    static final String ACTIVE = "You already have this package. You can talk to the clinic if you need help.";
    static final String NO_PAY = "Paying online is not available right now. Please talk to the clinic.";

    private final CoreClient core;

    PackagesFlow(CoreClient core) {
        this.core = core;
    }

    /** Every message this flow answers; Reverification gates exactly these (COM-041). */
    static boolean claims(Message m) {
        String a = m.buttonAction();
        return a == null ? m.text() != null && WORDS.contains(StatusIntent.normalise(m.text())) : a.equals(BUTTON) || a.startsWith(BUY);
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        if (!claims(m)) {
            return Optional.empty();
        }
        List<CoreClient.Member> members = core.household(c.tenantId(), c.contactHash());
        CoreClient.Member me = members.stream().filter(x -> x.years() >= 18).findFirst().orElse(members.isEmpty() ? null : members.get(0));
        if (me == null) {
            return Optional.of(say(c, NOBODY));
        }
        String a = m.buttonAction();
        if (a != null && a.startsWith(BUY)) {
            return Optional.of(buy(c, m, me, a.substring(BUY.length())));
        }
        CoreClient.PackageCatalogue cat = core.packageCatalogue(c.tenantId(), me.patientRef());
        List<Button> rows = new ArrayList<>();
        StringBuilder text = new StringBuilder(cat.lastOrderExpired() ? EXPIRED : cat.offers().isEmpty() ? NONE : ASK);
        int n = 0;
        for (CoreClient.PackageOffer o : cat.offers()) {
            if (n == ROWS || !NAME.matcher(o.name()).matches() || parse(o.packageId()) == null) { // a name outside the safe alphabet is left out, never shown
                continue;
            }
            n++;
            text.append('\n').append(n).append(". ").append(o.name()).append(" - ").append(o.price());
            if (o.savingMinor() > 0) {
                text.append(" (save ").append(o.saving()).append(')');
            }
            rows.add(new Button(BUY + o.packageId(), cut(o.name())));
        }
        rows.add(talk(c));
        return Optional.of(new Outcome(State.MENU, lang(c), text.toString(), rows));
    }

    private Outcome buy(Conversation c, Message m, CoreClient.Member me, String packageId) {
        UUID id = parse(packageId);
        if (id == null) {
            return say(c, UNAVAILABLE);
        }
        try {
            CoreClient.PackageOrder o = core.buyPackage(c.tenantId(), me.patientRef(), id,
                    UUID.nameUUIDFromBytes(("pkgbuy:" + m.messageId()).getBytes(StandardCharsets.UTF_8)).toString());
            return switch (o.code()) {
                case "CREATED" -> o.url() != null && URL.matcher(o.url()).matches() ? say(c, LINK.formatted(o.url())) : say(c, NO_PAY);
                case "PACKAGE_ALREADY_ACTIVE" -> say(c, ACTIVE);
                case "GATEWAY_NOT_CONNECTED" -> say(c, NO_PAY);
                default -> say(c, UNAVAILABLE); // NOT_SELLABLE_ON_WHATSAPP and anything unknown
            };
        } catch (Http.UpstreamStatusException e) {
            if (e.status >= 500) {
                throw e; // an outage: the step fails and the message is retried
            }
            return say(c, UNAVAILABLE);
        }
    }

    private static UUID parse(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Map<String, String> lang(Conversation c) {
        String l = c.context().get("lang");
        return l == null ? Map.of() : Map.of("lang", l);
    }

    /** MENU, so 'Talk to clinic' (handled by the menu step) works from here; only the language is kept. */
    private static Outcome say(Conversation c, String text) {
        return new Outcome(State.MENU, lang(c), text, List.of(talk(c)));
    }

    private static Button talk(Conversation c) {
        return new Button("menu:talk", BookingCopy.t(c.context().get("lang"), "menu.talk"));
    }

    private static String cut(String s) {
        return s.length() <= TITLE ? s : s.substring(0, TITLE);
    }
}
