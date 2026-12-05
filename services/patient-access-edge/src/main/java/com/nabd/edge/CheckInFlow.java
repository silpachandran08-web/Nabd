package com.nabd.edge;

import com.nabd.edge.CoreClient.Candidate;
import com.nabd.edge.CoreClient.CheckInResult;
import com.nabd.edge.CoreClient.Member;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ACC-033: self check-in in WhatsApp. Starts from the door QR (a wa.me link that prefills "CHECKIN <code>") or from the "I'm here"
 * button of the T-2 h reminder, whatever state the conversation is in. The rules (arrived status, date check, token, geofence, one
 * token per appointment) are all Core's: this flow only finds who can check in, asks which family member (one tap) and for a
 * location when the clinic requires it, and passes the answers on with an Idempotency-Key, so a re-run of the step repeats nothing.
 * The shared location lives in memory for one Core call: it is never put in the conversation context, the database or a log.
 * Assumed Comms shape (not in the Comms spec yet): a shared location arrives as kind "location" with text "lat,lng[,accuracyM]".
 * ACC-033 walk-in: with no appointment today and walk-ins allowed, the patient taps a doctor and Core is called with walkIn.doctorId.
 * shortcut: English copy only, the pick offers at most two named buttons plus "All of us" (WhatsApp allows 3 reply buttons).
 */
@Component
public class CheckInFlow implements FlowHandler {

    static final String IM_HERE = "im_here";
    static final String ALL = "checkin_all";
    static final String PICK = "checkin_pick_";
    static final String PICK_DOC = "checkin_doc_";
    private static final int MAX_DOCTORS = 10; // one WhatsApp list message
    private static final Pattern CODE = Pattern.compile("(?i)^\\s*checkin\\s+([A-Z0-9]{6,12})\\s*$");
    private static final int TITLE_MAX = 20;

    private final CoreClient core;

    CheckInFlow(CoreClient core) {
        this.core = core;
    }

    /** True for "CHECKIN <code>" text and for the "I'm here" button. */
    static boolean claims(Message m) {
        return IM_HERE.equals(m.buttonAction()) || "text".equals(m.kind()) && m.text() != null && CODE.matcher(m.text()).matches();
    }

    @Override
    public State state() {
        return State.CHECKIN;
    }

    @Override
    public Outcome handle(Conversation c, Message m) {
        if (claims(m)) {
            return begin(c, m);
        }
        String step = c.context().get("step");
        if ("pick".equals(step)) {
            return pick(c, m);
        }
        if ("loc".equals(step)) {
            return location(c, m);
        }
        if ("walkin".equals(step)) {
            return walkInPick(c, m);
        }
        return done("No check-in is waiting. Scan the code at the door, or ask the front desk.");
    }

    private Outcome begin(Conversation c, Message m) {
        boolean viaQr = !IM_HERE.equals(m.buttonAction());
        CoreClient.CheckInContext ctx = core.checkInContext(c.tenantId(), c.contactHash());
        if (viaQr) {
            Matcher code = CODE.matcher(m.text());
            if (!code.matches() || !code.group(1).equalsIgnoreCase(ctx.facilityCode())) {
                return done("That check-in code is not for this clinic. Please scan the poster at the door again.");
            }
        }
        if (ctx.candidates().isEmpty() && ctx.walkinAllowed()) {
            return walkIn(c, m, (viaQr ? "qr" : "whatsapp") + (ctx.geofenceRequired() ? ":geo" : ""));
        }
        if (ctx.candidates().isEmpty()) {
            return done("We could not find an appointment for you today. Please tell the front desk and they will help.");
        }
        List<Candidate> pending = ctx.candidates().stream().filter(x -> !x.checkedIn()).toList();
        String channel = (viaQr ? "qr" : "whatsapp") + (ctx.geofenceRequired() ? ":geo" : "");
        if (pending.size() > 1) {
            Map<String, String> next = new HashMap<>(c.context());
            next.put("step", "pick");
            next.put("cands", encode(pending));
            next.put("ciChannel", channel);
            List<Button> buttons = new ArrayList<>();
            for (int i = 0; i < Math.min(2, pending.size()); i++) {
                buttons.add(new Button(PICK + i, title(pending.get(i).firstName())));
            }
            buttons.add(new Button(ALL, "All of us"));
            return new Outcome(State.CHECKIN, next, "Who is checking in?", buttons);
        }
        return proceed(c, m, channel, pending.isEmpty() ? ctx.candidates() : pending);
    }

    /** ACC-033: no appointment today and the clinic takes walk-ins by QR: the patient taps the doctor (one tap), Core issues the token. */
    private Outcome walkIn(Conversation c, Message m, String channel) {
        Member me = core.household(c.tenantId(), c.contactHash()).stream().filter(h -> h.years() >= 18).findFirst().orElse(null);
        List<CoreClient.Doctor> docs = core.profile(c.tenantId()).doctors().stream()
                .filter(d -> d.tenantId() == null || d.tenantId().equals(c.tenantId())).limit(MAX_DOCTORS).toList(); // COM-016: only this clinic's doctors
        if (me == null || docs.isEmpty()) {
            return done("We could not find an appointment for you today. Please tell the front desk and they will help.");
        }
        if (docs.size() == 1) {
            return proceed(c, m, channel, List.of(new Candidate(me.patientRef(), clean(me.firstName()), CoreClient.WALKIN + docs.get(0).id(), false)));
        }
        Map<String, String> next = new HashMap<>(c.context());
        next.put("step", "walkin");
        next.put("ciChannel", channel);
        next.put("wiRef", me.patientRef());
        next.put("wiName", clean(me.firstName()));
        next.put("docs", String.join(";", docs.stream().map(d -> d.id() + "|" + clean(d.name())).toList()));
        return askDoctor(next, docs.stream().map(CoreClient.Doctor::name).toList(), "You have no appointment today. Which doctor would you like to see?");
    }

    private Outcome walkInPick(Conversation c, Message m) {
        List<String[]> docs = new ArrayList<>();
        for (String part : c.context().getOrDefault("docs", "").split(";")) {
            if (!part.isEmpty()) {
                docs.add(part.split("\\|", 2));
            }
        }
        String a = m.buttonAction();
        int i = a != null && a.startsWith(PICK_DOC) && a.length() > PICK_DOC.length() ? parseIndex(a.substring(PICK_DOC.length())) : -1;
        if (i < 0 || i >= docs.size()) { // not a tap on our list: ask again
            return askDoctor(c.context(), docs.stream().map(d -> d[1]).toList(), "Please tap the doctor you would like to see.");
        }
        Candidate walk = new Candidate(c.context().get("wiRef"), c.context().get("wiName"), CoreClient.WALKIN + docs.get(i)[0], false);
        return proceed(c, m, c.context().get("ciChannel"), List.of(walk));
    }

    private static Outcome askDoctor(Map<String, String> ctx, List<String> names, String text) {
        List<Button> buttons = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            buttons.add(new Button(PICK_DOC + i, title(names.get(i))));
        }
        return new Outcome(State.CHECKIN, ctx, text, buttons);
    }

    private static int parseIndex(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private Outcome pick(Conversation c, Message m) {
        List<Candidate> all = decode(c.context().get("cands"));
        String a = m.buttonAction();
        List<Candidate> chosen = ALL.equals(a) ? all : null;
        if (a != null && a.startsWith(PICK)) {
            int i = a.charAt(PICK.length()) - '0';
            chosen = i >= 0 && i < all.size() ? List.of(all.get(i)) : null;
        }
        if (chosen == null) { // not a tap on our buttons: ask again
            List<Button> buttons = new ArrayList<>();
            for (int i = 0; i < Math.min(2, all.size()); i++) {
                buttons.add(new Button(PICK + i, title(all.get(i).firstName())));
            }
            buttons.add(new Button(ALL, "All of us"));
            return new Outcome(State.CHECKIN, c.context(), "Please tap who is checking in.", buttons);
        }
        return proceed(c, m, c.context().get("ciChannel"), chosen);
    }

    private Outcome proceed(Conversation c, Message m, String channel, List<Candidate> chosen) {
        if (channel.endsWith(":geo")) {
            Map<String, String> next = new HashMap<>(c.context());
            next.put("step", "loc");
            next.put("cands", encode(chosen));
            next.put("ciChannel", channel);
            return new Outcome(State.CHECKIN, next, "Please share your location so we can confirm you are at the clinic. It is used once and not saved.");
        }
        return run(c, m, channel, chosen, null);
    }

    private Outcome location(Conversation c, Message m) {
        double[] loc = "location".equals(m.kind()) ? parse(m.text()) : null;
        if (loc == null) {
            return new Outcome(State.CHECKIN, c.context(), "Please share your location with the paperclip or plus button, then Location.");
        }
        return run(c, m, c.context().get("ciChannel"), decode(c.context().get("cands")), loc);
    }

    private Outcome run(Conversation c, Message m, String channel, List<Candidate> chosen, double[] loc) {
        String key = m.messageId() == null ? UUID.randomUUID().toString() : m.messageId();
        String wire = channel.replace(":geo", "");
        List<String> lines = new ArrayList<>();
        boolean multi = chosen.size() > 1;
        List<CoreClient.Member> household = core.household(c.tenantId(), c.contactHash());
        String me = household.stream().filter(h -> h.years() >= 18).findFirst().map(CoreClient.Member::patientRef).orElse(null); // IDC-011
        for (Candidate x : chosen) {
            CheckInResult r = core.checkIn(c.tenantId(), x.patientRef(), x.appointmentId(), wire, loc, "ci-" + key + "-" + x.appointmentId(),
                    me == null || me.equals(x.patientRef()) ? null : me);
            if ("NEEDS_LOCATION".equals(r.status())) { // the clinic turned the geofence on after we asked: ask once
                Map<String, String> next = new HashMap<>(c.context());
                next.put("step", "loc");
                next.put("cands", encode(chosen));
                next.put("ciChannel", wire + ":geo");
                return new Outcome(State.CHECKIN, next, "Please share your location so we can confirm you are at the clinic. It is used once and not saved.");
            }
            String who = multi ? x.firstName() + ": " : "";
            lines.add(who + switch (r.status()) {
                case "CHECKED_IN" -> "you are checked in. Your token is " + r.token() + (r.position() == null ? "." : ", you are number " + r.position() + " in line.");
                case "ALREADY" -> "you are already checked in. Your token is " + r.token() + ".";
                case "OUTSIDE" -> "we could not confirm you are at the clinic. The front desk has been told and will check you in.";
                default -> "we could not find an appointment for you today. The front desk has been told.";
            });
        }
        return done(String.join("\n", lines));
    }

    private static Outcome done(String text) {
        return new Outcome(State.DONE, Map.of(), text);
    }

    private static String title(String name) {
        return name.length() <= TITLE_MAX ? name : name.substring(0, TITLE_MAX);
    }

    private static String clean(String s) {
        return s.replaceAll("[|;]", " ");
    }

    private static String encode(List<Candidate> cs) {
        return String.join(";", cs.stream().map(x -> x.patientRef() + "|" + x.appointmentId() + "|" + clean(x.firstName())).toList());
    }

    private static List<Candidate> decode(String s) {
        List<Candidate> out = new ArrayList<>();
        for (String part : s == null || s.isEmpty() ? new String[0] : s.split(";")) {
            String[] f = part.split("\\|", 3);
            out.add(new Candidate(f[0], f[2], f[1], false));
        }
        return out;
    }

    private static double[] parse(String text) {
        try {
            String[] p = text.trim().split(",");
            double lat = Double.parseDouble(p[0]), lng = Double.parseDouble(p[1]), acc = p.length > 2 ? Double.parseDouble(p[2]) : 0;
            return lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180 ? new double[]{lat, lng, acc} : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
