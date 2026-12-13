package com.nabd.hms.shared.notify;

/**
 * Purpose registry: each purpose fixes its template key, consent class, default priority and channel policy, so a caller
 * names a purpose and never a channel. The code is the stable name stored and sent in events. Template keys equal the
 * code until COM-014 renames them; a tenant must have an approved template of that name in the request's language.
 */
public enum NotificationPurpose {
    APPT_REMINDER_24H("appt_reminder_24h", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** COM-043: two hours before (first name, time); window 45 min. */
    APPT_REMINDER_2H("appt_reminder_2h", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** COM-043: no answer to the day-before reminder by the clinic cutoff (first name, date, time). */
    APPT_NUDGE("appt_nudge", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    RECALL_DUE("recall_due", ConsentClass.MESSAGING, Priority.BULK, ChannelPolicy.WHATSAPP_THEN_SMS),
    REVIEW_REQUEST("review_request", ConsentClass.MARKETING, Priority.BULK, ChannelPolicy.WHATSAPP_ONLY),
    SECURE_LINK("secure_link", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    DELAY_NOTICE("delay_notice", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** ACC-024: the doctor is running late (catalogue template doctor_delay: first name, doctor, new expected time). */
    DOCTOR_DELAY("doctor_delay", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** ACC-024: the queue is paused; neutral text, no parameters and never a reason. */
    QUEUE_PAUSED("queue_paused", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** FIN-014: dues reminder; the template body names the clinic only (no amounts, no line items). */
    DUES_REMINDER("dues_reminder", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** ACC-006: the clinic moved the patient's appointment (first name, date, time). */
    APPT_RESCHEDULED("appt_rescheduled", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** ACC-006: the clinic cancelled the patient's appointment (first name, date, time). */
    APPT_CANCELLED_BY_CLINIC("appt_cancelled_by_clinic", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** ACC-043: the desk asks the patient to finish registering in chat (no params, no names in the body). */
    PROFILE_COMPLETION("profile_completion", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** IDC-009: consent link to an adult family member's own number (no names in the body; the link is the only parameter). */
    PROXY_INVITE("proxy_invite", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** IDC-014: "your visit instructions are ready" to the patient and record-scope caregivers; 1 param: the patient's first name (no clinical text). */
    VISIT_INSTRUCTIONS("visit_instructions", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** IDC-014 (CGV-09): an elderly member missed a booked visit; to caregivers only; 1 param: the member's first name. */
    MISSED_VISIT_ALERT("missed_visit_alert", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** IDC-012: age-18 claim invitation to the guardian and the young adult's own number; 2 params: the dependant's first name, the link. */
    PROFILE_CLAIM_INVITE("profile_claim_invite", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** ADM-015: the owner's data export is ready (staff recipient, no patient consent); 1 param: the download link (OTP-protected). */
    EXPORT_READY("export_ready", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** ADM-051: a scheduled report is ready (staff recipient, no patient consent); 1 param: the OTP-protected link (no report data). */
    REPORT_READY("report_ready", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** FIN-020: UPI payment link; slots are clinic name, amount and link only (no line items, no diagnosis). */
    PAYMENT_LINK("payment_link", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** COM-044: the package card after a sale; 2 params: first name, the OTP-protected card link (no package name, no amounts). */
    PACKAGE_CARD("package_card", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** COM-044: time to book the next package session (doctor-set interval); 1 param: first name. */
    PACKAGE_SESSION_NUDGE("package_session_nudge", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** COM-044: the 30/14/7-day expiry warning (job or the desk's Send reminder); 2 params: first name, validity end date. */
    PACKAGE_EXPIRY("package_expiry", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** COM-044: validity ended, sessions usable until the grace end; 2 params: first name, grace end date. */
    PACKAGE_GRACE("package_grace", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** ADM-049: win-back after a package lapsed unused; MARKETING consent; 1 param: first name (no package, no sessions, no amount). The clinic's template wording and category are a Meta approval (external, DECISIONS_PENDING). */
    PACKAGE_WINBACK("package_winback", ConsentClass.MARKETING, Priority.BULK, ChannelPolicy.WHATSAPP_ONLY),
    /** PHL-043: the doctor ordered tests that need fasting; 2 params: first name, hours to fast (no test name). */
    LAB_FASTING("lab_fasting", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** PHL-046: a sample was rejected and the patient is asked to come back; 1 param: first name (no test name, no reason). The clinic's template is a Meta approval (external). */
    LAB_RECOLLECT("lab_recollect", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** PHL-015: the rest of a part-filled pharmacy order is ready; 1 param: first name (no drug name, no quantity). */
    RX_BALANCE_READY("rx_balance_ready", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** PHL-031: the supply is running low and the class allows a self-serve refill; 1 param: first name (no drug name, no quantity). */
    REFILL_REMINDER("refill_reminder", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** PHL-031: the same for a restricted class (H1, X, controlled): "visit with your prescription", never self-serve. */
    REFILL_VISIT_REMINDER("refill_visit_reminder", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** PHL-031: the pharmacist packed a requested refill; 1 param: first name (no drug name). */
    REFILL_READY("refill_ready", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** FIN-021: a booking deposit went back to the original payment source after a timely cancel; 1 param: first name (no amount, no visit reason). */
    DEPOSIT_REFUNDED("deposit_refunded", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** FIN-030: a priced treatment estimate to approve; 3 params: first name, estimate number, the OTP-protected PDF link (no treatment names, no amounts). */
    ESTIMATE_READY("estimate_ready", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** PHL-050: an urgent lab result needs the doctor's (or owner's) attention; staff recipient, 1 param: the link to the alert. NO value, NO patient, NO test name. The clinic's template is a Meta approval (external). */
    LAB_CRITICAL_ATTENTION("lab_critical_attention", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** FIN-014: the owner's daily leakage digest (staff recipient); 4 params: day, item count, total amount, link. Counts and amounts only, no patient or line item. REMINDER, so quiet hours apply. */
    LEAKAGE_DIGEST("leakage_digest", ConsentClass.NONE, Priority.REMINDER, ChannelPolicy.WHATSAPP_ONLY),
    /** FIN-001: the nightly paid-vs-payments check found invoices that disagree (owner, staff recipient); 1 param: the number of invoices. No patient data. */
    PAYMENT_MISMATCH_ALERT("payment_mismatch_alert", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** COM-046: the day-after check-in (10:00 clinic time); 1 param: the doctor's display name. No diagnosis, no advice. Three quick replies read by engagement. */
    CHECKIN_FEEDBACK("checkin_feedback", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_ONLY),
    /** CLN-052: a child's vaccination is due; to the guardian; 1 param: the due date (never the child's name, the vaccine or the dose; under-18, no marketing). */
    VACCINE_DUE("vaccine_due", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** CLN-052 (PED-02): the same with a booked visit within 3 days: ONE message; 2 params: the due date, the visit date. */
    VACCINE_DUE_WITH_VISIT("vaccine_due_with_visit", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** CLN-049: the patient is asked to send a follow-up photo; 1 param: the one-time secure upload link (valid 48 hours). PHI-free: no name, site or condition. */
    PHOTO_FOLLOWUP_DUE("photo_followup_due", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** CLN-049: the patient is asked to book a follow-up visit; no params. */
    PHOTO_FOLLOWUP_VISIT_DUE("photo_followup_visit_due", ConsentClass.MESSAGING, Priority.REMINDER, ChannelPolicy.WHATSAPP_THEN_SMS),
    OTP("otp", ConsentClass.NONE, Priority.OTP, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** PLT-012: owner alert (staff recipient, no patient consent). */
    EMERGENCY_ACCESS_USED("emergency_access_used", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** ADM-018: owner asks a staff member to finish authenticator enrolment (staff recipient, no params). */
    MFA_ENROL_REMINDER("mfa_enrol_reminder", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** ADM-032: licence expiry reminder to the holder and the owners (staff recipients, no patient consent); 4 params: holder, kind, expiry date, days left. */
    LICENCE_EXPIRING("licence_expiring", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** ADM-004: the owner is told how many trial days are left (one param: the number; no clinical content). */
    TRIAL_EXPIRING("trial_expiring", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** ADM-043: the owner's end-of-day summary (staff recipient); 4 params: day, figures, attention items, overview link. Counts and amounts only. */
    DAILY_SUMMARY("daily_summary", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** ADM-005: the owner is stuck on a setup step (staff recipient); 2 params: the step's name, the help link. REMINDER, so quiet hours apply. */
    SETUP_NUDGE("setup_nudge", ConsentClass.NONE, Priority.REMINDER, ChannelPolicy.WHATSAPP_ONLY),
    /** ADM-006: Nabd finished the white-glove setup (staff recipient); 1 param: the steps that were set up. */
    WHITE_GLOVE_SUMMARY("white_glove_summary", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** PHL-008: the pharmacy's daily stock-alert digest to its one named recipient (staff); 7 params: day, five counts, secure link.
     * Counts only, never a drug name. REMINDER, so COM-024 quiet hours apply. */
    STOCK_ALERTS_DIGEST("stock_alerts_digest", ConsentClass.NONE, Priority.REMINDER, ChannelPolicy.WHATSAPP_ONLY),
    /** COM-015: the owner is told the clinic used 80% (or all) of the plan's WhatsApp allowance (staff recipient); 3 params: percent, used, allowance. */
    MESSAGE_USAGE_ALERT("message_usage_alert", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** COM-021: the clinic's WhatsApp number changed quality rating, block rate or ops override (staff recipient: the owners); 2 params: what changed ("rating GREEN to YELLOW"), what it means for sending. No patient data. */
    SENDER_QUALITY_ALERT("sender_quality_alert", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** ADM-020: the owner is told the clinic was suspended or is being offboarded (staff recipient); 1 param: the new status. */
    TENANT_STATUS_CHANGED("tenant_status_changed", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** PLT-047: a patient's privacy request has used 75% of its legal period (staff recipient: the owners); 1 param: whole days left. No patient data. */
    DSR_DUE_REMINDER("dsr_due_reminder", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** PLT-048: 48 hours before an erasure runs (the person who asked; utility, no consent needed); 1 param: the date it runs. No clinical or personal content. */
    ERASURE_NOTICE("erasure_notice", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** PLT-048: the erasure is paused by a legal hold; no params (the reason stays with the clinic and the DPO). */
    ERASURE_ON_HOLD("erasure_on_hold", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** PLT-048: the erasure is done; 2 params: what was erased and what is kept with how long (data classes only, no patient data). */
    ERASURE_COMPLETED("erasure_completed", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** COM-051: a privacy request raised in WhatsApp was closed (the person who asked; utility, no consent needed); 2 params: the case reference and the outcome word (done or declined). No patient data. The clinic's template is a Meta approval (external). */
    DSR_STATUS("dsr_status", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** PHL-026: a purchase order is ready for the supplier (a business contact, no consent class); 2 params: the PO number and the document link. No patient data. */
    PURCHASE_ORDER_SENT("purchase_order_sent", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** PLT-060: planned maintenance, sent to each active owner at least 24 h ahead (staff recipient); 3 params: the clinic-local start date, start time and end time. No patient data. The clinic's template is a Meta approval (external). */
    MAINTENANCE_NOTICE("maintenance_notice", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** PHL-058: a referring doctor's patient report is ready (a business contact; the patient's consent was taken at registration and is checked before); 1 param: the link. NO patient, NO value, NO test name. The clinic's template is a Meta approval (external). */
    LAB_REFERRER_REPORT("lab_referrer_report", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** CLN-058: a paid video consultation is booked; 2 params: the date and the time (clinic time). No name, no doctor, no reason. */
    TELECONSULT_CONFIRMED("teleconsult_confirmed", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** CLN-058: the joining link, requested only after payment and sent 10 minutes before the start; 2 params: the time and the link. */
    TELECONSULT_JOIN("teleconsult_join", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** CLN-058: the unpaid video slot was released after the 15-minute hold; no params. */
    TELECONSULT_HOLD_EXPIRED("teleconsult_hold_expired", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS),
    /** COM-047: the optional pre-visit form after a booking; 2 template params (first name, doctor) plus ONE extra last value, the single-use Flow token, which goes to the Flow button, not the text. No health wording. */
    VISIT_INTAKE_OFFER("visit_intake_offer", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** COM-058: the automatic acknowledgement of a complaint raised in WhatsApp (the person who complained; utility, no consent needed); 2 params: first name, the public reference. Never the complaint text. */
    COMPLAINT_ACK("complaint_ack", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** COM-058: the complaint was closed (the person who complained); 2 params: first name, the public reference. Never the resolution note. */
    COMPLAINT_STATUS("complaint_status", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** COM-058: a complaint was escalated to the next level (staff recipient: the owners); 2 params: the public reference, the new level (L2 or L3). No patient data. The clinic's template is a Meta approval (external). */
    COMPLAINT_ESCALATED("complaint_escalated", ConsentClass.NONE, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_ONLY),
    /** ACC-022: the desk moved the waiting patient to another doctor of the same department; 3 params: first name, doctor's display name, new token number. No clinical content. */
    QUEUE_REASSIGNED("queue_reassigned", ConsentClass.MESSAGING, Priority.TRANSACTIONAL, ChannelPolicy.WHATSAPP_THEN_SMS);

    private final String code;
    private final ConsentClass consentClass;
    private final Priority defaultPriority;
    private final ChannelPolicy channelPolicy;

    NotificationPurpose(String code, ConsentClass consentClass, Priority defaultPriority, ChannelPolicy channelPolicy) {
        this.code = code;
        this.consentClass = consentClass;
        this.defaultPriority = defaultPriority;
        this.channelPolicy = channelPolicy;
    }

    public String code() { return code; }

    public String templateKey() { return code; }

    /** COM-047: values the caller passes beyond the template's {{n}} slots (a Flow button token the Comms Gateway puts in the button). */
    public int extraParams() { return this == VISIT_INTAKE_OFFER ? 1 : 0; }

    /** COM-043: the reminder templates carry Confirm / Reschedule / Cancel quick-reply buttons for the appointment (the Comms Gateway signs them). */
    public boolean carriesAppointmentButtons() { return this == APPT_REMINDER_24H || this == APPT_REMINDER_2H || this == APPT_NUDGE; }

    public ConsentClass consentClass() { return consentClass; }

    public Priority defaultPriority() { return defaultPriority; }

    public ChannelPolicy channelPolicy() { return channelPolicy; }

    /** COM-025: the patient preference category that can switch this purpose off (and that caregivers may be copied on); null = never optional. */
    public String preferenceCategory() {
        return switch (this) {
            case APPT_REMINDER_24H, APPT_REMINDER_2H, APPT_NUDGE -> "careReminders";
            case RECALL_DUE -> "recalls";
            case REVIEW_REQUEST -> "reviews";
            default -> null;
        };
    }

    public static NotificationPurpose ofCode(String code) {
        for (NotificationPurpose p : values()) {
            if (p.code.equals(code)) {
                return p;
            }
        }
        throw new IllegalArgumentException("unknown notification purpose " + code);
    }
}
