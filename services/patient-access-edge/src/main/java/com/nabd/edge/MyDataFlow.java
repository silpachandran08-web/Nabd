package com.nabd.edge;

import com.nabd.edge.FlowHandler.Button;
import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import com.nabd.edge.FlowHandler.State;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * PLT-047: 'my data' (or the {@code mydata} button) from any step asks for a copy of the patient's data. Whatever the state of the
 * phone, the person first types back a one-time code sent into the chat and then the date of birth on file (the COM-041 code and
 * Core's yes/no check; three wrong answers end the request), then picks whose data when the phone has a household, and Core decides
 * whether this phone may ask for that person (the patient themself, or the FULL-scope guardian of a minor: a BOOK_ONLY proxy or an
 * unapproved caregiver is refused with "contact the clinic"). The chat carries the acknowledgement only: no record content, and
 * the download link arrives later through the IDC-015 secure link with its own code. English copy only (shortcut: translated
 * wording comes with the template catalogue, as for Reverification).
 * COM-051: the same two checks gate 'Fix my details' (the patient's own words go to Core in the one call that opens the case, never into
 * the conversation row) and 'Delete my data' (the 48-hour notice and the legal-retention note are shown first, then a confirming tap).
 */
@Component
public class MyDataFlow implements Intent {

    static final String BUTTON = "mydata";
    static final String FIX = "pv_fix";
    static final String DELETE = "pv_delete";
    static final String ERASE_YES = "pv_erase_yes";
    static final String ERASE_NO = "pv_erase_no";
    static final int MAX_TEXT = 1000;
    static final String WHO = "mydata:who:";
    static final Set<String> WORDS = Set.of("my data", "mydata", "download my data", "copy of my data", "मेरा डेटा");
    static final int MAX_WRONG = 3;
    static final String ACK = "We have received your request for a copy of your data. We will send a secure link in this chat: it needs a code that we text to your "
            + "registered mobile number, and it works for 72 hours. Nothing about your records is shown in this chat.";
    static final String CONTACT = "Only the patient, or the approved guardian of a child, can ask for this data. Please contact the clinic.";
    static final String ERASE_NOTICE = "Deleting your data: the clinic owner must approve the request first. After approval we send you a notice here and wait 48 hours before "
            + "anything is erased. Some records, for example clinical and tax records, must be kept for the period the law sets for that kind of record; "
            + "we will tell you what was erased and what was kept. Do you want to go ahead?";
    static final String NO_RECORD = "We could not find a record for this number. Please contact the clinic.";
    static final String TOO_MANY = "Too many wrong answers, so we stopped. Please contact the clinic if you still need your data.";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final PhoneVerifications phones;
    private final CoreClient core;

    MyDataFlow(PhoneVerifications phones, CoreClient core) {
        this.phones = phones;
        this.core = core;
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        String type = FIX.equals(m.buttonAction()) ? "correction" : DELETE.equals(m.buttonAction()) ? "erasure"
                : BUTTON.equals(m.buttonAction()) || (m.buttonAction() == null && m.text() != null && WORDS.contains(StatusIntent.normalise(m.text()))) ? "access" : null;
        if (type == null) {
            return Optional.empty();
        }
        if (phones.status(c.tenantId(), c.contactHash()) == PhoneVerifications.Status.LOCKED) {
            return Optional.of(new Outcome(c.state(), c.context(), Reverification.LOCKED_TEXT));
        }
        if (core.household(c.tenantId(), c.contactHash()).isEmpty()) {
            return Optional.of(new Outcome(c.state(), c.context(), NO_RECORD));
        }
        byte[] raw = new byte[12];
        RANDOM.nextBytes(raw);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        Map<String, String> ctx = fresh(c);
        ctx.put("mdType", type);
        ctx.put("otpChal", challenge);
        ctx.put("otpHash", AddMemberFlow.hash(challenge, code));
        ctx.put("otpTry", "0");
        return Optional.of(new Outcome(State.MYDATA_OTP, ctx, "To protect your records we check it is you first. Your code is " + code + ". Please type it here."));
    }

    /** Only the language survives into the next step; the code challenge and the answers so far are not carried over. */
    private static Map<String, String> fresh(Conversation c) {
        Map<String, String> ctx = new HashMap<>();
        if (c.context().get("lang") != null) {
            ctx.put("lang", c.context().get("lang"));
        }
        return ctx;
    }

    /** The language and what the person is asking for survive the checks; the code challenge and the answers so far do not. */
    private static Map<String, String> keep(Conversation c) {
        Map<String, String> ctx = fresh(c);
        if (c.context().get("mdType") != null) {
            ctx.put("mdType", c.context().get("mdType"));
        }
        return ctx;
    }

    /** One wrong answer: counted in the conversation (and in the phone's own COM-041 count when it is flagged); the third ends the request. */
    private static Outcome wrong(PhoneVerifications phones, Conversation c, Message m, State stay, String text) {
        if (phones.fail(c.tenantId(), c.contactHash(), m.messageId())) {
            return new Outcome(State.DONE, fresh(c), Reverification.LOCKED_TEXT);
        }
        int n = Integer.parseInt(c.context().getOrDefault("otpTry", "0")) + 1;
        if (n >= MAX_WRONG) {
            return new Outcome(State.DONE, fresh(c), TOO_MANY);
        }
        Map<String, String> ctx = new HashMap<>(c.context());
        ctx.put("otpTry", String.valueOf(n));
        return new Outcome(stay, ctx, text);
    }

    @Component
    static class Code implements FlowHandler {
        private final PhoneVerifications phones;

        Code(PhoneVerifications phones) {
            this.phones = phones;
        }

        @Override
        public State state() {
            return State.MYDATA_OTP;
        }

        @Override
        public Outcome handle(Conversation c, Message m) {
            String hash = c.context().getOrDefault("otpHash", ""), typed = m.text() == null ? "" : m.text().trim();
            if (!hash.isEmpty() && MessageDigest.isEqual(hash.getBytes(StandardCharsets.US_ASCII),
                    AddMemberFlow.hash(c.context().get("otpChal"), typed).getBytes(StandardCharsets.US_ASCII))) {
                Map<String, String> ctx = keep(c);
                ctx.put("otpTry", c.context().getOrDefault("otpTry", "0"));
                return new Outcome(State.MYDATA_DOB, ctx, "Thank you. Now please type your date of birth as DD-MM-YYYY.");
            }
            return wrong(phones, c, m, State.MYDATA_OTP, "That code is not right. Please try again.");
        }
    }

    @Component
    static class Dob implements FlowHandler {
        private final PhoneVerifications phones;
        private final CoreClient core;
        private final PrivacyClient privacy;
        private final Clock clock;

        Dob(PhoneVerifications phones, CoreClient core, PrivacyClient privacy, Clock clock) {
            this.phones = phones;
            this.core = core;
            this.privacy = privacy;
            this.clock = clock;
        }

        @Override
        public State state() {
            return State.MYDATA_DOB;
        }

        @Override
        public Outcome handle(Conversation c, Message m) {
            LocalDate dob = m.text() == null ? null : AddMemberFlow.parseDob(m.text(), LocalDate.now(clock));
            if (dob == null) { // unreadable is not a wrong answer
                return new Outcome(State.MYDATA_DOB, c.context(), "Please type your date of birth as DD-MM-YYYY, for example 07-03-1990.");
            }
            if (!core.secondFactorMatches(c.tenantId(), c.contactHash(), dob)) {
                return wrong(phones, c, m, State.MYDATA_DOB, "That date of birth does not match our records. Please try again as DD-MM-YYYY.");
            }
            phones.verified(c.tenantId(), c.contactHash(), Reverification.METHOD); // a flagged phone is cleared by the same two checks (no-op otherwise)
            List<CoreClient.Member> members = core.household(c.tenantId(), c.contactHash());
            if (members.isEmpty()) {
                return new Outcome(State.DONE, fresh(c), NO_RECORD);
            }
            if (members.size() == 1) {
                return proceed(privacy, c, m, members.get(0).patientRef());
            }
            Map<String, String> ctx = keep(c);
            return new Outcome(State.MYDATA_WHO, ctx, "Whose data would you like?", members.stream().limit(9)
                    .map(k -> new Button(WHO + k.patientRef(), cut(k.firstName() + " (" + k.years() + ")"))).toList());
        }
    }

    @Component
    static class Who implements FlowHandler {
        private final CoreClient core;
        private final PrivacyClient privacy;

        Who(CoreClient core, PrivacyClient privacy) {
            this.core = core;
            this.privacy = privacy;
        }

        @Override
        public State state() {
            return State.MYDATA_WHO;
        }

        @Override
        public Outcome handle(Conversation c, Message m) {
            String a = m.buttonAction();
            String ref = a != null && a.startsWith(WHO) ? a.substring(WHO.length()) : null;
            if (ref == null || !core.householdRefs(c.tenantId(), c.contactHash()).contains(ref)) {
                return new Outcome(State.MYDATA_WHO, c.context(), "Please tap one of the names above.");
            }
            return proceed(privacy, c, m, ref);
        }
    }

    /** The person is checked and chosen: a copy is requested now; a correction asks for the words; an erasure shows the notice and asks to confirm. */
    private static Outcome proceed(PrivacyClient privacy, Conversation c, Message m, String personRef) {
        String type = c.context().getOrDefault("mdType", "access");
        Map<String, String> ctx = keep(c);
        ctx.put("who", personRef);
        return switch (type) {
            case "correction" -> new Outcome(State.MYDATA_TEXT, ctx, "Please tell us in a few words what is wrong or needs to change in your details. "
                    + "Do not send documents or photos here. The clinic will check it and message you here.");
            case "erasure" -> new Outcome(State.MYDATA_CONFIRM, ctx, ERASE_NOTICE,
                    List.of(new Button(ERASE_YES, "Yes, delete my data"), new Button(ERASE_NO, "No, keep it")));
            default -> submit(privacy, c, m, personRef, "access", null);
        };
    }

    @Component
    static class Text implements FlowHandler {
        private final CoreClient core;
        private final PrivacyClient privacy;

        Text(CoreClient core, PrivacyClient privacy) {
            this.core = core;
            this.privacy = privacy;
        }

        @Override
        public State state() {
            return State.MYDATA_TEXT;
        }

        @Override
        public Outcome handle(Conversation c, Message m) {
            String ref = c.context().get("who"), words = m.text() == null ? "" : m.text().trim();
            if (ref == null || !"correction".equals(c.context().get("mdType")) || !core.householdRefs(c.tenantId(), c.contactHash()).contains(ref)) {
                return new Outcome(State.DONE, fresh(c), "We could not continue this request. Please start again by typing privacy.");
            }
            if (words.isEmpty() || m.buttonAction() != null) {
                return new Outcome(State.MYDATA_TEXT, c.context(), "Please type what needs to be corrected.");
            }
            if (words.length() > MAX_TEXT) {
                return new Outcome(State.MYDATA_TEXT, c.context(), "That is too long. Please describe it in fewer than " + MAX_TEXT + " characters.");
            }
            return submit(privacy, c, m, ref, "correction", words);
        }
    }

    @Component
    static class Confirm implements FlowHandler {
        private final CoreClient core;
        private final PrivacyClient privacy;

        Confirm(CoreClient core, PrivacyClient privacy) {
            this.core = core;
            this.privacy = privacy;
        }

        @Override
        public State state() {
            return State.MYDATA_CONFIRM;
        }

        @Override
        public Outcome handle(Conversation c, Message m) {
            String ref = c.context().get("who");
            if (ERASE_NO.equals(m.buttonAction())) {
                return new Outcome(State.DONE, fresh(c), "Nothing was requested and your data is unchanged.");
            }
            if (!ERASE_YES.equals(m.buttonAction())) {
                return new Outcome(State.MYDATA_CONFIRM, c.context(), "Please tap one of the buttons above.",
                        List.of(new Button(ERASE_YES, "Yes, delete my data"), new Button(ERASE_NO, "No, keep it")));
            }
            if (ref == null || !"erasure".equals(c.context().get("mdType")) || !core.householdRefs(c.tenantId(), c.contactHash()).contains(ref)) {
                return new Outcome(State.DONE, fresh(c), "We could not continue this request. Please start again by typing privacy.");
            }
            return submit(privacy, c, m, ref, "erasure", null);
        }
    }

    /** Core's answer decides: created (case reference and due date shown), already open, or the refusal. A refusal is not an outage: the person is told to contact the clinic. */
    private static Outcome submit(PrivacyClient privacy, Conversation c, Message m, String personRef, String type, String details) {
        String text;
        try {
            PrivacyClient.Created made = privacy.request(c.tenantId(), personRef, c.contactHash(), type, details,
                    ("access".equals(type) ? "mydata:" : "mydata-" + type + ":") + m.messageId());
            text = ack(type, made);
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 409) {
                text = "You already have a " + ("access".equals(type) ? "request for your data" : "correction".equals(type) ? "request to fix your details" : "request to delete your data")
                        + " open. We will message you here as soon as there is news.";
            } else if (e.status == 403 && e.body.contains("PROXY_NOT_APPROVED")) {
                text = CONTACT;
            } else if (e.status == 400 && "correction".equals(type)) {
                return new Outcome(State.MYDATA_TEXT, c.context(), "Please type what needs to be corrected, in a few words.");
            } else if (e.status == 400 || e.status == 403 || e.status == 404 || e.status == 422) {
                text = "We could not start this request from this number. Please contact the clinic.";
            } else {
                throw e;
            }
        }
        return new Outcome(State.DONE, fresh(c), text);
    }

    /** The acknowledgement: reference and date only, never record content. */
    static String ack(String type, PrivacyClient.Created made) {
        String ref = made.caseRef().isBlank() ? "" : " Your case reference is " + made.caseRef() + (due(made.dueAt()).isEmpty() ? "." : " and we will answer by " + due(made.dueAt()) + ".");
        return switch (type) {
            case "correction" -> "We have received your request to fix your details." + ref + " The clinic will check it and message you here. Nothing about your records is shown in this chat.";
            case "erasure" -> "We have received your request to delete your data." + ref + " The clinic owner will review it. We will message you here before anything is erased, "
                    + "and again when it is done, saying what was erased and what is kept.";
            default -> ACK.replace("data. We will", "data." + ref + " We will");
        };
    }

    private static String due(String iso) {
        try {
            return iso.isBlank() ? "" : java.time.LocalDate.ofInstant(java.time.Instant.parse(iso), java.time.ZoneOffset.UTC).format(java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy"));
        } catch (java.time.format.DateTimeParseException e) {
            return "";
        }
    }

    private static String cut(String s) {
        return s.length() <= 20 ? s : s.substring(0, 20);
    }
}
