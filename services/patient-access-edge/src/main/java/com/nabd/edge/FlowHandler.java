package com.nabd.edge;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The flow framework (ACC-039.2). One bean per State; the bot flows (booking, check-in, ...) plug in here. A handler is a pure
 * step: it may read the availability projection and take slot holds, but it never writes outside the returned Outcome, so the
 * engine can safely re-run it after a version conflict.
 */
public interface FlowHandler {

    enum State { START, CHOOSING_DOCTOR, CHOOSING_SLOT, CONFIRMING, DONE, CONSENT_CARE, CONSENT_UPDATES, CHECKIN,
        /** ACC-040/042 booking flow */
        LANGUAGE, MENU, WHO, CHILD_NAME, CHILD_DOB, CHILD_SEX, CHOOSING_DAY, HANDOFF,
        REG_NAME, REG_SEX, REG_DOB, COMPLETE_ADDRESS, COMPLETE_LANG, // ACC-043: registration and the desk's "complete in chat"
        MEMBER_RELATION, MEMBER_NAME, MEMBER_DOB, MEMBER_PHONE_CHOICE, MEMBER_PHONE, MEMBER_CONSENT, MEMBER_OTP,
        /** COM-041 re-verification of a changed number */
        REVERIFY_OTP, REVERIFY_DOB,
        /** COM-044: 'Book session N of M' of a treatment package, or a regular visit */
        CHOOSING_PACKAGE,
        /** PLT-047: 'my data' (own flow class MyDataFlow) */
        MYDATA_OTP, MYDATA_DOB, MYDATA_WHO,
        /** COM-051: the correction text and the erasure confirmation */
        MYDATA_TEXT, MYDATA_CONFIRM,
        /** COM-058: 'complain' from any step: pick what it is about, then type it */
        COMPLAINT_CATEGORY, COMPLAINT_TEXT }

    /** Context keys the Edge may keep: ids, first name, age. Anything else is refused (no clinical content in the Edge DB). */
    Set<String> CONTEXT_KEYS = Set.of("doctorId", "slotStart", "holdId", "firstName", "age", "step", "lang", "noticeVersion", "care", "cands", "ciChannel",
            /* ACC-040/042: who (opaque patientRef), day, misses (unrecognised messages in a row), urgent, cname/dob (child being added) */
            "who", "day", "misses", "urgent", "cname", "dob",
            "mode", // CLN-058: "video" while a prepaid video consultation is being booked (no clinical content)
            "recallDue", // COM-054: the due date (yyyy-MM-dd) of the recall being booked; with doctorId it pre-filters the days
            "pkg", // COM-044: the package instance id being booked ('none' = a regular visit)
            "appointmentId", "patientRef", "flow",
            "sex", "consentId",
            "wiRef", "wiName", "docs", // ACC-033: walk-in check-in: opaque patientRef, first name and the clinic's doctor ids/names offered
            "mdType", // COM-051: access | correction | erasure, set when a privacy request starts
            "cmCat", // COM-058: the complaint's category (service | billing | privacy), chosen by tapping; never the text
            "caregiverRef", "memRel", "memName", "memDob", "memPhone", "otpChal", "otpHash", "otpTry"); // IDC-010 add-a-member flow // ACC-043: the answers so far (name is firstName, the date of birth is never kept), the consent record id

    record Conversation(UUID id, UUID tenantId, String channel, String contactHash, State state, Map<String, String> context,
                        int version) {
    }

    /** In memory only; text and buttonAction are never persisted or logged. buttonAction is set only for a verified token. */
    record Message(String kind, String text, String buttonAction, String messageId) {
        public Message(String kind, String text, String buttonAction) {
            this(kind, text, buttonAction, null);
        }
    }

    /** A reply button: the engine signs the action into a tamper-proof payload (ButtonTokens); title is shown to the patient (max 20 characters). */
    record Button(String action, String title) {
    }

    /** reply may be null (no answer). */
    record Outcome(State next, Map<String, String> context, String reply, java.util.List<Button> buttons) {
        public Outcome(State next, Map<String, String> context, String reply) {
            this(next, context, reply, java.util.List.of());
        }
    }

    State state();

    Outcome handle(Conversation conversation, Message message);
}
