# Domain events (OPS-015): the contract

This is the contract that the relay (OPS-016), the consumers (OPS-017) and the Valkey revocation cache (OPS-020) build on.
They use the envelope as it is defined here. Changing it needs a new `.v2` type, not an edit.

## 1. How an event is published

- There is one write path, the existing transactional outbox (`outbox_events`, ADR-03). There is no second outbox.
- A producer calls `EventPublisher.publish(tenantId, DomainEventType.X, aggregateId, data)` inside its own `@Transactional`
  business method. The event row commits only if the business write commits. A rollback leaves no event (tested).
- `event_type` stays the dispatcher's routing key. For a domain event it equals `ce_type`. Older event types such as
  `whatsapp.send`, OTP and break-glass keep `ce_type NULL` and are not domain events.
- Columns added by V1550: `ce_type`, `ce_source`, `aggregate_id` (the CloudEvents `subject`), `trace_parent` and
  `schema_version` (default 1).
- Trigger `trg_outbox_ce_version` (V1550) sets `data.version` to the row id. A later change to the same aggregate waits
  on that aggregate's row lock, so it always gets a higher id. That makes `version` a monotonic number per aggregate.
  Consumers drop any event whose `version` is not higher than the last one they applied for that `subject`.
- Trigger `trg_outbox_notify` (V1551) runs `AFTER INSERT ... FOR EACH STATEMENT` and calls `pg_notify('outbox', '')`.
  Postgres merges identical notifications within one transaction, so a transaction that publishes N events wakes
  `LISTEN outbox` exactly once, at commit. A rollback sends no notification (tested).
- Every catalogue type has one `OutboxEventHandler` bean. `DomainEventHandlers` registers a log-only handler per type, so
  the dispatcher marks these rows done instead of retrying "no handler" forever. **OPS-016:** in a region with Valkey
  the dispatcher no longer claims domain rows at all and the Streams relay owns them (section 8). The log-only
  handlers stay for deployments without Valkey, where no stream exists.

## 2. Envelope: CloudEvents 1.0, structured JSON

View `outbox_cloudevents` (security_invoker, so outbox RLS still applies) is the only place that renders the envelope.
Its schema is `api/events/cloudevent.schema.json`.

| attribute | value |
|---|---|
| `specversion` | `"1.0"` |
| `id` | `outbox_events.id` as a string. It is the dedupe key and is unique within a region database |
| `source` | `core/<module>`, e.g. `core/visit` |
| `type` | `<domain>.<entity>.<verb>.v<n>`, e.g. `visit.queue_entry.created.v1` |
| `time` | the commit transaction's `created_at`, UTC RFC 3339 |
| `subject` | the aggregate id (uuid) |
| `tenantid` | the tenant uuid |
| `region` | the tenant's cell code: `in`, `ae`, `sa` or `qa`, from `tenants.region_code` (extension attribute, OPS-061) |
| `traceparent` | W3C trace context of the HTTP request that published the event (see section 4). Absent for jobs |
| `dataschema` | `urn:nabd:event-schema:<type>`, which is the `$id` of `api/events/<type>.schema.json` |
| `datacontenttype` | `application/json` |
| `data` | the event data, described below |

Stream names for the relay are `ev:<region>:<domain>`, where `<domain>` is the first segment of `type`. For example,
`visit.queue_entry.created.v1` goes to `ev:in:visit`.

## 3. Data rules

- `data` holds only `tenantId`, aggregate ids, status and code values, and `version`. It never holds PHI. Consumers that
  need details read the API, where access checks, consent and the PHI read audit apply.
- A field whose name contains a word on `api/events/phi-denylist.txt` fails CI. The list includes name, phone, dob and
  text.
- Every string field is bounded by a format, enum, const or pattern, so free text cannot slip in.
- The serialised envelope must be smaller than 2 KB.
- `additionalProperties: false`. Schema evolution within v1 is additive only: a new optional field or a new enum value.
  Anything else is a new `.v2` type, published alongside v1 until v1 has no consumers left.

## 4. Trace context

`EventPublisher` stores a traceparent in this order of preference:

1. The current OpenTelemetry span, when the agent is attached (production image).
2. Otherwise, the request's own `traceparent` header, only if it is a valid W3C value (a regex check, never free text).
3. Otherwise, nothing.

The relay passes it on as the CloudEvents `traceparent` extension, so one trace spans HTTP -> outbox -> consumer.

## 5. Catalogue (21 types, `DomainEventType`)

| type | producer (business action) | data besides tenantId, version |
|---|---|---|
| `scheduling.waitlist.offer_made.v1` | WaitlistService.offerSlot (ACC-027): a freed slot is offered to a waiting entry for 15 minutes; one per offer (several in broadcast mode). Consumer patient-access-edge (sends the offer buttons for chat entries) | offerId, waitlistEntryId, doctorId, slotStart, expiresAt |
| `scheduling.waitlist.offer_accepted.v1` | WaitlistService.acceptFromChat / accept (ACC-027): the offer was accepted and the appointment booked. Consumer patient-access-edge | offerId, appointmentId |
| `scheduling.appointment.booked.v1` | AppointmentService.book | appointmentId, doctorId, startTime, status |
| `scheduling.appointment.cancelled.v1` | AppointmentService.cancel | appointmentId, doctorId, startTime, status, by?, reasonCode?, cancelledAt? (ACC-006: who and a coded reason; `clinic_initiated` when a patient took an offered alternative; FIN-021: cancelledAt for the deposit window) |
| `scheduling.appointment.rescheduled.v1` | AppointmentService.reschedule (subject = new appointment) | + previousAppointmentId, previousStartTime, by?, reasonCode? |
| `scheduling.appointment.no_show.v1` | NoShowService (ACC-025): staff mark or the grace-period job; consumers: realtime (SseFanoutConsumer), ETA recompute runs in-process, patient-edge rebook message (waits on the edge consumer) | appointmentId, doctorId, markedBy (`system`\|`staff`) |
| `scheduling.appointment.arrived.v1` | QueueService.checkIn with an appointment | appointmentId, doctorId, queueEntryId, status |
| `scheduling.booking.routed.v1` | BookingRequestService (ACC-009/010): a booking routed (outcome `confirmed` or `requested`), a request decided (`confirmed`, `declined`), offered other slots (`suggested`) or past its SLA (`escalated`). One type for the four stories events (requested/confirmed/declined/escalated). Never carries the patient's note | appointmentId, doctorId, startTime, outcome, channel?, decisionSource?, reviewReason?, slaDueAt?, reasonCode?, offerId?, slots?, expiresAt?, reviewerRole?, notifyOwner?, offerKind? (ACC-006: `change` = alternatives offered for a confirmed booking staff moved or blocked; the Edge answers through `/internal/v1/tenants/{tid}/change-offers/{offerId}/accept`) |
| `visit.queue_entry.created.v1` | QueueService.checkIn, transfer (new leg) | entryId, doctorId, queueDate, status |
| `visit.checked_in.v1` | QueueService.checkIn (ACC-003): a token was issued, scheduled or walk-in | entryId, doctorId, queueDate, tokenNumber, source |
| `visit.queue_entry.changed.v1` | every status move (CAS), priority reorder, consult extend (ACC-015, stands in for `visit.consult.extended.v1`), call-next (ACC-012), doctor reassign (ACC-022) | entryId, doctorId, queueDate, status, fromStatus?, priority?, extendedMinutes?, orderReason?, fromDoctorId?, newToken?, previousToken? (ACC-022 reassign) |
| `visit.completed.v1` | the checkout move to completed (subject = encounter) | encounterId, entryId, doctorId, queueDate, status |
| `visit.station.completed.v1` | JourneyService.completeStation (ACC-020): a station of a multi-station visit was left and the next leg opened in waiting (subject = encounter; no patient id). Consumers: core.visit ETA engine (the new leg's creation already recomputes), core.realtime, patient-edge: log-only handler until they exist | encounterId, stationSeq, nextQueueEntryId |
| `organization.calendar.changed.v1` | CalendarService (ADM-028): a template applied, a holiday's effect set (closed, short with hours, open), a holiday added or removed. Dates and effects only; slot generation reads the calendar live, so the event is for caches and the move-bookings job | dates[{date, effect, hours?}] |
| `organization.messaging_settings.changed.v1` | MessagingSettingsService (COM-024): the owner saved messaging settings (PUT /v1/setup/messaging-settings) or quiet hours (PUT /v1/setup/calendar/quiet-hours); subject = the tenant. The whole settings ride along (clinic location and times only). Consumer comms-gateway (MessagingSettingsChangedHandler mirrors them for the send scheduler); note the gateway consumer reads ev:<region>:comms only, so this stream (ev:<region>:organization) needs the subscription IDC-008 also asks for | timeZone, quietHours{enabled,start,end}, prayerWindows{enabled,method,bufferMinutes,fridayBlock{start,end},latitude?,longitude?} |
| `scheduling.doctor_delay.announced.v1` | ScheduleService.announceDelay and changeDelay (ACC-024); subject = the doctor. A new announcement, or new minutes of the active one. Never the reason. Consumers: patient-edge fan-out (no Edge handler yet: the Core DelayBroadcastService sends today), core.visit ETA engine (EtaTrigger), SSE topic `doctor-status` | doctorId, clinicDate, delayId, minutes, expiresAt |
| `scheduling.doctor_delay.cleared.v1` | ScheduleService.clearDelay (ACC-024). A delay that lapses at session end is time-based and raises nothing. Consumers: core.visit ETA engine, SSE topic `doctor-status` | doctorId, delayId |
| `scheduling.queue.paused.v1` | DoctorSessionService.act on `pause` (ACC-024); subject = the doctor. The reason code stays in doctor_session_pauses. Resume is `scheduling.doctor_status.changed.v1` (in). Consumers: patient-edge, ETA engine, SSE topic `doctor-status` | doctorId, clinicDate, pauseId |
| `scheduling.doctor_delay.changed.v1` | ScheduleService.announceDelay / clearDelay | doctorId, delayId, delayMinutes, status |
| `scheduling.doctor_status.changed.v1` | DoctorSessionService start / pause / resume / end, implicit start at the first in_consult (ACC-015). Status in, paused, out. Replaces the story's `scheduling.doctor_session.changed.v1` | doctorId, status |
| `clinical.rx.signed.v1` | PrescriptionService.sign. Consumer: group `pharmacy-worklist` (PHL-012; the outbox dispatcher without Valkey) | prescriptionId, queueEntryId, signedBy, status |
| `clinical.rx_alert.decided.v1` | PrescriptionService (CLN-033): when a warning on a prescription line is closed: a recorded decision (overridden), the line changed or removed, or an advisory signed past. Consumers: core.reporting alert analytics (CLN-034): **need external action**, not built yet; log-only until then | ruleId, tier, decision, reasonCode? |
| `clinical.allergy.changed.v1` | AllergyService add / correct / deactivate / no-known-allergies (subject = patient) | patientId, allergyId?, change, status |
| `billing.invoice.paid.v1` | CheckoutService.recordPayment, when the invoice becomes paid | invoiceId, totalMinor, currency, status |
| `billing.invoice.settled.v1` | CheckoutService.checkout at the visit's terminal billing stop, in the same transaction as VisitCommands.completeVisit (PLT-035; subject = invoice). Any balance left is carried as dues. Consumer: queue.InvoiceSettledConsumer (group `visit-settlement`, DB ledger; the outbox dispatcher without Valkey) completes a visit still waiting at that stop, so its `visit.queue_entry.changed.v1` reaches the realtime board; normally checkout already completed it and the delivery is a no-op | invoiceId, visitId, settledAt, settledBy |
| `billing.payment.recorded.v1` | CheckoutService.recordPayment (converted from the FIN-001 event; same keys) | invoiceId, paymentId, method, amountMinor, currency, balanceMinor, status |
| `billing.refund.approved.v1` | RefundService.approve (FIN-013; subject = refund request). The credit note itself travels as `billing.credit_note.issued.v1` | refundRequestId, invoiceId, amountMinor, methods |
| `billing.invoice.issued.v1` | CheckoutService.checkout, when the visit's invoice is created (first checkpoint only; subject = invoice; FIN-003). Log-only handler until core.reporting / core.realtime consume it | invoiceId, visitId, totalMinor, discountMinor, currency, hasOverrides |
| `billing.credit_note.issued.v1` | RefundService.approve (FIN-013) and PackageInvoicingService (package refund); subject = credit note. Log-only handler until reporting / comms-gateway consume it | invoiceId, creditId, totalMinor, currency |
| `billing.gateway_refund.processed.v1` | GatewayRefundService.onRefundEvent (FIN-021; subject = gateway refund): the signed refund.processed webhook landed; for a payment the negative payment is written in the same transaction, for a deposit the advance is marked refunded | gatewayRefundId, amountMinor, source (payment/deposit), refundRequestId? |
| `billing.gateway.connected.v1` | GatewayAccountService.connect (FIN-019; subject = gateway account): keys verified, secret stored, account row saved. Consumer: control-plane activation funnel, **needs external action** (none yet; log-only handler) | provider |
| `billing.payment_intent.paid.v1` | PaymentIntentService.applyPaid (FIN-020; subject = payment intent): the payment was recorded on the invoice through the FIN-001 path, once per intent (webhook or poller). Log-only handler until core.realtime, comms-gateway and core.reporting consume it | intentId, invoiceId, amountMinor, currency, payerKind |
| `consent.changed.v1` | PatientService.withdrawConsent, guardian consent grant / withdraw, ConsentCaptureService (IDC-004 desk and assisted capture) | patientId, consentType, status, noticeVersion?, guardianRef? |
| `organization.config.changed.v1` | SetupService.updatePolicy, updateProfile (key only, never the value) | configKey, status |
| `organization.tenant.region_pinned.v1` | ProvisioningStepRunner.goLive (OPS-061; the region is immutable from here). Consumer: the Control Plane cell-routing record, **needs external action** (the control-plane service is not in this repo) | regionCode, cell |
| `provisioning.job.completed.v1` | ProvisioningStepRunner.goLive of a self-serve trial job (ADM-003). No consumer yet (control-plane/provisioning read model) | tenantId, jobId, region, origin |
| `provisioning.trial.started.v1` | ProvisioningStepRunner.goLive of a self-serve trial job (ADM-003). No consumer yet (sales funnel, comms-gateway welcome) | signupId, jobId, market, specialty |
| `organization.tenant.provisioned.v1` | CellProvisioningCommands go_live command (PLT-062; the cell finished a Control Plane provisioning saga for the clinic). Consumer: control-plane/provisioning (`TenantFeed` marks the job cell-confirmed) | cell, steps |
| `organization.tenant.status_changed.v1` | TenantLifecycleService.move (ADM-020): every lifecycle move, whether an operator (console, billing dunning), the owner (go live) or the trial clock caused it; subject = the tenant. reason is the operator's reason about the clinic (cut to 500 characters in the event), never patient data. Consumers comms-gateway and control-plane/subscriptions: **needs external action** (neither consumes it in this tree yet; log-only handler here) | from, to, reason |
| `organization.branch.created.v1` | ProvisioningStepRunner.goLive of an owner-started add-branch job (PLT-022): the new clinic went live under the same owner, brand and region. Ids only. Consumers control-plane/subscriptions (billing of the extra branch) and comms-gateway/templates: **need external action** (no handler in this repo yet) | ownerId, brandId, sourceTenantId |
| `organization.privacy_notice.published.v1` | NoticeService.publish and the first seed when the clinic saves its consent contact (IDC-003). Re-acknowledgement is derived at read time from the patient's latest consent, so core needs no projection. Consumer patient-edge: **needs external action** (service not in this tree) | noticeVersion, languages |
| `shared.audit_chain.verify_failed.v1` | AuditChainSealer.verifyAll (PLT-038) when a tenant's nightly verify finds a broken chain or a checkpoint whose signature does not match. Consumer: log-only; the page is `NabdAuditChainBroken` | firstBadId, incremental |
| `clinical.referral.created.v1` | ReferralService.create (CLN-013), same transaction as the letter and the linked queue entry. Consumers: core.visit (ETA recompute via the queue entry's own created event), core.realtime | referralId, toDepartmentId, toDoctorId?, newQueueEntryId? |
| `shared.attachment.scanned.v1` | FileService.scan (PLT-029) when an upload becomes available, infected or rejected_type. Covers the story's `file_object.available` / `blocked` pair in one type. Consumer: log-only until the realtime push exists | fileId, purpose, status |
| `iam.role.changed.v1` | RoleService.create / update / resetToPreset | roleId, status |
| `iam.staff.changed.v1` | StaffService.patch / suspend | staffId, status |
| `iam.session.revoked.v1` | StaffService: role change, suspend, MFA reset (all sessions of the staff member) | staffId, scope, reasonCode, status |
| `iam.branch.switched.v1` | BranchService.select (PLT-023): a person entered another branch of their brand with the same login; published in the branch entered, where the new single-branch session lives. Ids only; brandLoginId is absent for the owner account. Consumer core.audit: both branches get their audit row in the same request (auth.branch_selected, auth.branch_left), so no handler acts on the event yet | brandLoginId, fromTenantId, toTenantId, status |
| `iam.break_glass.reviewed.v1` | BreakGlassReviewService.review (PLT-013): the owner marked an ended emergency-access grant justified or not justified; subject = the grant. Consumer core.audit (log-only handler; the audit row is written in the same transaction) | grantId, outcome |
| `billing.package.sold.v1` | PackageInstanceService.sell (COM-044): a package sold and paid at the desk; subject = the package instance. Consumer core.billing (packages.PackageSoldConsumer: the package card message with an IDC-015 secure link) | packageInstanceId, patientId |
| `billing.estimate.approved.v1` | EstimateService.approve (FIN-030): the patient approved some or all items of a treatment estimate; subject = the estimate. Consumer core.billing (log only; the treatment requests are written in the same transaction) | estimateId, patientId, approvedItemCount |
| `billing.catalogue.changed.v1` | SetupService.addCharge / updateCharge | chargeHeadId, status |
| `comms.notification.requested.v1` | NotificationService.request (COM-004), not when the patient has no consent | requestId, purpose, priority, channelPolicy, notBefore?, notAfter? |
| `comms.notification.cancelled.v1` | NotificationService.cancelBySubject (appointment cancelled / rescheduled), consent withdrawn before the send | requestId, reason |
| `comms.inbound.received.v1` | WhatsAppInboundProcessor, an inbound patient message routed to a clinic by its reply context (COM-001); never the text | inboundId, senderNumberId?, kind, buttonPayload?, replyToWamid?, receivedAt |
| `comms.thread.mode_changed.v1` | ReplyService.setMode (services/comms-gateway), staff took the thread from the bot or handed it back (COM-032); never text | threadId, mode (bot or human), changedAt, channel, contactHash (hex of the phone hash = the Edge conversation key; Edge sets HANDOFF on human, hands back on bot) |
| `comms.thread.mode_changed.v1` | ReplyService.setMode (services/comms-gateway), staff took the thread from the bot or handed it back (COM-032); never text | threadId, mode (bot or human), changedAt; patient-edge keeps `edge:paused:<tenant>:<thread>` while human and skips that thread's inbound events |
| `comms.thread.tagged_clinical.v1` | ReplyService.tagClinical (services/comms-gateway), staff tagged or cleared the clinical tag (COM-032); the nurse inbox lists tagged threads; never text | threadId, clinical, changedAt |
| `organization.import.completed.v1` | ImportWorker, when a staged import job (ADM-012 patients; ADM-013 visit_history, drugs, stock) finishes its last chunk. Consumers (control-plane provisioning, core reporting): **needs external action** / not built yet | jobId, importType, created, merged, skipped, errors |
| `comms.message.status_changed.v1` | WhatsAppInboundProcessor, a delivery callback that moved a message forward (COM-001; subject = message), or WhatsAppMessageService.cancel / expire (COM-003: status cancelled or expired), or the Comms Gateway SmsService applying an SMS delivery report (COM-026: channel sms, delivered / failed) | messageId, channel, status, errorCode?, at |
| `clinical.drug_master.version_activated.v1` | DrugMasterImportService.activate (CLN-019): one event per tenant of the region after the drug master version switch. Consumers: core cache refresh (log-only handler, nothing cached yet), clinical-intelligence KB copy refresh and staff-web index refresh (**need external action**, those consumers are not in this repo) | region, drugMasterVersion, added, changed, retired |
| `comms.sender.throttled.v1` | services/comms-gateway SenderQualityService (COM-021), after commit on every sender rating, tier, block-rate or override change; the id is the sender_quality_events row id; tenantId is the nil UUID for the shared Nabd sender. Consumers core.platform (ops alert) and the owner in-app/WhatsApp notice: **need external action** (OPS-026/027/028 and the owner utility template are not in this tree); log-only handler until then | senderAccountId, kind, from, to, throttleMode |
| `comms.sender.activated.v1` | services/comms-gateway SenderOnboardingService (COM-017), once per clinic sender when Meta approves its display name and the number is connected (the id is `sender-activated:<senderAccountId>`, so a replay is a no-op). Consumers core.organization (mark the clinic's number live) and the control-plane tenant record: **need external action** (not built in this tree); the Comms Gateway already sends on the clinic's own sender from this point | senderAccountId, at, version |
| `comms.usage.reported.v1` | services/comms-gateway UsageService.rollup (COM-015), once per clinic and closed clinic-local day, inside the transaction that marks the day reported; the id is `usage:<tenantId>:<day>` and version the day's epoch day. Counts and provider cost only. Consumers: core.messaging `MessageUsageAlertConsumer` (the owner's 80% / 100% allowance alert) and the control plane's usage billing: **needs external action** (no subscription billing consumer in this tree) | day, items[channel, category, count, costMinor, currency], whatsappMonthCount? |
| `platform.entitlements.changed.v1` | FeatureSwitchController.set (per-clinic override / kill), BillingService.upsert (plan or plan-version move). Not sent for a global kill switch or a plan publish: those change no clinic's pinned plan, replicas converge on the 60 s snapshot TTL (PLT-059) | changedCodes[] |
| `platform.incident.opened.v1` | IncidentService.open / openFromAlert (PLT-051), after the case row commits, under the first affected clinic (the outbox is per clinic; no event when the case names no clinic: the DPO is paged directly). Consumer: core `DpoPager` (emails every active compliance_dpo operator once per case; a drill is marked DRILL). Case data holds ids, codes and counts only, never PHI | caseId, severity, affectedTenantIds[] |
| `platform.maintenance.scheduled.v1` | MaintenanceService.schedule (PLT-060), after the window row commits: one event per affected clinic (the outbox is per clinic), in its own transaction. tenantIds holds that clinic only. Consumer: core `MaintenanceScheduledNotifier` (WhatsApp utility message `maintenance_notice` to each active owner; skipped quietly when the clinic has no approved template; the in-app notice reads GET /v1/maintenance-notices) | windowId, tenantIds[], startsAt, endsAt |
| `plans.plan.published.v1` | PlanService.update, after commit, when a plan edit publishes a new version: one event per clinic subscribed to the plan (ADM-034) | planId, planVersion, modules[], limits |
| `patient.link.opened.v1` | LinkOpenRecorder (PLT-041), once per open attempt of a patient's secure link, any outcome (subject = the link). Never the address, document, OTP or User-Agent string. Consumers: log-only handler until the owner audit screen (PLT-040) and the patient access history read it | linkId, patientId, resourceType, outcome (otp_ok, otp_failed, expired, revoked), deviceFamily |
| `patient.secure_link.issued.v1` | SecureLinkService (IDC-015), once per minted link (subject = the link). Never the token, document or number. Consumers: none yet (comms-gateway reads it when it tracks delivery) | linkId, recipientRef, documentType |
| `patient.secure_link.opened.v1` | SecureLinkService (IDC-015), once per open after a correct OTP (subject = the link). Consumers: none yet (core.reporting) | linkId, at |
| `pharmacy.stock.batch_changed.v1` | StockCommandsImpl (PHL-005/006): one event per batch movement (receipt, dispense, restock, adjustment, opening); subject = item. Never a name or price. Consumer: group `pharmacy-daily-sales` (PHL-025, DailySalesProjector: recomputes the item's daily sales rollup for the reorder suggestions); the realtime projection of the stock screen does not exist yet (the story's `pharmacy.stock.changed.v1` is this type) | itemId, batchId, delta, kind, onHand |
| `billing.discount.approval_requested.v1` | DiscountApprovalService.create (FIN-018; subject = approval): a bill's discounts and below-list overrides are above the owner's threshold. Consumers: `sse-fanout` (topic `billing`) and the comms-gateway owner notification (separate story; log-only until then) | approvalId, amountMinor, percent |
| `billing.discount.approval_decided.v1` | DiscountApprovalService.decide (FIN-018; subject = approval), in app or by owner PIN at the desk. Consumer: `sse-fanout` (topic `billing`), so the desk banner updates | approvalId, decision (approved, rejected) |
| `billing.payout_statement.approved.v1` | PayoutService.approve (FIN-033; subject = statement): the owner approved a doctor's monthly revenue-share statement, which is now immutable. Consumer: core.reporting (log-only until it reads statements) | statementId, doctorRef, period |
| `pharmacy.grn.posted.v1` | PoReceiptService.post (PHL-027; subject = the receipt): once when a delivery is received against a purchase order. Consumers core.reporting (log-only until the projection exists) and core.pharmacy (open balances, read at post time) | receiptId, poId, itemIds |
| `nursing.inbox_item.created.v1` | ClinicalInboxService.route (CLN-016; subject = the item): once per new open clinical inbox item (the comms.inbound.received.v1 consumer `clinical-inbox`, or a clinical tag). Consumer: `sse-fanout` (topic `nursing`). Never the message text | itemId, priority, slaDueAt |
| `nursing.inbox_item.sla_breached.v1` | ClinicalInboxSlaJob (CLN-016; subject = the item): once per item that passed its SLA unanswered. Consumer: `sse-fanout` (topic `nursing`, the charge nurse sees it red) | itemId |
| `pharmacy.stock_take.posted.v1` | StockTakeService.post (PHL-010): once when a stock-take session is posted (subject = the session); the per-batch adjustments also publish `pharmacy.stock.batch_changed.v1`. Ids and counts only. Consumer core.reporting: log-only handler until the reporting projection exists | stockTakeId, variances, value |
| `pharmacy.worklist.entry_created.v1` | PharmacyWorklistService.onRxSigned (PHL-012), the `pharmacy-worklist` consumer of `clinical.rx.signed.v1`: once per signed prescription with in-house lines in an In-house clinic (subject = the entry). Consumers: `sse-fanout` (topic `pharmacy.worklist`); comms-gateway (separate story, log-only until then) | entryId, prescriptionId |
| `pharmacy.worklist.status_changed.v1` | PharmacyWorklistService (PHL-012): claim (in_progress), checkout billing the lines (partially_dispensed, dispensed), PharmacyWorklistExpiryJob (expired). Consumers: `sse-fanout` (topic `pharmacy.worklist`); core.visit (separate story) | entryId, status |
| `pharmacy.dispensed.v1` | PharmacyDispenseService (PHL-014): one dispense of an e-Rx committed with its invoice, batches and stock movements. Consumers: none yet (reports, patient history) | dispenseId, prescriptionId, lines (itemId, qty, scheduleClass), partial |
| `pharmacy.refill.due.v1` | RefillService.remind (PHL-031; subject = the refill schedule): once per schedule when the reminder is asked of the notification port (opt-out honoured; a skipped reminder publishes nothing). The message goes through the COM-004 port, purpose refill_reminder or refill_visit_reminder (no drug name). Ids only. Consumers: comms-gateway (log-only: delivery is already done through `comms.notification.requested.v1`) | tenantId, patientRef, scheduleId, selfServe |
| `engagement.checkin.not_well.v1` | CheckinService.onButton (COM-046): the patient pressed Not well on the day-after check-in (once per check-in; subject = the check-in). The nurse-inbox item (`nursing.inbox_item.created.v1`) is opened in the same transaction. Consumers: core.nursing and core.realtime read the inbox event; log-only handler for this one until a push exists | encounterId, patientId |
| `engagement.complaint.opened.v1` | ComplaintService.open (COM-058): a complaint was opened at the desk or in WhatsApp (once per complaint; subject = the complaint). Level 1, or 3 for a privacy complaint. Consumers: core.realtime and core.consent (privacy complaints are linked to the privacy queue by the flag): log-only handler until a push exists. Ids, level and the privacy flag only; never the text, the category or the patient | tenantId, caseId (the complaint; the PHI denylist bars "complaint" in field names), level, privacy |
| `engagement.intake.submitted.v1` | IntakeService.submit (COM-047): a patient submitted the optional pre-visit WhatsApp form (once per appointment; subject = the submission). The answers are patient-reported and stay sealed in Core. Consumers: core.clinical (the consult reads them through the API) and core.realtime; log-only handler until a push exists | appointmentId, submissionId |
| `pharmacy.rx.ready_for_pickup.v1` | OpenBalanceService.notify (PHL-015): the pharmacist told a patient the rest of a part-filled prescription is ready (once per entry per day, opt-out honoured; subject = the worklist entry). The message itself goes through the COM-004 notification port, purpose rx_balance_ready (no drug name). Ids only. Consumers: comms-gateway (separate story: delivery is already done through `comms.notification.requested.v1`, so this one is log-only there until a patient-app push exists) | tenantId, worklistEntryId, patientRef |
| `pharmacy.register.entry_recorded.v1` | ControlledRegisterService (PHL-022): one event per row appended to a controlled-drug register (a Schedule H1 issue written with the dispense, or a correction); subject = the entry. Consumer: core.reporting (register volume and inspection readiness): **not built yet**, log-only until then. Ids and register type only, never patient or prescriber data | tenantId, registerType, entryId |
| `clinical.teleconsult.ended.v1` | TeleService.end (CLN-059): once per teleconsult, when the doctor ends the call (a second end changes nothing); subject = the teleconsult session. Consumers: core.visit (the visit record reads the session through the API) and core.reporting: **not built yet**, log-only until then. Ids, duration and modality only | tenantId, queueEntryId, durationSeconds, modality |
| `insurance.claim.submitted.v1` | ClaimService.submit (FIN-038): once per claim, when the claims partner accepts it; subject = the claim. Consumer: core.reporting: **not built yet**, log-only until then. Ids only | tenantId, claimId, payerId |
| `insurance.claim.settled.v1` | ClaimService.settle (FIN-038): once per claim, when paid + deducted reach the claimed amount (a replayed remittance emits nothing); subject = the claim. Consumers: core.billing (the payment is already posted through the payer ledger) and core.reporting: **not built yet**, log-only until then. Minor units | tenantId, claimId, paidMinor, deductionMinor |
| `pharmacy.register.balance_mismatch.v1` | ControlledRegisterService.reconcile (PHL-024; subject = the mismatch flag): nightly, once per batch whose NDPS/SFDA/MOHAP/MOPH register balance differs from its on-hand (not again while the flag is open). Nothing is adjusted; the flag stays open until a person resolves it. Consumers: core.realtime (alert to the pharmacist in charge): **not built yet**, log-only until then. Ids and register type only | tenantId, registerType, itemId |
| `pharmacy.return.accepted.v1` | RefundService.approve (PHL-011): once per approved credit note that put a customer's units back into stock (a pharmacy return from POST /v1/pharmacy/returns, or a resaleable FIN-013 refund line); subject = the credit note. One line per batch entered; the batch moves also publish `pharmacy.stock.batch_changed.v1` (kind return_in). Ids and quantities only. Consumers core.billing, core.reporting: log-only handler until they exist | invoiceId, creditId (the credit note; the PHI denylist bars "note" in field names), refundRequestId, lines[] (invoiceLineId, batchId, qty, quarantined) |
| `pharmacy.stock.alerts_digest_ready.v1` | StockAlertService.digestIfDue (PHL-008): once per clinic day when the digest time (default 07:00 clinic time) has passed, a recipient is named and an alert is open; subject = the recipient. Counts only. Consumers comms-gateway (the WhatsApp copy goes through the COM-004 notification port, purpose stock_alerts_digest) and core.realtime: log-only handler until a realtime push exists | recipientStaffId, day, counts (expiry90, expiry60, expiry30, expired, low, dead) |
| `pharmacy.purchase_order.sent.v1` | PurchaseService.send (PHL-026): a purchase order went to its supplier as a document link (WhatsApp, or email when the supplier has no phone); subject = the purchase order; once per PO. No consumer yet. Ids, channel and line count only, never contact details or prices | purchaseOrderId, supplierId, channel, lineCount |
| `pharmacy.otc_sale.completed.v1` | CheckoutService.otcCheckout (PHL-019): once per counter sale, after the invoice is written, its stock issued and any payments sent with the sale recorded; subject = the invoice. Ids, a count and the total only. Consumer core.reporting: log-only handler until the reporting projection exists | invoiceId, lineCount, totalMinor, currency |
| `pharmacy.batch.quarantined.v1` | StockCommandsImpl (PHL-009): once per batch taken off sale: POST /v1/pharmacy/batches/{id}/quarantine, the hourly QuarantineJob pass once the clinic's date is past the batch's expiry date, or a customer return into an expired batch (PHL-011); subject = the batch. A reason code only (the free-text note stays in the audit log). Consumer core.reporting: log-only handler until the reporting projection exists | batchId, reason (expired, damaged, other) |
| `patient.proxy.changed.v1` | ProxyService.change / clinicRevoke (IDC-013): the patient downgraded or removed a caregiver (Edge on the verified phone, PATCH /internal/.../family/proxies/{id}) or the clinic revoked on a verified request (POST /v1/patients/{id}/proxies/{proxyId}/revoke, step-up, reason audited); subject = the patient_proxies row. Opaque refs only. Consumers comms-gateway (dual-delivery lists: none exist yet), patient-edge (picker: reads Core live, nothing cached), core.realtime: log-only handler until they exist | proxyRef, subjectRef, scope, status |
| `patient.consent.captured.v1` | ChatConsentService.attach (IDC-005): the chat's stored consent decision is attached to the patient created from that phone (the decision exists before any patient, so the event is published at attach, once per attach of waiting rows); subject = the patient. Opaque ref and purpose names only, no number, name or wamid. Consumers: none yet (audit/analytics), log-only handler until one exists | patientRef, purposes (granted only), noticeVersion, channel |
| `patient.member.added.v1` | ChatMemberService.add (IDC-010): the Edge added a family member for a caregiver (minor with guardian consent, adult with a phone: consent link sent, adult without a phone: desk task); published once on creation, not on a replay; subject = the member. Opaque refs only. Consumers: none yet, log-only handler until one exists | caregiverRef, memberRef, minor |
| `patient.guardian.handover_due.v1` | ProfileClaimService.runDaily (IDC-012), from ProfileClaimJob: once per patient and 18th birthday, when a minor with a guardian on file turns 18 within 14 days (clinic date) and the claim invitation was requested to the guardian and, if known, the patient's own number; subject = the patient. Consumers comms-gateway (the invitation itself is comms.notification.requested.v1): log-only handler until it exists | patientRef, guardianRef, handoverDate |
| `patient.guardian.handover_completed.v1` | ProfileClaimService (IDC-012): the young adult claimed with an OTP (POST /v1/me/profile-claims/{token}, or at the desk POST /v1/patients/{id}/profile-claim), or the daily job ended guardian access 30 days after the birthday with no claim; subject = the patient. Consumers core.identity: log-only handler until it exists | patientRef, outcome, keptScope |
| `identity.person.linked.v1` | PersonLinkService (IDC-033): a clinic patient was linked to a Nabd Person by WhatsApp OTP (L1) or her verified ABHA (L2), POST /v1/identity/persons/link; published again when a linked Person is raised to L2 (POST /v1/identity/persons/{ref}/verify); subject = the patient. Consumers core.patient, core.consent: log-only handlers until they exist | region, personId, patientId, assurance |
| `consent.artefact.requested.v1` | ConsentService.request (IDC-040): a facility requested a patient's consent artefact; subject = the artefact. Consumers comms-gateway, core.realtime: log-only handlers until they exist | region, artefactId, publicRef, personId, requestingTenantId, providingTenantId |
| `consent.artefact.activated.v1` | ConsentService.activate (IDC-040): both approvals are in (or break-the-glass) and the body was signed (JCS, ES256 detached JWS); subject = the artefact. Consumers comms-gateway, core.realtime: log-only handlers until they exist | region, artefactId, validUntil |
| `consent.artefact.narrowed.v1` | ConsentService.narrow (IDC-040): the providing facility narrowed the categories (widening is 422 widening-forbidden); the patient is told; subject = the artefact. Consumer comms-gateway: log-only handler until it exists | region, artefactId, categories |
| `consent.artefact.mirrored.v1` | ConsentArtefactService.mirrorExternal (IDC-058): an ABDM consent notified by the HIE-CM (POST /abdm/v3/hip/consent/notify, GRANTED) was mirrored into the consent plane as a PATIENT_APPROVED artefact; published once per ABDM consent id, not on a repeated notification; subject = the artefact. Consumer core.exchange: log-only handler until it exists | region, artefactId, externalRef, source |
| `identity.registration.verified.v1` | PractitionerRegistrationService (IDC-037): a doctor's council registration became verified, by the registry API through a clinic user (POST /v1/identity/registrations/{id}/verify, HPR) or by an operator's review of the uploaded document (POST /v1/platform/identity/registrations/{id}/verify); published once per registration into the facility that added it; subject = the registration. Consumers core.organization, patient-edge: log-only handlers until they exist | region, practitionerId, registry, validUntil |
| `identity.abdm.care_context_linked.v1` | CareContextService (IDC-057): a closed visit's ABDM care context was linked, by the worker (HIP-initiated, within minutes of visit.completed.v1) or by the patient from her ABHA app (link/confirm callback); subject = the care context. Never published when ABDM is off, the patient has no ABHA or opted out. Consumer core.reporting: log-only handler until it exists | encounterId |
| `exchange.care_context.bundle_ready.v1` | RxExchangeService (CLN-028), when the worker built the ABDM PrescriptionRecord bundle of a signed prescription (ABHA-linked patient, ABDM on, no HIE opt-out, data-processing consent granted, prescription signed and not revoked) and it passed the structural check; the care-context link to the ABHA locker is queued in `rx_exchange_submissions`; once per prescription; subject = the prescription. Care context (the visit's encounter) and bundle type only, never a medicine, name or ABHA number. Consumer: none through the stream; the same worker sends the link (`RxExchangeJob`), log-only handler | careRef, bundleType |
| `exchange.chain_directory.looked_up.v1` | ChainDirectoryService (IDC-054): a receptionist's chain-directory lookup (GET /v1/exchange/chain-directory/persons) returned a sibling clinic's record of a Person; one event per Person; subject = the Person. Consumer core.consent: log-only handler until it exists | region, personId |
| `organization.export.ready.v1` | DataExportService.finish (ADM-015), from DataExportJob: the owner's full export is stored (encrypted with the tenant key) and its OTP download link opened; subject = the export job. The token is never in the event. Consumers comms-gateway (the WhatsApp is comms.notification.requested.v1 purpose export_ready), core/consent (compliance view): log-only handler until they exist | exportId, linkId, bytes |
| `organization.offboarding.erased.v1` | OffboardingService.certify (ADM-016), from OffboardingJob: 7 days after the owner's deletion request the clinic's rows were erased (erase_offboarded_tenant, V3420), its data key destroyed and the signed certificate stored; subject = the offboarding request. It is the one row the clinic's outbox holds after the erasure. Consumers comms-gateway (erase its own rows of the clinic: **not built**) and control-plane/tenants: log-only handler until they exist | requestId, certificateId, erasedAt, rowCounts (tables, rows) |
| `comms.template.status_changed.v1` | TemplateLifecycle (COM-013), from WhatsAppInboundService on Meta's message_template_status_update and template_category_update webhooks: a template version was approved, rejected (reason = Meta's code), paused (sends held up to their window end), disabled or reinstated, or re-categorised (from = to, category = Meta's new one; MARKETING then needs marketing consent); subject = the version row. Consumers core.platform (owner banner on Setup > WhatsApp reads the template list) and control-plane ops alert: **need external action** (no control-plane consumer in this tree); log-only handler until then | templateId, key, language, templateVersion, from, to, reason?, category? |
| `specialty.profile.assigned.v1` | SpecialtyService.assign (CLN-042): PUT /v1/staff/{staffId}/specialty-profiles changed a staff member's primary/secondary specialty profile (not sent for a repeat of the same assignment); subject = the staff member. Consumers iam (the permission set follows at the next sign-in or token refresh: claims are minted from the table, no cache to drop) and staff-web: log-only handler until they exist | staffId, primary, secondary |
| `specialty.photo.added.v1` | DermPhotoService.addPhoto (CLN-047): POST /v1/specialty/derm/patients/{patientId}/photos registered a scanned, consented photo on the patient's timeline (not sent for an idempotent repeat); subject = the photo. Ids only: never the image, URL, site or note, and photos never go into WhatsApp bodies. Consumer engagement (photo follow-up reminders, CLN-049): log-only handler until it exists | photoId, patientRef |
| `specialty.dental_plan.stage_changed.v1` | DentalPlanService.updateStage (CLN-051): PATCH /v1/specialty/dental/plans/{planId}/stages/{stageId} changed a stage's status or lab fields; subject = the stage. Ids and the stage status only: never the stage name, teeth or lab partner. Consumers engagement (adjustment reminders) and billing: log-only handlers until they exist | planId, stageId, status, patientRef |
| `specialty.observation.recorded.v1` | SpecialtyFieldsService.saveObservation (CLN-044): PUT /v1/specialty/visits/{queueEntryId}/observations/{fieldSetId} stored changed structured values (not sent for an idempotent repeat); subject = the observation. Ids and codes only: never the values. Consumer: none yet (analytics, CLN-051 staged plans) | patientRef, profileCode, fieldSetId |
| `specialty.session.completed.v1` | ProcedureService.recordSession (CLN-048): POST /v1/specialty/sessions recorded a peel/laser session and completed its procedure order (not sent for an idempotent repeat); subject = the session. Ids and a flag only: never settings, grades or care text. Consumer: none yet. The patient's post-care WhatsApp notice with a secure link needs a consumer in comms and the secure-link service (IDC-015/PLT-041, wave 5): log-only until then | patientRef, procedureId, hasPostCare |
| `reporting.export.created.v1` | ReportLibraryService.export (ADM-047): POST /v1/reports/{reportId}/exports built an Excel, CSV or PDF of a report; subject = the export. Ids, the report key, the format and the row count only: filters live in the audit row. Consumer core audit: log-only handler until it exists | exportId, reportId, actor, format, rows |
| `reporting.report_delivery.requested.v1` | ReportScheduleService.runDue (ADM-051): a scheduled report run stored one recipient's encrypted file and opened its OTP link; subject = the delivery. Ids and the channel only: no report data, no address, no token. Consumers comms-gateway and core audit: log-only handlers until they exist | tenantId, scheduleId, linkId, channel |
| `patient.notification_preferences.changed.v1` | NotificationPreferencesService (COM-025): the desk saved a patient's preferences (PUT /v1/patients/{patientId}/notification-preferences) or the patient changed the language from the WhatsApp Settings menu (PATCH /internal/v1/tenants/{tid}/households/{phoneHash}/notification-preferences, one event per household member); subject = the patient. Ids and version only. Consumers comms-gateway and core.engagement: log-only handler until they exist (core's send path reads the preferences live at request and send time) | patientId |
| `patient.retention.run_completed.v1` | RetentionService.runFor (PLT-049), from RetentionJob: one nightly retention pass finished for a clinic (subject = the run). Counts (anonymised, skippedHold, errors, notices) and the time only: no patient data. Consumers: none yet. |
| `scheduling.appointment.confirmed.v1` | InternalSchedulingService.act confirm (COM-043, through ACC-041's Edge button flow): the patient confirmed from a reminder button; subject = the appointment. Consumer core.realtime (SseFanoutConsumer: requests topic, the desk calendar refetches) | appointmentId, source |
| `engagement.recall.created.v1` | RecallService.create (COM-052), from POST /v1/encounters/{encounterId}/recall-orders: the visit doctor set a recall at consult close (due = clinic visit date + intervalDays; 'booked' at once when a follow-up with that doctor is already booked); subject = the recall order. Consumer core.reporting: log-only handler until it exists | recallId, patientId, dueDate |
| `engagement.recall.due.v1` | RecallDueService (COM-054), from RecallDueJob: the first recall_due message of a recall order was requested (BULK lane); subject = the recall. Ids and the due date only: no name, no reason. Repeat reminders do not publish again. Consumer core.reporting: log-only handler until it is built. | recallId, patientId, dueDate |
| `clinical.prescription.revoked.v1` | RxDocumentService.revoke (CLN-023): the visit's doctor or a clinical:approve holder who is a licensed clinician revoked a signed prescription, once, with a reason (the reason stays in the audit row); subject = the prescription. The signed row is untouched (V51); the public verify link then answers revoked, the pharmacy scan answers invalid/revoked and RxGate refuses rx-revoked. Consumers core.pharmacy (worklist) and patient-web: log-only handler until they exist (both read the revocation live) | prescriptionId, queueEntryId, revokedBy, status |
| `clinical.prescription.routed.v1` | PrescriptionRoutingService (CLN-025): PUT /v1/clinical/prescriptions/{queueEntryId}/routing recorded a new choice (clinic_pharmacy or patient_choice); subject = the prescription. Consumers: none yet, log-only handler | tenantId, prescriptionId, choice, hereCount, outsideCount |
| `exchange.rx.dispense_claimed.v1` | `exchange_rx_claim` (PHL-034, SECURITY DEFINER function of V4940): a pharmacy of another clinic claimed lines of a network Rx; written into the ISSUER tenant's outbox (subject = the prescription). Consumer: group `rx-claim-audit` (`clinical.RxNetworkClaimConsumer`: the issuer-side audit row) | tenantId, issuerTenantId, rxId, claimantPharmacy |
| `lab.catalogue.changed.v1` | LabCatalogueService (PHL-041): a lab test was created (POST /v1/lab/tests), changed (PATCH /v1/lab/tests/{id}, including its price or active flag) or imported from a starter pack (POST /v1/lab/catalogue/imports, one event per test), or a panel was created (POST /v1/lab/panels); subject = the test or panel. Ids only. Consumer core.realtime: log-only handler until a realtime push exists | testId or panelId, status |
| `lab.order.placed.v1` | LabOrderService.place (PHL-043), from POST /v1/lab/orders: a doctor ordered tests or panels for a patient (in-house or for an outside lab); also LabWalkInService.register (PHL-057), from POST /v1/lab/walk-ins, with `source` walk_in (`source` is consult for a doctor's order; absent on events from before PHL-057); once per order; subject = the order. Ids, priority, source and the number of tests only, never a test name. Consumer core.realtime: the `sse-fanout` group pushes it on the `lab.worklist` topic (lab:view), so an open lab worklist refetches. comms-gateway, core.billing and core.visit do not consume it: the fasting notice goes through the notification contract and the charges through billing.api.VisitCharges in the order's own transaction | orderId, patientRef, priority, testCount, source |
| `lab.result.validated.v1` | LabValidationService.validate (PHL-048), from POST /v1/lab/samples/{id}/validation: a lab:validate holder validated entered results of a sample after the PIN step-up (refused for the person who entered a result unless the lab runs single-person mode, and for an analyte whose QC run failed); the results are released to the ordering doctor in the same transaction; subject = the sample. Ids and the critical flag only, never a value. No consumer yet: the critical-value call-back (PHL-049) and the doctor's inbox subscribe when they land | orderId, sampleId, resultIds, critical |
| `lab.result.amended.v1` | LabValidationService.amend (PHL-048), from POST /v1/lab/results/{id}/amendments: a released result was amended with a reason after the PIN step-up; the new version is current and every earlier one stays in lab_result_versions; subject = the result. This event is the ordering doctor's notification. `resultVersion` carries the result's version because the outbox owns `version`. Ids only, never the value or the reason. No consumer yet: the doctor's inbox subscribes when it lands | orderId, resultId, resultVersion |
| `lab.report.released.v1` | LabReportService (PHL-049), when a report becomes available to the patient: auto-release (every test opted in, none sensitive), the doctor's or the lab's release, the tenant's N-hour timer, or an amended version of a report the patient already had; subject = the report. The secure-link message is requested in the same transaction (`notice` sent) or kept blocked without messaging consent (`blocked`). A sensitive test (HIV and any test flagged sensitive) is never released by auto-release or the timer. Ids and the outcome only, never values or names. No consumer yet (the Comms Gateway already carries the message): PHL-050 builds on the report row and this event | orderId, reportId, reportVersion, mode, notice |
| `lab.critical_value.raised.v1` | LabCriticalService (PHL-050), when a validated or amended result is flagged C/HH/LL and an alert is opened; the 15-minute acknowledgement clock starts; subject = the alert. doctorRef is the ordering doctor, or `owners` when the order has none. Ids only, never the value. Consumer: the staff SSE topic `lab.critical` (the doctor's banner) | alertId, orderId, doctorRef |
| `lab.critical_value.escalated.v1` | LabCriticalEscalationJob (PHL-050), each time an escalation step runs (2 message to the doctor, 3 duty doctor, 4 lab manager must phone); subject = the alert. Consumer: SSE topic `lab.critical` | alertId, step |
| `lab.critical_value.acknowledged.v1` | LabCriticalService (PHL-050), when a doctor acknowledges with an action note; escalation stops; subject = the alert. Consumer: SSE topic `lab.critical` | alertId, minutesToAck |
| `clinical.result.acknowledged.v1` | ResultsInboxService.acknowledge (CLN-015), from POST /v1/clinical/results-inbox/{id}/acknowledge: a licensed doctor reviewed a result, or acknowledged a critical value with a read-back (which closes the PHL-050 alert through lab.api.LabReleasedResults); subject = the review. Consumer: SSE topic `results` | reviewId, sourceId, outcome |
| `lab.qc.run_rejected.v1` | LabQcService (PHL-054), when a QC run (POST /v1/lab/qc/runs) breaks a Westgard reject rule (1-3s, 2-2s, R-4s, 4-1s, 10x); subject = the run. Validation of those analytes is blocked until a corrective action and a passing run. Ids and rule names only. Consumer: SSE topic `lab.worklist` | runId, analyserId (absent for a hand entry), testIds, rule |
| `clinical.record.sensitivity_changed.v1` | SensitivityLabeler (IDC-028): a clinical row's sensitivity labels changed, on write (department specialty, ICD-10 codes in the diagnosis or condition text), by the author's mark (POST /v1/clinical/{resourceType}/{id}/sensitivity) or by SensitivityBackfillJob; subject = the row. `categories` is the full new label set. Ids and category codes only. Consumer: core.exchange (meta.security on FHIR export) | resourceType, resourceId, categories |
| `clinical.settings.changed.v1` | ClinicalSettingsService.change (CLN-011), from PATCH /v1/clinical/settings/clinic (setup:edit) or PATCH /v1/clinical/settings/me (clinical:edit): clinic clinical defaults or one doctor's overrides changed; only when a value actually changed; subject = the clinical_settings row. `fields` names the settings that changed, never their values or any clinical content. Consumer: staff-web cache invalidation (refetch GET /v1/clinical/settings) | level, doctorId, fields |
| `organization.access_policy.changed.v1` | AccessPolicyService (IDC-029), from PUT /v1/settings/privacy/access-policy, /department-visibility and /sensitive-categories (setup:edit, owner step-up): the facility's visibility mode, department cells or sensitive-category rules changed; subject = the tenant's policy row. Ids and the new version only. Consumer core.reporting: log-only handler until the reporting projection exists | policyVersion, changedBy |
| `organization.listing.changed.v1` | AggregatorListingService (ACC-051), from PUT /v1/aggregator/listing (setup:edit, owner only): the clinic switched its aggregator listing on or off; subject = the tenant. Consumer: patient-access Edge (aggregator index; delisting immediate, public search cached at most 60 s) | listed |
| `insurance.preauth.decided.v1` | PreauthService (FIN-037): the insurer approved, partly approved or rejected a cashless pre-authorisation or enhancement (partner webhook or poll); subject = the pre-auth. Consumers: core.realtime, core.billing, comms-gateway | status, approvedMinor |

The following producers belong to other stories and should publish against this catalogue when they land:

- iam.session.revoked from logout, refresh-reuse and operator logout (PLT-007).

Deprecated, still published until their consumers move over (expand and contract):

- `visit.queue_entry.status_changed.v1` (ACC-002), superseded by `visit.queue_entry.changed.v1`.
- `clinical.prescription.signed.v1`, superseded by `clinical.rx.signed.v1`.

Their handlers stay registered so that rows already in flight drain.

## 6. CI

- Stage 1 runs `python3 scripts/ci/events.py check`. It checks that the catalogue and the schemas match one to one, that
  each schema is valid draft 2020-12 with `additionalProperties: false`, that no field is on the PHI denylist, that no
  string is unbounded, and that each example's envelope validates and is under 2 KB. The same stage runs
  `scripts/ci/test_events.py`, which feeds the gate good and bad samples.
- Stage 3 runs `DomainEventContractApiTest`, which drives every producer over HTTP and checks every envelope it
  published. The test writes those envelopes to `backend/target/event-samples/`, and
  `events.py check --samples backend/target/event-samples` then validates them with full jsonschema.

## 7. Consumers (OPS-017)

Framework: `com.nabd.hms.shared.events.consumer` (`ConsumerGroups`, `EventConsumer`). A consumer is a bean implementing
`EventConsumer`: a group name, the CloudEvents types it handles, an idempotency strategy and (optionally) the version gate.
The app refuses to boot a consumer with no idempotency strategy, a duplicate group, or a version gate without the DB ledger.

### 7.1 Stream entries

- The consumer reads streams `ev:<region>:<domain>` for every region in `app.events.consumer.regions` (default `in,ae,sa,qa`)
  and every domain of its types. Entries of other types are acknowledged without calling the handler.
- **Contract with OPS-016:** each stream entry has one field, `ce`, holding the structured envelope of section 2 as JSON.
  An entry without a valid envelope (specversion 1.0, id, type, tenantid, integral `data.version`) is dead-lettered at
  once with reason `malformed_envelope`.

### 7.2 Delivery

- Each group is created from `0` with `MKSTREAM`. Every replica is one consumer (name = `app.events.consumer.name`,
  default the host name) of every group. The polls therefore carry **no `@SchedulerLock`**: Valkey splits new entries
  across replicas, and a lock would serialise them onto one pod. Nothing in the framework must run only once.
- Each poll (`poll-interval-ms`, 200): `XREADGROUP >` for new entries, then the replica's own pending entries whose backoff
  has passed (`XCLAIM` to itself), then `XAUTOCLAIM` of entries idle for `claim-idle-ms` (60 s) on any consumer. That is
  how a crash mid-batch is recovered: the restarted replica (same name) retries its own pending entries at once, and a
  peer takes the entries of a replica that never comes back after 60 s.
- Idempotency: `DB_LEDGER` inserts a `projector_applied_events` row (V1690) in the same `TenantScope.run` transaction as
  the handler, so a redelivery is a no-op and a failed handler leaves no row. `VALKEY_SET` (stateless consumers) skips an
  event whose key `consumer:applied:{<group>}:<id>` exists and sets it, with a 24 h TTL, after the handler succeeded.
- Version gate (state-carrying consumers, DB ledger only): the event is applied only if `data.version` is higher than
  the highest version this group applied for the same `subject`; otherwise the outcome is `STALE` and the handler is
  not called. A per-subject advisory lock makes this safe across replicas.
- Handlers get the tenant from `tenantid` through `TenantScope.run` (PLT-019). They never read another module's tables;
  for detail they call the owning module's API.

### 7.3 Retries and dead letters

- A failed entry stays pending. It is retried after `retry-base-ms * 2^(failures-1)` (1 s, 2 s, 4 s ... capped at 30 s),
  counted in `consumer:failures:{<group>}:<stream>:<entry>` (TTL 1 day).
- The 8th failure (`max-attempts`) XADDs `{originalStream, entryId, eventId, consumer, attempts, lastError}` to
  `ev:<region>:dlq`, acknowledges the entry, increments `consumer_dlq_total{group}` and logs one ERROR line.
  `lastError` is the exception class name: never the message, never event data.
- Alert `NabdConsumerDeadLetter` (`infra/observability/event-consumers.rules.yml`) fires on the first dead letter.

### 7.4 Replay CLI

A one-off run of the same image. There is no HTTP endpoint: only someone who can start the worker with its database and
Valkey credentials can replay, and every replay is audited (`events.dlq.replayed` in the tenant's chain,
`events.dlq.replay_failed` in the platform chain).

```
valkey-cli XRANGE ev:in:dlq - +          # find the entry id
java -jar app.jar --spring.main.web-application-type=none --app.events.consumer.enabled=false \
  --app.events.dlq.region=in --app.events.dlq.replay=<dlq entry id>[,<id>...] --app.events.dlq.replayed-by=<operator>
```

The replay reads the original entry from `originalStream` (it must still be within the stream's MAXLEN), runs it
through the group's ledger and version gate, and deletes the DLQ entry on success. Exit code 0 = all replayed,
1 = some not, 2 = bad arguments.

### 7.5 Lag

`consumer_lag_events{group,stream}` (entries not yet delivered to the group: Valkey's `lag`, or a capped count on
Redis 6.2) and `consumer_lag_seconds{group,stream}` (age of the oldest undelivered entry). They are refreshed every
`lag-refresh-ms` (15 s) on every replica, so alert on `max()`. `NabdConsumerLagging` fires when a group is more than
60 s behind for 5 minutes.

### 7.6 Groups

| group | strategy | gated | handles | status |
|---|---|---|---|---|
| projector | DB_LEDGER | yes | `clinical.allergy.changed.v1` -> `RegistryProjector.project(patient)` | built (OPS-017); the V221 trigger poller stays until OPS-016 runs everywhere |
| cache-invalidator | VALKEY_SET | no | `organization.config.changed.v1` -> `TenantConfigEvictions`: evicts the tenant's zone/region locally and PUBLISHes the tenant id on `nabd:cfg:changed`, which every instance subscribes to; `billing.catalogue.changed.v1` (OPS-021) -> INCR of the domain version in Valkey, then PUBLISH `<tenant>/CATALOGUE` on the same channel | built (OPS-020, FIX-C). A group delivers each entry to ONE replica, so the pub/sub broadcast is the fan-out to all instances. Without Valkey the outbox dispatcher calls the same bean |
| sse-fanout | VALKEY_SET | no | `visit.queue_entry.*`, `visit.eta.updated.v1` (pushed by EtaProjection straight to the hub, ACC-017), `scheduling.doctor_status/doctor_delay.changed.v1`, `scheduling.appointment.booked/cancelled/rescheduled/no_show.v1`, `scheduling.booking.routed.v1` (topic `requests`, ACC-010), and `comms.message.status_changed.v1` (topic `messages`, COM-006), `pharmacy.worklist.*` (topic `pharmacy.worklist`, PHL-012), and `iam.session.revoked/staff.changed/role.changed.v1` (close streams) -> `RealtimeHub.publish` | built (ACC-021), see valkey.md "Realtime (SSE)" |
| desk-exceptions | DB_LEDGER | no | `scheduling.appointment.arrived/cancelled/rescheduled.v1`, `scheduling.booking.routed.v1`, `visit.completed.v1` close items; `comms.handoff.requested.v1` (ACC-040, not produced yet) opens a hand-off item; `comms.message.status_changed.v1` with status `expired` opens a `reminder_not_sent` item on the appointment behind the reminder (COM-023, via `appointment_reminders.request_id`; also closed by cancel/move/arrival) -> `DeskExceptions` (ACC-032) | built. Pushes to the SSE topic `exceptions` directly after commit (no event type of its own); `DeskExceptionSweepJob` opens the time-based items and closes what the events missed |
| pharmacy-worklist | DB_LEDGER | no | `clinical.rx.signed.v1` -> `PharmacyWorklistService.onRxSigned` (PHL-012): the In-house worklist entry, idempotent on the prescription too | built. Without Valkey the outbox dispatcher calls the same bean |
| results-inbox | DB_LEDGER | no | `lab.result.validated.v1` -> `ResultsInboxService.onLabResultsReleased` (CLN-015): one `result_reviews` row per released result for its ordering doctor, idempotent on (result, doctor). Without Valkey the outbox dispatcher calls the same bean | built |
| rx-claim-audit | DB_LEDGER | no | `exchange.rx.dispense_claimed.v1` -> `RxNetworkClaimConsumer` (PHL-034): the issuing clinic's audit row `prescription.network_dispensed` (pharmacy display name only) | built. Without Valkey the outbox dispatcher calls the same bean |
| pharmacy-daily-sales | DB_LEDGER | no | `pharmacy.stock.batch_changed.v1` -> `DailySalesProjector` (PHL-025): recomputes pharmacy_item_daily_sales for the item's clinic today and yesterday from the movement log, idempotent by construction | built. Without Valkey the outbox dispatcher calls the same bean |
| visit-settlement | DB_LEDGER | no | `billing.invoice.settled.v1` -> `VisitApiService.completeSettled` (PLT-035): a visit still at its terminal billing stop is completed (CAS move, publishes `visit.queue_entry.changed.v1` for the board); already completed = no-op | built. Without Valkey the outbox dispatcher calls the same bean |
| care-visit-instructions | DB_LEDGER | no | `visit.completed.v1` -> `CareFanoutService.visitCompleted` (IDC-014): when the visit has an issued visit summary, visit_instructions to the patient and every CLINICAL caregiver (guardian, active BOOK_AND_RECORDS/FULL proxy); recipient re-checked at send time | built. Without Valkey the outbox dispatcher calls the same bean |
| care-missed-visit | DB_LEDGER | no | `scheduling.appointment.no_show.v1` -> `CareFanoutService.noShow` (IDC-014): for a member aged 60+, missed_visit_alert to every LOGISTICS caregiver (any live proxy, guardian); recipient re-checked at send time | built. Without Valkey the outbox dispatcher calls the same bean |
| care-procedure-post-care | DB_LEDGER | no | `specialty.session.completed.v1` -> `CareFanoutService.procedurePostCare` (CLN-048): when the catalogue item has post-care text, a PDF of the clinic's own wording behind an IDC-015 OTP link and a secure_link message (first name and link only) to the patient and every CLINICAL caregiver; recipient re-checked at send time | built. Without Valkey the outbox dispatcher calls the same bean |
| billing-deposits | VALKEY_SET | no | `scheduling.appointment.cancelled.v1` (at least cancellation_window_hours before the start, not `clinic_initiated`) -> `GatewayRefundService.refundAdvance`: the held booking deposit goes back to its gateway payment, outside any transaction; `scheduling.appointment.no_show.v1` -> the deposit is forfeited into a taxed no-show fee invoice paid from it (FIN-021). Idempotent through the advance status and the one-live-refund-per-advance index | built. Valkey only: without it the outbox dispatcher keeps its existing handlers for these types |
| package-card | DB_LEDGER | no | `billing.package.sold.v1` -> `PackageMessagingService.sendCard` (COM-044): an IDC-015 package_card secure link and the package_card message; one card event per instance | built. Without Valkey the outbox dispatcher calls the same bean |
| package-delivery | DB_LEDGER | no | `comms.message.status_changed.v1` -> `PackageMessagingService.deliveryChanged` (COM-044): the delivery status of the package ledger event that asked for the message (requestId from the Comms Gateway; in-process sends mapped by message id), forward only | built. Without Valkey the outbox dispatcher calls the same bean |
| usage-alerts | DB_LEDGER | no | `comms.usage.reported.v1` -> `MessageUsageService.onReported` (COM-015): when the month's WhatsApp count has reached 80% or 100% of the plan's allowance, one `message_usage_alerts` row per threshold and month (the in-app alert) and one `message_usage_alert` WhatsApp request per owner; no allowance on the plan = nothing | built. Only delivered over Valkey (the Comms Gateway is the producer; Core's outbox never carries this type) |
| sender-quality-alerts | DB_LEDGER | no | `comms.sender.throttled.v1` -> `SenderQualityAlertConsumer` (COM-021): on a rating, block-rate or override change of a clinic's own sender, one `sender_quality_alert` WhatsApp utility request per owner (to the owner's own number; no template = skipped, the Setup > WhatsApp banner stands); tier-only changes and the shared sender (nil tenant) send nothing | built. Only delivered over Valkey (the Comms Gateway is the producer) |
| web-push | VALKEY_SET | no | `visit.queue_entry.changed.v1` -> `queue.PatientReadyPushConsumer` (FEF-048): when the entry reaches the step right before `in_consult` in its department's flow (still at that status when read), `realtime.WebPushSender` sends `{kind: patient_ready, token, url: /my-day}` (no PHI) to each of the doctor's `web_push_subscriptions`; three 404/410 in a row delete a subscription | built. Without Valkey the outbox dispatcher calls the same bean (outside its transaction: `callsExternalProvider`) |
| eta-engine, comms, edge-projector | | | | their own stories |

## 8. Relay to Valkey Streams (OPS-016)

`com.nabd.hms.shared.relay.OutboxRelay` moves committed domain events to Valkey Streams. It runs in the Core worker
profile (same image, `SPRING_PROFILES_ACTIVE=worker`, `application-worker.yml` sets `app.relay.enabled=true`).

**Who finishes which row.** The relay and `OutboxDispatcher` never mark the same row done, because the rows are split
between them in SQL (V1680):

| Region | Domain rows (`ce_type` set) | Legacy rows (`whatsapp.send`, OTP, ...) |
|---|---|---|
| Valkey configured (`VALKEY_URL` set) | the relay only: `claim_relay_events` / `finish_relay_events` | the dispatcher only: `claim_outbox_events(limit, lease, true)` |
| no Valkey (dev, most tests) | the dispatcher, with the log-only `DomainEventHandlers` (no stream to publish to) | the dispatcher |

The switch is the presence of `VALKEY_URL`, which every pod of a region shares, so no pod can mark a domain row done
without an XADD in a region that has streams. A region with Valkey but no running worker keeps its domain events
pending and the 30 s alert fires; nothing is lost.

**Leader.** One leader per region database: `pg_try_advisory_lock` on a dedicated direct connection (not the business
pool, not PgBouncer: `RELAY_DB_URL`, falling back to `DB_URL`). Standbys retry every `lock-retry-ms` (2 s). A killed
leader's session ends and releases the lock, so a standby takes over within 10 s and claims from where the outbox
stands: unfinished rows are pending, or processing with a lease (10 s, a batch takes well under a second) that the next claim takes back.

**Loop.** The leader `LISTEN outbox` on the same connection and drains on every notification, and at least every
`poll-ms` (2 s) when a notification is lost. A drain claims batches of `batch-size` (500) with a lease, sends them in
one pipelined round trip (`XADD <stream> MAXLEN ~ <stream-maxlen> * ce <envelope>`), then finishes them fenced
(`status = 'processing' AND attempts = <claimed>`). A row is marked done only after every XADD of its batch
succeeded. On any Valkey error the whole batch goes back to pending at once, `relay_errors_total` counts it, and the
relay backs off `error-backoff-ms` (1 s). Delivery is at-least-once: a batch whose XADDs partly succeeded is sent
again, so consumers dedupe on the CloudEvents `id` (and the `version` gate, section 1).

**Stream entries.** Stream `ev:<region>:<domain>` (`ev:in:visit`, `ev:sa:billing`, ...). Each entry has one field,
`ce`, holding the structured CloudEvents envelope exactly as `outbox_cloudevents` renders it (section 2).

**Retention.** `MAXLEN ~ 1,000,000` per stream (`app.relay.stream-maxlen`), approximate trimming (Valkey trims whole
nodes, so a stream can hold somewhat more). 1,000,000 is 7 days at about 1.65 events/s (about 143,000 events a day)
on the busiest domain stream, at an envelope of under 2 KB (about 1 KB typical) roughly 1 GB per full stream. This is
an estimate for pilot traffic: recompute it as 7 x the busiest day's events of one domain and size the managed Valkey
(OPS-020) to match.

**Durability.** The streams are not a cache: a row is done once its XADD is acknowledged, so Valkey must keep acknowledged
entries across a restart or failover. The cell's ElastiCache Valkey runs with `durability = "sync"` (Valkey 9, Multi-AZ
transaction log before the ACK; `infra/terraform/modules/cell/aws/valkey.tf`, enforced by `check-terraform.py` and
`policy/cell.rego`). A self-managed Valkey needs `appendonly yes` + `appendfsync always` (`everysec` may lose the last
second of acknowledged entries, which the redrive below then has to cover).

**Redrive.** If entries are lost anyway (a Valkey without persistence, an operator `FLUSHALL`), done rows stay 7 days
(`OutboxPurgeJob`), so on-call puts the domain rows finished in a window back to pending and the relay XADDs them again;
consumers dedupe on the CloudEvents `id`. A one-off run of the worker image, audited (`events.relay.redriven`, platform
chain); exit code 0 = redriven, 2 = bad arguments (operator name, window empty or over 7 days):

```
java -jar app.jar --spring.main.web-application-type=none --app.events.consumer.enabled=false \
  --app.relay.redrive-from=2026-10-20T08:00:00Z --app.relay.redrive-to=2026-10-20T09:00:00Z --app.relay.redrive-by=<operator>
```

Pick the window from the restart time back to the oldest entry a consumer might not have read (its lag,
`consumer_lag_seconds`); a wider window only costs duplicate deliveries.

**Metrics and alerts** (`infra/observability/outbox-relay.rules.yml`):
- `relay_leader` (1 on the leader, 0 on standbys), `relay_errors_total`, `relay_events_published_total`.
- `NabdOutboxOldestPendingOver30s` on `outbox_oldest_pending_age_seconds` (OPS-014, every 15 s) > 30, `NabdRelayErrors`,
  `NabdRelayNoLeader`.

**Rules.** The relay never calls an HTTP API (`RelayArchitectureTest`). It sees only ids, attempts, the stream name and
the envelope (PHI-free by section 3).
