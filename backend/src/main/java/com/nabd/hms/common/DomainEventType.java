package com.nabd.hms.common;

/**
 * OPS-015: the v1 domain event catalogue (docs/architecture/events.md). Each type has a JSON Schema for its data at
 * api/events/&lt;type&gt;.schema.json and a log-only {@link OutboxEventHandler} from {@link DomainEventHandlers} until a
 * real consumer (OPS-016 relay) takes over. Additive changes stay in v1; a breaking change is a new .v2 constant.
 */
public enum DomainEventType {
    /** ACC-027: a freed slot was offered to a waitlist entry (15 minutes). Consumer: patient-access-edge (sends the offer buttons for chat entries). */
    WAITLIST_OFFER_MADE("scheduling.waitlist.offer_made.v1", "core/scheduling"),
    /** ACC-027: a waitlist offer was accepted and the booking made. Consumers: patient-access-edge, core.realtime. */
    WAITLIST_OFFER_ACCEPTED("scheduling.waitlist.offer_accepted.v1", "core/scheduling"),
    APPOINTMENT_BOOKED("scheduling.appointment.booked.v1", "core/scheduling"),
    APPOINTMENT_CANCELLED("scheduling.appointment.cancelled.v1", "core/scheduling"),
    APPOINTMENT_RESCHEDULED("scheduling.appointment.rescheduled.v1", "core/scheduling"),
    APPOINTMENT_NO_SHOW("scheduling.appointment.no_show.v1", "core/scheduling"),
    APPOINTMENT_ARRIVED("scheduling.appointment.arrived.v1", "core/scheduling"),
    QUEUE_ENTRY_CREATED("visit.queue_entry.created.v1", "core/visit"),
    VISIT_CHECKED_IN("visit.checked_in.v1", "core/visit"),
    /** ACC-033: a patient's self check-in was refused (outside the geofence, no appointment today) and a desk exception opened. Ids and the reason code only. Consumer: core.visit (exceptions). */
    VISIT_CHECKIN_ATTEMPT_FAILED("visit.checkin_attempt.failed.v1", "core/visit"),
    QUEUE_ENTRY_CHANGED("visit.queue_entry.changed.v1", "core/visit"),
    VISIT_COMPLETED("visit.completed.v1", "core/visit"),
    /** ACC-020: a station of a multi-station visit was completed and the next leg opened. Ids and the station position only. */
    VISIT_STATION_COMPLETED("visit.station.completed.v1", "core/visit"),
    DOCTOR_DELAY_CHANGED("scheduling.doctor_delay.changed.v1", "core/scheduling"),
    /** ACC-024: a delay was announced or its minutes changed (ids, minutes, session end). Consumers: patient-edge fan-out, core.visit ETA engine, core.realtime. */
    DOCTOR_DELAY_ANNOUNCED("scheduling.doctor_delay.announced.v1", "core/scheduling"),
    /** ACC-024: a delay was cleared by the desk (a lapse at session end is time-based and has no event). */
    DOCTOR_DELAY_CLEARED("scheduling.doctor_delay.cleared.v1", "core/scheduling"),
    /** ACC-024: the doctor paused the queue; the reason code stays private. */
    QUEUE_PAUSED("scheduling.queue.paused.v1", "core/scheduling"),
    DOCTOR_STATUS_CHANGED("scheduling.doctor_status.changed.v1", "core/scheduling"),
    RX_SIGNED("clinical.rx.signed.v1", "core/clinical"),
    RX_ALERT_DECIDED("clinical.rx_alert.decided.v1", "core/clinical"),
    ALLERGY_CHANGED("clinical.allergy.changed.v1", "core/clinical"),
    /** CLN-013: a doctor referred a patient to another department (ids only; the letter is a clinical document). */
    REFERRAL_CREATED("clinical.referral.created.v1", "core/clinical"),
    /** CLN-059: a teleconsult ended (queue entry id, duration in seconds and modality only). Consumers: core.visit (the visit record), core.reporting. */
    TELECONSULT_ENDED("clinical.teleconsult.ended.v1", "core/clinical"),
    INVOICE_PAID("billing.invoice.paid.v1", "core/billing"),
    /** PLT-035: the visit's bill was settled at its terminal billing stop (checkout). Consumer: queue.InvoiceSettledConsumer (visit status). */
    INVOICE_SETTLED("billing.invoice.settled.v1", "core/billing"),
    PAYMENT_RECORDED("billing.payment.recorded.v1", "core/billing"),
    REFUND_APPROVED("billing.refund.approved.v1", "core/billing"),
    /** FIN-003: a visit invoice was created at its first checkout (CheckoutService.checkout). Consumers: core.reporting, core.realtime. */
    INVOICE_ISSUED("billing.invoice.issued.v1", "core/billing"),
    /** FIN-031: a patient was enrolled in a membership plan (ids and the member count only). */
    BILLING_MEMBERSHIP_ENROLLED("billing.membership.enrolled.v1", "core/billing"),
    /** FIN-013: an approved refund issued a credit note (RefundService.approve). Consumers: core.reporting, comms-gateway. */
    CREDIT_NOTE_ISSUED("billing.credit_note.issued.v1", "core/billing"),
    GATEWAY_REFUND_PROCESSED("billing.gateway_refund.processed.v1", "core/billing"), // FIN-021
    /** FIN-019: the owner connected the clinic's own payment gateway (GatewayAccountService.connect). Consumer: control-plane (activation funnel), none yet. */
    GATEWAY_CONNECTED("billing.gateway.connected.v1", "core/billing"),
    /** FIN-020: a payment link / QR was paid and the payment recorded (PaymentIntentService.applyPaid). Consumers: core.realtime, comms-gateway, core.reporting; none yet. */
    PAYMENT_INTENT_PAID("billing.payment_intent.paid.v1", "core/billing"),
    CONSENT_CHANGED("consent.changed.v1", "core/patient"),
    /** HOS-002: the owner changed a hospital module between off, native and partner. Ids and mode codes only. Consumers: core.realtime, staff-web nav cache, core.worker partner adapters. */
    HOSPITAL_MODULE_MODE_CHANGED("organization.hospital_module.mode_changed.v1", "core/organization"),
    ORGANIZATION_CONFIG_CHANGED("organization.config.changed.v1", "core/organization"),
    TENANT_REGION_PINNED("organization.tenant.region_pinned.v1", "core/organization"),
    /** PLT-062: the cell finished a Control Plane provisioning saga (go_live command). Consumer: control-plane/provisioning (marks the job cell-confirmed). */
    TENANT_PROVISIONED("organization.tenant.provisioned.v1", "core/organization"),
    /** ADM-020: every tenant lifecycle move (TenantLifecycleService). Consumers: comms-gateway, control-plane/subscriptions. */
    TENANT_STATUS_CHANGED("organization.tenant.status_changed.v1", "core/organization"),
    /** ADM-003: a self-serve trial's provisioning job finished (go_live of a trial job). Consumers: none yet (control-plane/provisioning read model). */
    PROVISIONING_JOB_COMPLETED("provisioning.job.completed.v1", "core/organization"),
    /** ADM-003: the trial clinic is live (same go_live). Consumers: none yet (sales funnel, comms-gateway welcome). */
    PROVISIONING_TRIAL_STARTED("provisioning.trial.started.v1", "core/organization"),
    ORGANIZATION_BRANCH_CREATED("organization.branch.created.v1", "core/organization"),
    ROLE_CHANGED("iam.role.changed.v1", "core/iam"),
    STAFF_CHANGED("iam.staff.changed.v1", "core/iam"),
    /** ADM-018: an owner suspended a staff member (sessions already revoked). Consumers: core.realtime (log-only until the relay takes over). */
    STAFF_SUSPENDED("iam.staff.suspended.v1", "core/iam"),
    /** ADM-032: a licence reached a 60/30/7-day reminder threshold. Consumer: LicenceEvents.Expiring (WhatsApp to holder and owners). */
    LICENCE_EXPIRING("organization.licence.expiring.v1", "core/organization"),
    /** ADM-032: a clinician licence lapsed (holder hidden from online booking). Consumer: LicenceEvents.Lapsed. */
    LICENCE_LAPSED("organization.licence.lapsed.v1", "core/organization"),
    SESSION_REVOKED("iam.session.revoked.v1", "core/iam"),
    /** PLT-023: a person entered another branch of their brand with the same login (BranchService). Consumer: core.audit. */
    BRANCH_SWITCHED("iam.branch.switched.v1", "core/iam"),
    CATALOGUE_CHANGED("billing.catalogue.changed.v1", "core/billing"),
    NOTIFICATION_REQUESTED("comms.notification.requested.v1", "core/messaging"),
    NOTIFICATION_CANCELLED("comms.notification.cancelled.v1", "core/messaging"),
    INBOUND_RECEIVED("comms.inbound.received.v1", "core/messaging"),
    MESSAGE_STATUS_CHANGED("comms.message.status_changed.v1", "core/messaging"),
    /** COM-032: produced by services/comms-gateway; Core fans it out to the inbox SSE topic. */
    THREAD_MODE_CHANGED("comms.thread.mode_changed.v1", "core/messaging"),
    THREAD_TAGGED_CLINICAL("comms.thread.tagged_clinical.v1", "core/messaging"),
    ORGANIZATION_IMPORT_COMPLETED("organization.import.completed.v1", "core/organization"),
    DRUG_MASTER_VERSION_ACTIVATED("clinical.drug_master.version_activated.v1", "core/clinical"),
    PLATFORM_ENTITLEMENTS_CHANGED("platform.entitlements.changed.v1", "core/platform"),
    /** PLT-060: a planned maintenance window was scheduled for this clinic. Consumer: platform.maintenance.MaintenanceScheduledNotifier (WhatsApp to the owners). */
    PLATFORM_MAINTENANCE_SCHEDULED("platform.maintenance.scheduled.v1", "core/platform"),
    /** PLT-051: a privacy / security incident case was opened. Consumer: platform.incident.DpoPager (pages the compliance_dpo operators; once per case). */
    PLATFORM_INCIDENT_OPENED("platform.incident.opened.v1", "core/platform"),
    PLANS_PLAN_PUBLISHED("plans.plan.published.v1", "core/platform"),
    PRIVACY_NOTICE_PUBLISHED("organization.privacy_notice.published.v1", "core/organization"),
    BOOKING_ROUTED("scheduling.booking.routed.v1", "core/scheduling"),
    SENDER_THROTTLED("comms.sender.throttled.v1", "core/messaging"),
    SENDER_ACTIVATED("comms.sender.activated.v1", "core/messaging"),
    /** PLT-038: the nightly audit-chain verify found a broken chain (AuditChainSealer). Consumer: platform.incident.AuditChainFailureIntake opens an incident case (PLT-051); the page is also the metric alert. */
    AUDIT_CHAIN_VERIFY_FAILED("shared.audit_chain.verify_failed.v1", "core/shared"),
    ATTACHMENT_SCANNED("shared.attachment.scanned.v1", "core/shared"),
    CALENDAR_CHANGED("organization.calendar.changed.v1", "core/organization"),
    PATIENT_LINK_OPENED("patient.link.opened.v1", "core/patient"),
    PATIENT_SECURE_LINK_ISSUED("patient.secure_link.issued.v1", "core/patient"),
    PATIENT_SECURE_LINK_OPENED("patient.secure_link.opened.v1", "core/patient"),
    PHARMACY_STOCK_BATCH_CHANGED("pharmacy.stock.batch_changed.v1", "core/pharmacy"),
    DISCOUNT_APPROVAL_REQUESTED("billing.discount.approval_requested.v1", "core/billing"),
    DISCOUNT_APPROVAL_DECIDED("billing.discount.approval_decided.v1", "core/billing"),
    PAYOUT_STATEMENT_APPROVED("billing.payout_statement.approved.v1", "core/billing"),
    PHARMACY_STOCK_TAKE_POSTED("pharmacy.stock_take.posted.v1", "core/pharmacy"),
    PHARMACY_WORKLIST_ENTRY_CREATED("pharmacy.worklist.entry_created.v1", "core/pharmacy"),
    PHARMACY_WORKLIST_STATUS_CHANGED("pharmacy.worklist.status_changed.v1", "core/pharmacy"),
    PHARMACY_RETURN_ACCEPTED("pharmacy.return.accepted.v1", "core/pharmacy"),
    PHARMACY_DISPENSED("pharmacy.dispensed.v1", "core/pharmacy"),
    PHARMACY_VERIFICATION_LINE_REFUSED("pharmacy.verification.line_refused.v1", "core/pharmacy"), // PHL-017
    PHARMACY_REGISTER_ENTRY_RECORDED("pharmacy.register.entry_recorded.v1", "core/pharmacy"),
    /** PHL-024: the nightly reconciliation found a controlled-drug register balance that differs from the batch on hand (ids and register type only). */
    PHARMACY_REGISTER_BALANCE_MISMATCH("pharmacy.register.balance_mismatch.v1", "core/pharmacy"),
    PHARMACY_REFILL_DUE("pharmacy.refill.due.v1", "core/pharmacy"),
    PHARMACY_RX_READY_FOR_PICKUP("pharmacy.rx.ready_for_pickup.v1", "core/pharmacy"),
    PATIENT_PROXY_CHANGED("patient.proxy.changed.v1", "core/patient"),
    /** IDC-005: a WhatsApp booker's consent decisions were attached to the new patient. Opaque ref, purposes granted, notice version. */
    PATIENT_CONSENT_CAPTURED("patient.consent.captured.v1", "core/patient"),
    /** IDC-010: a caregiver added a family member from chat. Opaque refs and the minor flag only. */
    PATIENT_MEMBER_ADDED("patient.member.added.v1", "core/patient"),
    PATIENT_GUARDIAN_HANDOVER_DUE("patient.guardian.handover_due.v1", "core/patient"),
    PATIENT_GUARDIAN_HANDOVER_COMPLETED("patient.guardian.handover_completed.v1", "core/patient"),
    /** IDC-033: a clinic patient was linked to a Nabd Person (L1 by OTP, or raised to L2 by a verified ABHA). Ids and the assurance level only. */
    IDENTITY_PERSON_LINKED("identity.person.linked.v1", "core/identity"),
    /** IDC-037: a doctor's council registration was verified (by the registry API or an operator's document review). Ids, registry code and end date only. Consumers: core.organization, patient-edge. */
    IDENTITY_REGISTRATION_VERIFIED("identity.registration.verified.v1", "core/identity"),
    /** IDC-057: a closed visit was linked as an ABDM care context (at the gateway, or by the patient from her ABHA app). Ids only: tenant and encounter. Consumer: core.reporting (log-only until it exists). */
    IDENTITY_ABDM_CARE_CONTEXT_LINKED("identity.abdm.care_context_linked.v1", "core/identity"),
    /** IDC-040: a facility asked for a patient's consent to read her records (ids and the public reference only). Consumers: comms-gateway (asks the patient), core.realtime. */
    CONSENT_ARTEFACT_REQUESTED("consent.artefact.requested.v1", "core/consent"),
    /** IDC-040: both approvals are in and the artefact was signed; it now permits access until validUntil. Consumers: comms-gateway, core.realtime. */
    CONSENT_ARTEFACT_ACTIVATED("consent.artefact.activated.v1", "core/consent"),
    /** IDC-040: the providing facility narrowed the categories (never widened); the patient is told. Consumer: comms-gateway. */
    CONSENT_ARTEFACT_NARROWED("consent.artefact.narrowed.v1", "core/consent"),
    /** IDC-058: an ABDM consent notified by the HIE-CM was mirrored into the consent plane (ids and the external reference only). Consumer: core.exchange. */
    CONSENT_ARTEFACT_MIRRORED("consent.artefact.mirrored.v1", "core/consent"),
    ORGANIZATION_EXPORT_READY("organization.export.ready.v1", "core/organization"),
    TEMPLATE_STATUS_CHANGED("comms.template.status_changed.v1", "core/messaging"),
    MEDIA_ATTACHED("comms.media.attached.v1", "core/messaging"), // COM-033: published by the Comms Gateway, ids only
    APPOINTMENT_CONFIRMED("scheduling.appointment.confirmed.v1", "core/scheduling"),
    RECALL_CREATED("engagement.recall.created.v1", "core/engagement"),
    /** COM-054: the first recall_due message of a recall order was requested. Ids and the due date only. */
    RECALL_DUE("engagement.recall.due.v1", "core/engagement"),
    /** COM-046: a patient pressed "Not well" on the day-after check-in. Ids only. */
    ENGAGEMENT_CHECKIN_NOT_WELL("engagement.checkin.not_well.v1", "core/engagement"),
    /** COM-047: a patient submitted the optional pre-visit form (patient-reported, unreviewed). Ids only. */
    ENGAGEMENT_INTAKE_SUBMITTED("engagement.intake.submitted.v1", "core/clinical"),
    /** COM-058: a complaint was opened (desk or chat). Ids, level and the privacy flag only. */
    ENGAGEMENT_COMPLAINT_OPENED("engagement.complaint.opened.v1", "core/engagement"),
    ENGAGEMENT_FEEDBACK_RECEIVED("engagement.feedback.received.v1", "core/engagement"),
    /** COM-059: a referred patient's first visit was paid and the referrer's reward was decided (ids, reward type and credit only). Billing issues the credit. */
    ENGAGEMENT_REFERRAL_QUALIFIED("engagement.referral.qualified.v1", "core/engagement"),
    SPECIALTY_PROFILE_ASSIGNED("specialty.profile.assigned.v1", "core/specialty"),
    /** COM-025: a patient's notification preferences changed (desk PUT or the WhatsApp Settings menu). Ids and version only. */
    PATIENT_NOTIFICATION_PREFERENCES_CHANGED("patient.notification_preferences.changed.v1", "core/patient"),
    RX_REVOKED("clinical.prescription.revoked.v1", "core/clinical"),
    /** CLN-025: the prescriber routed a signed Rx to the clinic pharmacy or to the patient's choice. Ids, the choice and line counts only. */
    PRESCRIPTION_ROUTED("clinical.prescription.routed.v1", "core/clinical"),
    /** CLN-027: the desk recorded whether the patient bought the last prescription (adherence aid, consent-gated). Ids and the answer only; never where. */
    RX_PURCHASE_REPORTED("clinical.rx_purchase.reported.v1", "core/clinical"),
    /** PHL-034: a pharmacy of another clinic dispensed the issuer's network Rx. Written for the ISSUER tenant by exchange_rx_claim: ids and the pharmacy's display name, never a patient. */
    RX_DISPENSE_CLAIMED("exchange.rx.dispense_claimed.v1", "core/exchange"),
    MESSAGING_SETTINGS_CHANGED("organization.messaging_settings.changed.v1", "core/organization"),
    BREAK_GLASS_REVIEWED("iam.break_glass.reviewed.v1", "core/iam"),
    /** PLT-012: an emergency (break-glass) access grant started. Ids, reason code and times; never the free-text reason. */
    BREAK_GLASS_ACTIVATED("iam.break_glass.activated.v1", "core/iam"),
    /** PLT-012: a grant was ended early by its holder or by someone with staff:edit (a grant that simply expires is not an event). */
    BREAK_GLASS_ENDED("iam.break_glass.ended.v1", "core/iam"),
    /** CLN-028: the PrescriptionRecord bundle of a signed prescription was built and checked, and its ABDM care-context link is queued. Care context (encounter) id and bundle type only, no medicines. */
    EXCHANGE_CARE_CONTEXT_BUNDLE_READY("exchange.care_context.bundle_ready.v1", "core/exchange"),
    /** IDC-030: a break-glass grant was opened for ONE patient. Opaque refs and the expiry only; no reason, no clinical detail. */
    EXCHANGE_BREAK_GLASS_OPENED("exchange.break_glass.opened.v1", "core/exchange"),
    /** IDC-030: the reviewer recorded the outcome of a break-glass grant. Ids and the outcome only; never the note. */
    EXCHANGE_BREAK_GLASS_REVIEWED("exchange.break_glass.reviewed.v1", "core/exchange"),
    /** IDC-054: a receptionist's chain-directory lookup returned a sibling clinic's record of a Person (demographics only). Region, personId, tenantId; never a name or number. */
    EXCHANGE_CHAIN_DIRECTORY_LOOKED_UP("exchange.chain_directory.looked_up.v1", "core/exchange"),
    /** COM-044: a package was sold and paid at the desk; core.billing (packages) requests the package card message. Ids only. */
    PACKAGE_SOLD("billing.package.sold.v1", "core/billing"),
    /** FIN-026: one instalment of a package sold on a plan was collected. Ids, sequence and amount in minor units; no patient data. */
    PACKAGE_INSTALMENT_PAID("billing.package_instalment.paid.v1", "core/billing"),
    /** FIN-029: the remaining sessions of a package instance moved to a family member (once per instance). Ids only. comms-gateway sends the recipient's card; core.reporting reads it. */
    PACKAGE_INSTANCE_TRANSFERRED("billing.package_instance.transferred.v1", "core/billing"),
    /** FIN-029: a package instance was replaced by an upgrade or downgrade; the old one is closed as 'replaced'. Ids only. */
    PACKAGE_INSTANCE_REPLACED("billing.package_instance.replaced.v1", "core/billing"),
    /** FIN-030: the patient approved some or all items of a treatment estimate; one open treatment request per approved item. Ids and counts only. */
    ESTIMATE_APPROVED("billing.estimate.approved.v1", "core/billing"),
    /** PHL-008: the clinic's daily stock-alert digest was handed to its one named recipient. Ids and counts only. */
    PHARMACY_STOCK_ALERTS_DIGEST_READY("pharmacy.stock.alerts_digest_ready.v1", "core/pharmacy"),
    /** PHL-026: a purchase order was sent to the supplier (a document link went out by WhatsApp or email). Ids, channel and line count; no contact details. */
    PHARMACY_PURCHASE_ORDER_SENT("pharmacy.purchase_order.sent.v1", "core/pharmacy"),
    /** PHL-027: a delivery was received against a purchase order (batches posted, damaged units quarantined). Ids only; no prices. */
    PHARMACY_GRN_POSTED("pharmacy.grn.posted.v1", "core/pharmacy"),
    /** CLN-016: a patient's clinical WhatsApp question was routed to the nurse's clinical inbox. Ids, priority and SLA time; never the text. */
    NURSING_INBOX_ITEM_CREATED("nursing.inbox_item.created.v1", "core/nursing"),
    /** CLN-016: a clinical inbox item passed its SLA unanswered (the charge nurse sees it red). Ids only. */
    NURSING_INBOX_ITEM_SLA_BREACHED("nursing.inbox_item.sla_breached.v1", "core/nursing"),
    /** CLN-017: a doctor handed a task to a nurse or a nurse role. Ids and the due time only; never the title or details. */
    NURSING_TASK_CREATED("nursing.task.created.v1", "core/nursing"),
    /** CLN-017: an unacknowledged nursing task passed its due time plus the escalation delay (the charge nurse sees it red). Ids only. */
    NURSING_TASK_ESCALATED("nursing.task.escalated.v1", "core/nursing"),
    SPECIALTY_PHOTO_ADDED("specialty.photo.added.v1", "core/specialty"),
    /** CLN-053: a child joined the growth-watch list (z below -2 SD, or a drop across two major percentile lines). Ids and the indicator only: never a measurement. */
    SPECIALTY_GROWTH_ALERT_RAISED("specialty.growth.alert_raised.v1", "core/specialty"),
    /** CLN-052: a guardian was sent the (one) reminder for a child's vaccine due or overdue. Ids and a count only: never the vaccine or dose. */
    /** CLN-046: a chronic-register enrolment is overdue for review by the grace period (the recall engine turns it into a recall). Ids only: never the condition or any reading. */
    SPECIALTY_REGISTER_REVIEW_OVERDUE("specialty.register.review_overdue.v1", "core/specialty"),
    SPECIALTY_VACCINE_DUE("specialty.vaccine.due.v1", "core/specialty"),
    /** CLN-049: a patch test was applied; carries the due instants of its 48 h and 72 h readings (the reading requests were filed in the same transaction). Ids and instants only. */
    SPECIALTY_PATCH_TEST_APPLIED("specialty.patch_test.applied.v1", "core/specialty"),
    /** CLN-049: a patient's photo follow-up is due and the reminder was asked of the notification port. Ids only: never the interval, site or any name. */
    SPECIALTY_PHOTO_FOLLOWUP_DUE("specialty.photo_followup.due.v1", "core/specialty"),
    /** CLN-055: a cast or splint was recorded with a planned removal date (the engagement recall list consumes it). Ids and the date only: never site, side or findings. */
    SPECIALTY_CAST_REMOVAL_DUE("specialty.cast_removal.due.v1", "core/specialty"),
    /** CLN-056: a pregnancy episode was started (ANC reminders consume it). Opaque patient ref and the working EDD only: never LMP, scan or risk flags. */
    SPECIALTY_PREGNANCY_STARTED("specialty.pregnancy.started.v1", "core/specialty"),
    /** CLN-048: a procedure session (peel, laser) was recorded and its order completed. Ids and a flag only: never settings, grades or care text. */
    SPECIALTY_SESSION_COMPLETED("specialty.session.completed.v1", "core/specialty"),
    /** CLN-051: a dental plan stage changed status or lab status. Ids and the stage status only; no stage name, tooth or lab partner. */
    SPECIALTY_DENTAL_PLAN_STAGE_CHANGED("specialty.dental_plan.stage_changed.v1", "core/specialty"),
    SPECIALTY_OBSERVATION_RECORDED("specialty.observation.recorded.v1", "core/specialty"),
    /** PHL-019: a counter (OTC) sale was invoiced and its stock issued. Ids, a count and the total only. */
    PHARMACY_OTC_SALE_COMPLETED("pharmacy.otc_sale.completed.v1", "core/pharmacy"),
    /** PHL-036: a bill made offline was synced into an invoice. Ids and the device-scoped provisional number only. */
    PHARMACY_OFFLINE_BILL_SYNCED("pharmacy.offline_bill.synced.v1", "core/pharmacy"),
    /** PHL-037: a synced offline bill disagreed with the server (oversold, price changed, expired batch, Rx unlinked or already dispensed) and went to the review inbox. Ids, type and severity only. */
    PHARMACY_SYNC_CONFLICT_RAISED("pharmacy.sync.conflict_raised.v1", "core/pharmacy"),
    /** PHL-009: a batch was taken off sale (by hand, by the nightly expiry pass or by a return into an expired batch). Ids and a reason code only. */
    PHARMACY_BATCH_QUARANTINED("pharmacy.batch.quarantined.v1", "core/pharmacy"),
    /** COM-015: produced by services/comms-gateway once per clinic and closed day: message counts and cost by channel and category. No PHI. */
    USAGE_REPORTED("comms.usage.reported.v1", "core/messaging"),
    /** ADM-016: a leaving clinic's rows were erased and its deletion certificate issued. Ids, the erase time and totals only. */
    ORGANIZATION_OFFBOARDING_ERASED("organization.offboarding.erased.v1", "core/organization"),
    /** ADM-047: a report was exported (Excel, CSV or PDF) through the audited export path. Ids, format and row count only. */
    REPORTING_EXPORT_CREATED("reporting.export.created.v1", "core/reporting"),
    /** ADM-051: a scheduled report run asked for one delivery (one recipient). Ids and the channel only: no report data, no address. */
    REPORTING_REPORT_DELIVERY_REQUESTED("reporting.report_delivery.requested.v1", "core/reporting"),
    /** PHL-041: a lab test or panel of the clinic's catalogue was added or changed. Ids only. */
    LAB_CATALOGUE_CHANGED("lab.catalogue.changed.v1", "core/lab"),
    LAB_ORDER_PLACED("lab.order.placed.v1", "core/lab"),
    /** PHL-045: samples were collected for a lab order. Order and sample ids. */
    LAB_SAMPLE_COLLECTED("lab.sample.collected.v1", "core/lab"),
    /** PHL-047: results of a sample were entered or changed (not yet validated). Order, sample and result ids only, no values. */
    LAB_RESULT_ENTERED("lab.result.entered.v1", "core/lab"),
    /** PHL-048: a pathologist validated (and so released) results of a sample. Order, sample and result ids and whether one is critical; no values. */
    LAB_RESULT_VALIDATED("lab.result.validated.v1", "core/lab"),
    /** PHL-048: a released result was amended to a new version; the ordering doctor and the patient are told (PHL-049). Ids and the version only. */
    LAB_RESULT_AMENDED("lab.result.amended.v1", "core/lab"),
    /** PHL-049: a lab report became available to the patient (auto-release, the doctor's or lab's release, the N-hour timer, or an amended version). Ids, version and how, no values. */
    LAB_REPORT_RELEASED("lab.report.released.v1", "core/lab"),
    /** PHL-050: a validated critical value opened an alert for the ordering doctor (the alert clock starts). Ids only, no value. */
    LAB_CRITICAL_VALUE_RAISED("lab.critical_value.raised.v1", "core/lab"),
    /** PHL-050: the escalation chain finished a step (1 in-app, 2 WhatsApp/SMS, 3 duty doctor or owner, 4 lab manager must phone). Ids and the step only. */
    LAB_CRITICAL_VALUE_ESCALATED("lab.critical_value.escalated.v1", "core/lab"),
    /** PHL-050: a doctor acknowledged a critical value with an action; escalation stopped. Ids and the minutes to acknowledge only. */
    LAB_CRITICAL_VALUE_ACKNOWLEDGED("lab.critical_value.acknowledged.v1", "core/lab"),
    /** CLN-015: a doctor reviewed a result in the results inbox (plain review, or a critical value acknowledged with read-back; the lab's escalation stops). Ids and the outcome only, no value, no read-back text. */
    CLINICAL_RESULT_ACKNOWLEDGED("clinical.result.acknowledged.v1", "core/clinical"),
    /** PHL-054: a daily QC run broke a Westgard reject rule; validation of those analytes is blocked until a corrective action and a passing run. Ids and the rule names only. */
    LAB_QC_RUN_REJECTED("lab.qc.run_rejected.v1", "core/lab"),
    /** PHL-044: an order's status changed in the worklist (ordered -> collected -> ...). Ids only, no PHI. */
    LAB_ORDER_STATUS_CHANGED("lab.order.status_changed.v1", "core/lab"),
    /** PHL-046: a sample was rejected at the bench and its tests go back to collection. Ids and the reason code only. */
    LAB_SAMPLE_REJECTED("lab.sample.rejected.v1", "core/lab"),
    /** PHL-055: a manifest of tests was dispatched to a partner lab. Tenant, manifest and partner lab ids only, no PHI. */
    LAB_SEND_OUT_DISPATCHED("lab.send_out.dispatched.v1", "core/lab"),
    /** ADM-042: an alert of the owner's live operations board became active (doctor late, pharmacy wait, booking requests waiting). A code and a severity only. */
    REPORTING_OPS_ALERT_RAISED("reporting.ops_alert.raised.v1", "core/reporting"),
    /** PLT-024: a patient linked to a sibling branch; staff can now access shared record (cross-brand). Ids only, no PHI. */
    PATIENT_BRANCH_LINK_CREATED("patient.branch_link.created.v1", "core/patient"),
    /** FIN-036: a clinic's insurance coverage set for one patient (payer + plan + policy). Ids and coverage dates only. */
    INSURANCE_COVERAGE_SET("billing.insurance.coverage_set.v1", "core/billing"),
    /** FIN-038: a cashless claim was accepted by the claims partner (claim id and payer id only). Consumer: core.reporting (not built: log-only). */
    INSURANCE_CLAIM_SUBMITTED("insurance.claim.submitted.v1", "core/insurance"),
    /** FIN-038: a claim reached full settlement (claim id, total paid and total deducted in minor units). Consumers: core.billing, core.reporting (not built: log-only). */
    INSURANCE_CLAIM_SETTLED("insurance.claim.settled.v1", "core/insurance"),
    /** FIN-011: an invoice was accepted by the GSTR-1 export system (or rejected with reason). Invoice id and status only. */
    EINVOICE_ACCEPTED("billing.einvoice.accepted.v1", "core/billing"),
    /** PLT-047: a data subject request (DSR) was received for export. Subject id, clinics, submission date, deadline, status only. */
    PATIENT_DSR_RECEIVED("patient.dsr.received.v1", "core/patient"),
    /** PLT-047: a patient data export package was built and secured (72h OTP link issued). Package id, link, expiry only. */
    PATIENT_DSR_EXPORT_READY("patient.dsr.export_ready.v1", "core/patient"),
    /** IDC-022: a correction request was closed (applied, amended or refused). Ids and the outcome only. */
    PATIENT_DSR_COMPLETED("patient.dsr.completed.v1", "core/patient"),
    /** PLT-048: the owner approved an erasure request; it runs at executeAt (at least 48 hours later). Ids and the time only. */
    PATIENT_ERASURE_SCHEDULED("patient.erasure.scheduled.v1", "core/patient"),
    PATIENT_RETENTION_RUN_COMPLETED("patient.retention.run_completed.v1", "core/patient"),
    /** PLT-048: an erasure finished and every module reported done. Ids and the kinds of data kept (no patient data). */
    PATIENT_ERASURE_COMPLETED("patient.erasure.completed.v1", "core/patient"),
    /** OPS-007: the patient registry read model changed for one patient. Ids only. */
    PATIENT_REGISTRY_SUMMARY_UPDATED("patient.registry_summary.updated.v1", "core/patient"),
    /** IDC-028: a clinical row's sensitivity labels changed (on write, by the author's mark or by the backfill). Ids and category codes only. */
    CLINICAL_RECORD_SENSITIVITY_CHANGED("clinical.record.sensitivity_changed.v1", "core/clinical"),
    /** CLN-011: clinic or doctor clinical defaults changed (field names only, no clinical content). */
    CLINICAL_SETTINGS_CHANGED("clinical.settings.changed.v1", "core/clinical"),
    /** IDC-029: the facility access policy (visibility mode, department cells, sensitive-category rules) changed. Version and actor id only. */
    ACCESS_POLICY_CHANGED("organization.access_policy.changed.v1", "core/organization"),
    /** ACC-051: the owner switched the clinic's aggregator listing on or off. Tenant id and the new state only; the Edge indexes or delists. */
    LISTING_CHANGED("organization.listing.changed.v1", "core/queue"),
    /** FIN-037: the insurer decided a cashless pre-authorisation or enhancement (approved, partially approved or rejected). Ids, status and the approved amount in minor units only. */
    INSURANCE_PREAUTH_DECIDED("insurance.preauth.decided.v1", "core/billing");

    private final String type;
    private final String source;

    DomainEventType(String type, String source) {
        this.type = type;
        this.source = source;
    }

    /** CloudEvents {@code type}, also the outbox event_type the dispatcher routes on. */
    public String type() {
        return type;
    }

    /** CloudEvents {@code source}. */
    public String source() {
        return source;
    }
}
