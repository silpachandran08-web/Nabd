package com.nabd.hms.billing;

import tools.jackson.core.type.TypeReference;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.OutboxEventHandler;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OPS-015 contract test: every catalogue producer publishes, in its business transaction, a CloudEvents envelope
 * (view outbox_cloudevents) whose data validates against api/events/&lt;type&gt;.schema.json, has no field on the PHI
 * denylist and is under 2 KB. Each envelope seen is written to target/event-samples for scripts/ci/events.py
 * (stage 3). Lives in billing only to reuse S10QaBillingSupport's visit/checkout/payment fixtures.
 */
class DomainEventContractApiTest extends S10QaBillingSupport {

    private static final Path EVENTS = Path.of("..", "api", "events");
    private static final Path SAMPLES = Path.of("target", "event-samples");
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @Autowired
    private EventPublisher publisher;

    @Autowired
    private List<OutboxEventHandler> handlers;

    @Autowired
    private com.nabd.hms.common.ClinicClock clinicClock;

    // ---- helpers ----

    private List<Map<String, Object>> envelopes(UUID tenantId, String where, Object... args) {
        List<String> rows = inTenantTx(tenantId, () -> jdbc.queryForList(
                "SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? " + where + " ORDER BY id", String.class,
                concat(tenantId, args)));
        return rows.stream().map(this::parse).toList();
    }

    private static Object[] concat(Object first, Object[] rest) {
        Object[] all = new Object[rest.length + 1];
        all[0] = first;
        System.arraycopy(rest, 0, all, 1, rest.length);
        return all;
    }

    private Map<String, Object> parse(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() { });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> envelope) {
        return (Map<String, Object>) envelope.get("data");
    }

    private Map<String, Object> schema(String type) throws Exception {
        return parse(Files.readString(EVENTS.resolve(type + ".schema.json")));
    }

    private static List<String> denylist() throws Exception {
        return Files.readAllLines(EVENTS.resolve("phi-denylist.txt")).stream().map(String::trim)
                .filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
    }

    /** The subset of JSON Schema the api/events schemas use; scripts/ci/events.py validates the samples with full jsonschema. */
    @SuppressWarnings("unchecked")
    private static List<String> violations(Map<String, Object> schema, Map<String, Object> data) {
        List<String> out = new ArrayList<>();
        Map<String, Map<String, Object>> props = (Map<String, Map<String, Object>>) schema.get("properties");
        for (String req : (List<String>) schema.get("required")) {
            if (!data.containsKey(req)) out.add("missing " + req);
        }
        for (var e : data.entrySet()) {
            Map<String, Object> p = props.get(e.getKey());
            Object v = e.getValue();
            if (p == null) { out.add("unknown field " + e.getKey()); continue; }
            String type = (String) p.get("type");
            boolean typeOk = "string".equals(type) ? v instanceof String : "integer".equals(type) ? v instanceof Integer || v instanceof Long
                    : !"boolean".equals(type) || v instanceof Boolean;
            if (!typeOk) out.add(e.getKey() + " is not " + type);
            if (p.containsKey("const") && !p.get("const").equals(v)) out.add(e.getKey() + " != const " + p.get("const"));
            if (p.containsKey("enum") && !((List<Object>) p.get("enum")).contains(v)) out.add(e.getKey() + " not in enum: " + v);
            if (p.containsKey("pattern") && !Pattern.compile((String) p.get("pattern")).matcher(String.valueOf(v)).find()) {
                out.add(e.getKey() + " does not match " + p.get("pattern") + ": " + v);
            }
            if (p.containsKey("minimum") && ((Number) v).longValue() < ((Number) p.get("minimum")).longValue()) out.add(e.getKey() + " < minimum");
            if (p.containsKey("maximum") && ((Number) v).longValue() > ((Number) p.get("maximum")).longValue()) out.add(e.getKey() + " > maximum");
        }
        return out;
    }

    /** Envelope shape, schema-valid data, PHI denylist, size; writes the sample for the CI script. Returns the type. */
    private String assertContract(UUID tenantId, Map<String, Object> env) throws Exception {
        String type = (String) env.get("type");
        assertThat(env).containsKeys("specversion", "id", "source", "type", "time", "subject", "tenantid", "region", "dataschema",
                "datacontenttype", "data");
        assertThat(env.get("specversion")).isEqualTo("1.0");
        assertThat(env.get("tenantid")).isEqualTo(tenantId.toString());
        assertThat(env.get("dataschema")).isEqualTo("urn:nabd:event-schema:" + type);
        assertThat(env.get("source")).isEqualTo(Arrays.stream(DomainEventType.values()).filter(t -> t.type().equals(type))
                .findFirst().orElseThrow(() -> new AssertionError("not in catalogue: " + type)).source());
        UUID.fromString((String) env.get("subject"));
        Map<String, Object> d = data(env);
        assertThat(violations(schema(type), d)).as("%s data %s", type, d).isEmpty();
        assertThat(((Number) d.get("version")).longValue()).as("version = envelope id").isEqualTo(Long.parseLong((String) env.get("id")));
        for (String k : d.keySet()) {
            assertThat(denylist()).as("%s field %s is on the PHI denylist", type, k).noneMatch(w -> k.toLowerCase().contains(w));
        }
        byte[] bytes = objectMapper.writeValueAsBytes(env);
        assertThat(bytes.length).as("%s envelope size", type).isLessThan(2048);
        Files.createDirectories(SAMPLES);
        Files.write(SAMPLES.resolve(type + "-" + env.get("id") + ".json"), bytes);
        return type;
    }

    private void workingHoursEveryDay(Env e) {
        for (int d = 0; d < 7; d++) {
            exchange("/v1/doctors/" + e.owner().id() + "/working-hours", HttpMethod.POST, authedJsonBody(e.token(), Map.of(
                    "dayOfWeek", d, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        }
    }

    private ResponseEntity<Map> call(Env e, HttpMethod m, String path, Object body) {
        ResponseEntity<Map> r = exchange(path, m, body == null ? authed(e.token()) : authedJsonBody(e.token(), body), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s %s: %s", m, path, r.getBody()).isTrue();
        return r;
    }

    private static String id(ResponseEntity<Map> r) {
        return (String) r.getBody().get("id");
    }

    // ---- AC1 + AC6: check-in -> exactly one queue_entry.created in the same transaction, traceparent carried ----

    @Test
    void checkInPublishesExactlyOneQueueEntryCreatedInItsTransactionCarryingTheRequestTraceparent() throws Exception {
        Env e = env();
        ResponseEntity<Map> c = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBodyWithHeader(e.token(), "traceparent", TRACEPARENT,
                Map.of("patientId", patient(e.token()), "doctorId", e.owner().id().toString())), Map.class);
        assertThat(c.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String entry = id(c);

        List<Map<String, Object>> created = envelopes(e.tenant().id(), "AND envelope->>'type' = 'visit.queue_entry.created.v1'");
        assertThat(created).hasSize(1);
        Map<String, Object> env = created.get(0);
        assertContract(e.tenant().id(), env);
        assertThat(data(env).keySet()).containsExactlyInAnyOrder("tenantId", "entryId", "doctorId", "queueDate", "status", "version");
        assertThat(data(env)).containsEntry("entryId", entry).containsEntry("doctorId", e.owner().id().toString())
                .containsEntry("status", "checked_in").containsEntry("tenantId", e.tenant().id().toString());
        LocalDate.parse((String) data(env).get("queueDate"));
        assertThat(env.get("subject")).isEqualTo(entry);
        assertThat(env.get("traceparent")).isEqualTo(TRACEPARENT);
        assertThat(env.get("region")).isIn("in", "ae", "sa", "qa");
        // same transaction: the outbox row and the queue row were written by one transaction id
        Boolean sameTx = inTenantTx(e.tenant().id(), () -> jdbc.queryForObject(
                "SELECT o.xmin::text = q.xmin::text FROM outbox_events o JOIN queue_entries q ON q.id = o.aggregate_id "
                        + "WHERE o.ce_type = 'visit.queue_entry.created.v1' AND q.id = ?::uuid", Boolean.class, entry));
        assertThat(sameTx).isTrue();
    }

    @Test
    void anInvalidOrMissingTraceparentIsNotStored() {
        Env e = env();
        exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBodyWithHeader(e.token(), "traceparent", "00-not-a-trace<script>",
                Map.of("patientId", patient(e.token()), "doctorId", e.owner().id().toString())), Map.class);
        checkIn(e);
        List<Map<String, Object>> created = envelopes(e.tenant().id(), "AND envelope->>'type' = 'visit.queue_entry.created.v1'");
        assertThat(created).hasSize(2).allSatisfy(env -> assertThat(env).doesNotContainKey("traceparent"));
    }

    // ---- AC2 + AC3: every catalogue producer emits schema-valid, PHI-free events < 2 KB ----

    @Test
    void everyCatalogueProducerEmitsSchemaValidPhiFreeEventsUnder2Kb() throws Exception {
        Env e = env();
        UUID t = e.tenant().id();
        UUID doctor = e.owner().id();
        ClinicianFixture.licensed(e.owner());
        workingHoursEveryDay(e);
        String p = patient(e.token());

        // scheduling.appointment.booked / rescheduled / cancelled
        LocalDate tomorrow = clinicClockToday(t).plusDays(1);
        String slot = tomorrow.atTime(10, 0).atZone(zone(t)).toInstant().toString();
        String appt = id(call(e, HttpMethod.POST, "/v1/appointments", Map.of("patientId", p, "doctorId", doctor.toString(), "startTime", slot)));
        String moved = id(call(e, HttpMethod.POST, "/v1/appointments/" + appt + "/reschedule",
                Map.of("newStartTime", tomorrow.atTime(10, 15).atZone(zone(t)).toInstant().toString())));
        call(e, HttpMethod.POST, "/v1/appointments/" + moved + "/cancel", Map.of("reasonCode", "illness"));

        // scheduling.appointment.arrived: today's appointment, written directly (a booking must be in the future on the grid)
        UUID today = inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time) "
                + "VALUES (?, ?::uuid, ?, now(), now() + interval '15 minutes') RETURNING id", UUID.class, t, p, doctor));
        String arrivedEntry = id(call(e, HttpMethod.POST, "/v1/queue/check-in", Map.of("patientId", p, "doctorId", doctor.toString(),
                "appointmentId", today.toString())));

        // visit.queue_entry.created / changed, visit.completed, billing.payment.recorded, billing.invoice.paid
        move(e, arrivedEntry, "waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending");
        ResponseEntity<Map> inv = checkout(e.token(), arrivedEntry, List.of(line("SVC", 1)));
        assertThat(inv.getStatusCode().is2xxSuccessful()).as("%s", inv.getBody()).isTrue();
        assertThat(pay(e.token(), id(inv), "cash", 200).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(pay(e.token(), id(inv), "card", 300).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // clinical.rx.signed
        String rxEntry = checkIn(e);
        call(e, HttpMethod.PATCH, "/v1/clinical/prescriptions/" + rxEntry, Map.of("items", List.of(Map.of("drugName", "Paracetamol", "dosage", "500mg"))));
        call(e, HttpMethod.POST, "/v1/clinical/prescriptions/" + rxEntry + "/sign", null);

        // clinical.allergy.changed (recorded, corrected, removed)
        String allergy = id(call(e, HttpMethod.POST, "/v1/clinical/patients/" + p + "/allergies", Map.of("substance", "Latex", "severity", "mild")));
        call(e, HttpMethod.PATCH, "/v1/clinical/allergies/" + allergy, Map.of("severity", "moderate", "reason", "entered wrong"));
        call(e, HttpMethod.PATCH, "/v1/clinical/allergies/" + allergy + "/deactivate", Map.of("reason", "ruled out"));

        // consent.changed
        assertThat(exchange("/v1/patients/" + p + "/consent/withdraw", HttpMethod.POST, authedJsonBody(e.token(), Map.of("consentType", "messaging")),
                Void.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // scheduling.doctor_delay.changed (announced, cleared)
        call(e, HttpMethod.POST, "/v1/doctors/" + doctor + "/delay", Map.of("delayMinutes", 20, "reason", "surgery overran"));
        assertThat(exchange("/v1/doctors/" + doctor + "/delay/clear", HttpMethod.POST, authed(e.token()), Void.class).getStatusCode().is2xxSuccessful()).isTrue();

        // organization.calendar.changed (ADM-028: a holiday added)
        call(e, HttpMethod.POST, "/v1/setup/holidays", Map.of("holidayDate", "2031-01-02", "name", "Contract day", "recurring", false));

        // organization.messaging_settings.changed (COM-024)
        call(e, HttpMethod.PUT, "/v1/setup/messaging-settings", Map.of("quietHours", Map.of("enabled", true, "start", "21:00", "end", "09:00"),
                "prayerWindows", Map.of("enabled", true, "method", "umm_al_qura", "bufferMinutes", 20,
                        "fridayBlock", Map.of("start", "11:30", "end", "13:30"), "latitude", 24.7136, "longitude", 46.6753)));

        // organization.config.changed, billing.catalogue.changed
        call(e, HttpMethod.PATCH, "/v1/setup/policies/session.idle_lock_minutes", Map.of("value", "10"));
        Map<String, Object> charge = new HashMap<>(Map.of("code", "ECG", "name", "ECG", "category", "Procedure", "baseAmount", 300,
                "effectiveFrom", "2026-01-01", "active", true));
        String chargeId = id(call(e, HttpMethod.POST, "/v1/setup/charges", charge));
        charge.put("baseAmount", 350);
        call(e, HttpMethod.PATCH, "/v1/setup/charges/" + chargeId, charge);

        // iam.role.changed, iam.staff.changed, iam.session.revoked
        String role = id(call(e, HttpMethod.POST, "/v1/roles", Map.of("name", "Front desk " + UUID.randomUUID().toString().substring(0, 6),
                "grants", List.of(fullGrant("queue")))));
        SeededStaff other = seedStaff(e.tenant(), e.owner().roleId(), "other" + t + "@a.com", phone(), false);
        loginAndGetAccessToken(other);
        call(e, HttpMethod.PATCH, "/v1/staff/" + other.id(), Map.of("roleId", role));

        Set<String> seen = new TreeSet<>();
        for (Map<String, Object> env : envelopes(t, "")) {
            seen.add(assertContract(t, env));
        }
        Set<String> expected = Arrays.stream(DomainEventType.values()).map(DomainEventType::type).collect(Collectors.toCollection(TreeSet::new));
        expected.remove(DomainEventType.TENANT_REGION_PINNED.type()); // published by provisioning go-live: Ops061RegionsApiTest
        expected.remove(DomainEventType.TENANT_PROVISIONED.type()); // PLT-062: published by the cell go_live command, Plt062CellProvisioningApiTest
        expected.remove(DomainEventType.TENANT_STATUS_CHANGED.type()); // ADM-020: operator-plane lifecycle move, Adm020LifecycleApiTest
        expected.remove(DomainEventType.NOTIFICATION_REQUESTED.type()); // COM-004: produced by NotificationService, contract-tested in NotificationContractApiTest
        expected.remove(DomainEventType.NOTIFICATION_CANCELLED.type());
        // COM-001: produced by the WhatsApp webhook processor, not over this HTTP flow; WhatsAppInboxApiTest covers the producer
        expected.remove(DomainEventType.INBOUND_RECEIVED.type());
        expected.remove(DomainEventType.MESSAGE_STATUS_CHANGED.type());
        expected.remove(DomainEventType.THREAD_MODE_CHANGED.type()); // COM-032: produced by services/comms-gateway (ReplyServiceTest)
        expected.remove(DomainEventType.THREAD_TAGGED_CLINICAL.type());
        expected.remove(DomainEventType.ORGANIZATION_IMPORT_COMPLETED.type()); // ADM-012: produced by the import worker, Adm012ImportApiTest
        expected.remove(DomainEventType.LAB_QC_RUN_REJECTED.type()); // PHL-054: produced by LabQcService, asserted in Phl054LabQcApiTest
        expected.remove(DomainEventType.QUEUE_PAUSED.type()); // ACC-024: Acc024DelayBroadcastApiTest (announced and cleared are emitted by this test's delay flow)
        expected.remove(DomainEventType.DRUG_MASTER_VERSION_ACTIVATED.type()); // CLN-019: published on drug master activation (DrugMasterApiTest)
        expected.remove(DomainEventType.PLATFORM_INCIDENT_OPENED.type()); // PLT-051: operator-plane producer, Plt051IncidentApiTest
        expected.remove(DomainEventType.PLATFORM_MAINTENANCE_SCHEDULED.type()); // PLT-060: operator-plane producer, Plt060MaintenanceApiTest
        expected.remove(DomainEventType.PLATFORM_ENTITLEMENTS_CHANGED.type()); // PLT-059: operator-plane producer, Plt059EntitlementsApiTest
        expected.remove(DomainEventType.PRIVACY_NOTICE_PUBLISHED.type()); // IDC-003: Idc003PrivacyNoticeApiTest
        expected.remove(DomainEventType.BOOKING_ROUTED.type()); // ACC-009/010: Acc009BookingRoutingApiTest, Acc010BookingRequestsApiTest
        expected.remove(DomainEventType.APPOINTMENT_NO_SHOW.type()); // ACC-025: Acc025NoShowApiTest
        expected.remove(DomainEventType.REFUND_APPROVED.type()); // FIN-013: Fin013RefundApiTest
        expected.remove(DomainEventType.CREDIT_NOTE_ISSUED.type()); // FIN-013: produced by refund approval, Fin013RefundApiTest
        expected.remove(DomainEventType.GATEWAY_REFUND_PROCESSED.type()); // FIN-021: produced by the gateway webhook, Fin021GatewayRefundApiTest
        expected.remove(DomainEventType.BREAK_GLASS_ACTIVATED.type()); // PLT-012: Plt012BreakGlassStepUpApiTest
        expected.remove(DomainEventType.BREAK_GLASS_ENDED.type()); // PLT-012: Plt012BreakGlassStepUpApiTest
        expected.remove(DomainEventType.PLANS_PLAN_PUBLISHED.type()); // ADM-034: Adm037OwnerPlanApiTest
        expected.remove("patient.dsr.received.v1"); // PLT-047: Plt047DsrApiTest
        expected.remove("patient.dsr.export_ready.v1"); // PLT-047: produced by the export worker, Plt047DsrExportApiTest
        expected.remove("patient.dsr.completed.v1"); // IDC-022: Idc022CorrectionApiTest
        expected.remove("iam.staff.suspended.v1"); // ADM-018: Adm018StaffAccessApiTest
        expected.remove("organization.licence.expiring.v1"); // ADM-032: Adm032LicenceLifecycleApiTest
        expected.remove("organization.licence.lapsed.v1"); // ADM-032: Adm032LicenceLifecycleApiTest
        expected.remove("billing.payout_statement.approved.v1"); // FIN-033: Fin033PayoutStatementApiTest
        expected.remove("patient.erasure.scheduled.v1"); // PLT-048: Plt048ErasureApiTest
        expected.remove("patient.retention.run_completed.v1"); // PLT-049: Plt049RetentionApiTest
        expected.remove("patient.erasure.completed.v1"); // PLT-048: Plt048ErasureApiTest
        expected.remove(DomainEventType.SENDER_THROTTLED.type()); // COM-021: produced by services/comms-gateway (QualityEventsDbTest)
        expected.remove(DomainEventType.SENDER_ACTIVATED.type()); // COM-017: produced by services/comms-gateway (Com017OnboardingDbTest)
        expected.remove(DomainEventType.USAGE_REPORTED.type()); // COM-015: produced by services/comms-gateway (Com015UsageTest)
        expected.remove(DomainEventType.ATTACHMENT_SCANNED.type()); // PLT-029: produced by the file scan worker, Plt029FilesApiTest
        expected.remove(DomainEventType.PATIENT_LINK_OPENED.type()); // PLT-041: written by LinkOpenRecorder when the secure-link service reports an open, Plt041LinkOpenApiTest
        expected.remove(DomainEventType.PHARMACY_STOCK_BATCH_CHANGED.type()); // PHL-005: Phl005StockBatchesApiTest
        expected.remove(DomainEventType.DISCOUNT_APPROVAL_REQUESTED.type()); // FIN-018: Fin018DiscountApprovalApiTest
        expected.remove(DomainEventType.DISCOUNT_APPROVAL_DECIDED.type()); // FIN-018: Fin018DiscountApprovalApiTest
        expected.remove(DomainEventType.PHARMACY_STOCK_TAKE_POSTED.type()); // PHL-010: Phl010StockTakeApiTest
        expected.remove(DomainEventType.PHARMACY_WORKLIST_ENTRY_CREATED.type()); // PHL-012: Phl012WorklistApiTest
        expected.remove(DomainEventType.PHARMACY_WORKLIST_STATUS_CHANGED.type()); // PHL-012: Phl012WorklistApiTest
        expected.remove(DomainEventType.PHARMACY_RETURN_ACCEPTED.type()); // PHL-011: Phl011PharmacyReturnApiTest
        expected.remove(DomainEventType.PATIENT_PROXY_CHANGED.type()); // IDC-013: Idc013ProxyChangeApiTest
        expected.remove(DomainEventType.PATIENT_GUARDIAN_HANDOVER_DUE.type()); // IDC-012: Idc012ProfileClaimApiTest
        expected.remove(DomainEventType.PATIENT_GUARDIAN_HANDOVER_COMPLETED.type()); // IDC-012: Idc012ProfileClaimApiTest
        expected.remove(DomainEventType.ORGANIZATION_EXPORT_READY.type()); // ADM-015: Adm015DataExportApiTest
        expected.remove(DomainEventType.ORGANIZATION_OFFBOARDING_ERASED.type()); // ADM-016: produced by the erasure worker, Adm016OffboardingApiTest
        expected.remove(DomainEventType.TEMPLATE_STATUS_CHANGED.type()); // COM-013: Com013TemplateLifecycleApiTest
        expected.remove(DomainEventType.APPOINTMENT_CONFIRMED.type()); // COM-043: Com043ReminderApiTest
        expected.remove(DomainEventType.RECALL_CREATED.type()); // COM-052: Com052RecallOrderApiTest
        expected.remove(DomainEventType.ENGAGEMENT_CHECKIN_NOT_WELL.type()); // COM-046: Com046CheckinApiTest
        expected.remove(DomainEventType.ENGAGEMENT_INTAKE_SUBMITTED.type()); // COM-047: Com047IntakeApiTest
        expected.remove(DomainEventType.ENGAGEMENT_COMPLAINT_OPENED.type()); // COM-058: Com058ComplaintsApiTest
        expected.remove(DomainEventType.SPECIALTY_PROFILE_ASSIGNED.type()); // CLN-042: Cln042SpecialtyProfilesApiTest
        expected.remove(DomainEventType.PATIENT_NOTIFICATION_PREFERENCES_CHANGED.type()); // COM-025: Com025NotificationPreferencesApiTest
        expected.remove(DomainEventType.RX_REVOKED.type()); // CLN-023: Cln023RxPdfApiTest
        expected.remove(DomainEventType.PHARMACY_STOCK_ALERTS_DIGEST_READY.type()); // PHL-008: Phl008StockAlertsApiTest
        expected.remove(DomainEventType.PHARMACY_BATCH_QUARANTINED.type()); // PHL-009: Phl009QuarantineApiTest
        expected.remove(DomainEventType.BREAK_GLASS_REVIEWED.type()); // PLT-013: Plt013BreakGlassReviewApiTest
        expected.remove(DomainEventType.EXCHANGE_BREAK_GLASS_OPENED.type()); // IDC-030: Idc030BreakGlassV2ApiTest
        expected.remove(DomainEventType.EXCHANGE_BREAK_GLASS_REVIEWED.type()); // IDC-030: Idc030BreakGlassV2ApiTest
        expected.remove(DomainEventType.PACKAGE_SOLD.type()); // COM-044: Com044PackageMessagingApiTest
        expected.remove(DomainEventType.ESTIMATE_APPROVED.type()); // FIN-030: Fin030EstimateApiTest
        expected.remove(DomainEventType.SPECIALTY_PHOTO_ADDED.type()); // CLN-047: Cln047DermPhotosApiTest
        expected.remove(DomainEventType.SPECIALTY_DENTAL_PLAN_STAGE_CHANGED.type()); // CLN-051: Cln051DentalPlansApiTest
        expected.remove(DomainEventType.SPECIALTY_OBSERVATION_RECORDED.type()); // CLN-044: Cln044SpecialtyFieldsApiTest
        expected.remove(DomainEventType.SPECIALTY_SESSION_COMPLETED.type()); // CLN-048: Cln048ProcedureSessionsApiTest
        expected.remove(DomainEventType.PHARMACY_OTC_SALE_COMPLETED.type()); // PHL-019: Phl019CounterSaleApiTest
        expected.remove(DomainEventType.ORGANIZATION_BRANCH_CREATED.type()); // PLT-022: Plt022OwnerBranchApiTest
        expected.remove(DomainEventType.BRANCH_SWITCHED.type()); // PLT-023: Plt023BranchSwitchApiTest
        expected.remove(DomainEventType.REPORTING_EXPORT_CREATED.type()); // ADM-047: Adm047ReportsLibraryApiTest
        expected.remove(DomainEventType.REPORTING_REPORT_DELIVERY_REQUESTED.type()); // ADM-051: Adm051ReportSchedulesApiTest
        expected.remove(DomainEventType.LAB_CATALOGUE_CHANGED.type()); // PHL-041: Phl041LabCatalogueApiTest
        expected.remove(DomainEventType.LAB_ORDER_PLACED.type()); // PHL-043: Phl043LabOrderApiTest
        expected.remove(DomainEventType.LAB_RESULT_VALIDATED.type()); // PHL-048: Phl048LabValidationApiTest
        expected.remove(DomainEventType.LAB_RESULT_AMENDED.type()); // PHL-048: Phl048LabValidationApiTest
        expected.remove(DomainEventType.LAB_REPORT_RELEASED.type()); // PHL-049: Phl049LabReportApiTest
        expected.remove(DomainEventType.PHARMACY_PURCHASE_ORDER_SENT.type()); // PHL-026: Phl026PurchaseOrderApiTest
        expected.remove(DomainEventType.LAB_CRITICAL_VALUE_RAISED.type()); // PHL-050: Phl050CriticalAlertApiTest
        expected.remove(DomainEventType.LAB_CRITICAL_VALUE_ESCALATED.type()); // PHL-050: Phl050CriticalAlertApiTest
        expected.remove(DomainEventType.LAB_CRITICAL_VALUE_ACKNOWLEDGED.type()); // PHL-050: Phl050CriticalAlertApiTest
        expected.remove(DomainEventType.CLINICAL_RESULT_ACKNOWLEDGED.type()); // CLN-015: Cln015ResultsInboxApiTest
        expected.remove(DomainEventType.CLINICAL_RECORD_SENSITIVITY_CHANGED.type()); // IDC-028: Idc028SensitivityApiTest
        expected.remove(DomainEventType.CLINICAL_SETTINGS_CHANGED.type()); // CLN-011: Cln011SharedTemplatesApiTest
        expected.remove(DomainEventType.ACCESS_POLICY_CHANGED.type()); // IDC-029: Idc029AccessPolicyApiTest
        expected.remove(DomainEventType.LISTING_CHANGED.type()); // ACC-051: Acc051AggregatorListingApiTest
        expected.remove(DomainEventType.INSURANCE_PREAUTH_DECIDED.type()); // FIN-037: Fin037PreauthApiTest
        expected.remove(DomainEventType.PHARMACY_REGISTER_ENTRY_RECORDED.type()); // PHL-022: Phl022ControlledRegisterApiTest
        expected.remove(DomainEventType.TELECONSULT_ENDED.type()); // CLN-059: Cln059TeleconsultApiTest
        expected.remove(DomainEventType.INSURANCE_CLAIM_SUBMITTED.type()); // FIN-038: Fin038ClaimsApiTest
        expected.remove(DomainEventType.INSURANCE_CLAIM_SETTLED.type()); // FIN-038: Fin038ClaimsApiTest
        expected.remove("insurance.preauth.decided.v1"); // FIN-037: Fin037PreauthApiTest
        expected.remove("identity.abdm.care_context_linked.v1"); // IDC-057: Idc057CareContextApiTest
        expected.remove("exchange.care_context.bundle_ready.v1"); // CLN-028: Cln028RxExchangeApiTest
        expected.remove(DomainEventType.PHARMACY_REGISTER_BALANCE_MISMATCH.type()); // PHL-024: Phl024RegisterBalanceApiTest
        expected.remove(DomainEventType.PHARMACY_RX_READY_FOR_PICKUP.type()); // PHL-015: Phl015PartialBalanceApiTest
        expected.remove(DomainEventType.EINVOICE_ACCEPTED.type()); // FIN-011: Fin011EinvoiceApiTest
        expected.remove(DomainEventType.INSURANCE_COVERAGE_SET.type()); // FIN-036: Fin036InsuranceApiTest
        expected.remove(DomainEventType.RX_ALERT_DECIDED.type()); // CLN-033: Cln033AlertTiersApiTest
        expected.remove(DomainEventType.LAB_ORDER_STATUS_CHANGED.type()); // PHL-043: Phl043LabOrderApiTest, LabCollectionApiTest
        expected.remove(DomainEventType.LAB_RESULT_ENTERED.type()); // PHL-047: Phl047LabResultsApiTest
        expected.remove(DomainEventType.LAB_SAMPLE_COLLECTED.type()); // PHL-045: LabCollectionApiTest
        expected.remove(DomainEventType.PATIENT_BRANCH_LINK_CREATED.type()); // PLT-024: Plt024BrandDirectoryApiTest
        expected.remove(DomainEventType.PHARMACY_DISPENSED.type()); // PHL-014: Phl014DispenseApiTest
        expected.remove(DomainEventType.PHARMACY_GRN_POSTED.type()); // PHL-027: Phl027PoReceiptApiTest
        expected.remove(DomainEventType.REPORTING_OPS_ALERT_RAISED.type()); // ADM-042: Adm042LiveOpsSseApiTest
        expected.remove(DomainEventType.NURSING_INBOX_ITEM_CREATED.type()); // CLN-016: Cln016ClinicalInboxApiTest
        expected.remove(DomainEventType.NURSING_INBOX_ITEM_SLA_BREACHED.type()); // CLN-016: Cln016ClinicalInboxApiTest
        expected.remove(DomainEventType.PROVISIONING_JOB_COMPLETED.type()); // ADM-003: Adm003TrialApiTest
        expected.remove(DomainEventType.PROVISIONING_TRIAL_STARTED.type()); // ADM-003: Adm003TrialApiTest
        expected.remove(DomainEventType.SPECIALTY_VACCINE_DUE.type()); // CLN-052: Cln052VaccineScheduleApiTest
        expected.remove(DomainEventType.SPECIALTY_GROWTH_ALERT_RAISED.type()); // CLN-053: Cln053GrowthApiTest
        expected.remove(DomainEventType.LAB_SAMPLE_REJECTED.type()); // PHL-046: Phl046LabBenchApiTest
        expected.remove(DomainEventType.PATIENT_SECURE_LINK_ISSUED.type()); // IDC-015: Idc015SecureLinkApiTest
        expected.remove(DomainEventType.PATIENT_SECURE_LINK_OPENED.type()); // IDC-015: Idc015SecureLinkApiTest
        expected.remove(DomainEventType.PHARMACY_REFILL_DUE.type()); // PHL-031: Phl031RefillApiTest
        expected.remove(DomainEventType.GATEWAY_CONNECTED.type()); // FIN-019: Fin019GatewayApiTest
        expected.remove(DomainEventType.PAYMENT_INTENT_PAID.type()); // FIN-020: Fin020PaymentIntentApiTest
        expected.remove(DomainEventType.AUDIT_CHAIN_VERIFY_FAILED.type()); // PLT-038: Ops067AuditChainSealApiTest
        expected.remove(DomainEventType.NURSING_TASK_CREATED.type()); // CLN-017: Cln017NursingTaskApiTest
        expected.remove(DomainEventType.NURSING_TASK_ESCALATED.type()); // CLN-017: Cln017NursingTaskApiTest
        expected.remove(DomainEventType.LAB_SEND_OUT_DISPATCHED.type()); // PHL-055: Phl055LabSendOutApiTest
        expected.remove(DomainEventType.REFERRAL_CREATED.type()); // CLN-013: ReferralApiTest
        expected.remove(DomainEventType.PATIENT_CONSENT_CAPTURED.type()); // IDC-005: Idc005ChatConsentApiTest
        expected.remove(DomainEventType.PATIENT_MEMBER_ADDED.type()); // IDC-010: Idc010ChatMemberApiTest
        expected.remove(DomainEventType.PACKAGE_INSTALMENT_PAID.type()); // FIN-026: Fin026PackageInstalmentsApiTest
        expected.remove(DomainEventType.VISIT_STATION_COMPLETED.type()); // ACC-020: Acc020JourneyApiTest
        expected.remove(DomainEventType.VISIT_CHECKIN_ATTEMPT_FAILED.type()); // ACC-033: Acc033SelfCheckInApiTest
        expected.remove(DomainEventType.PHARMACY_VERIFICATION_LINE_REFUSED.type()); // PHL-017: Phl017VerificationApiTest
        expected.remove(DomainEventType.WAITLIST_OFFER_MADE.type()); // ACC-027: Acc027WaitlistSelfJoinApiTest
        expected.remove(DomainEventType.WAITLIST_OFFER_ACCEPTED.type()); // ACC-027: Acc027WaitlistSelfJoinApiTest
        expected.remove(DomainEventType.MEDIA_ATTACHED.type()); // COM-033: published by the Comms Gateway (InboundMediaServiceTest)
        expected.remove(DomainEventType.RECALL_DUE.type()); // COM-054: Com054RecallDueApiTest
        expected.remove(DomainEventType.SPECIALTY_CAST_REMOVAL_DUE.type()); // CLN-055: Cln055OrthApiTest
        expected.remove(DomainEventType.SPECIALTY_PREGNANCY_STARTED.type()); // CLN-056: Cln056PregnancyApiTest
        expected.remove("clinical.prescription.routed.v1"); // CLN-025: Cln025RxRoutingApiTest
        expected.remove("exchange.rx.dispense_claimed.v1"); // PHL-034: Phl034RxNetworkApiTest
        expected.remove(DomainEventType.PAYOUT_STATEMENT_APPROVED.type()); // FIN-033: Fin033PayoutStatementApiTest
        expected.remove("billing.package_instance.replaced.v1"); // FIN-029: Fin029PackageTransferChangeApiTest
        expected.remove("billing.package_instance.transferred.v1"); // FIN-029: Fin029PackageTransferChangeApiTest
        expected.remove("patient.registry_summary.updated.v1"); // OPS-007: S10QaOps007RegistryTest
        expected.remove("organization.listing.changed.v1"); // ACC-051: Acc051AggregatorListingApiTest
        expected.remove("pharmacy.offline_bill.synced.v1"); // PHL-036: Phl036OfflineBillSyncApiTest
        expected.remove("pharmacy.sync.conflict_raised.v1"); // PHL-037: Phl037SyncConflictApiTest
        expected.remove("organization.hospital_module.mode_changed.v1"); // HOS-002: Hos002HospitalModuleApiTest
        expected.remove("lab.qc.run_rejected.v1"); // PHL-054: Phl054LabQcApiTest
        expected.remove("platform.incident.opened.v1"); // PLT-051: Plt051IncidentApiTest
        expected.remove("platform.maintenance.scheduled.v1"); // PLT-060: Plt060MaintenanceApiTest
        expected.remove("clinical.rx_purchase.reported.v1"); // CLN-027: Cln027RxPurchaseReportApiTest
        expected.remove("visit.checkin_attempt.failed.v1"); // ACC-033: Acc033SelfCheckInApiTest
        expected.remove("specialty.register.review_overdue.v1"); // CLN-046: Cln046RegistersApiTest
        expected.remove("engagement.feedback.received.v1"); // COM-057: Com057FeedbackApiTest
        expected.remove("specialty.patch_test.applied.v1"); // CLN-049: Cln049DermPatchBodyMapApiTest
        expected.remove("specialty.photo_followup.due.v1"); // CLN-049: Cln049DermPatchBodyMapApiTest
        expected.remove("engagement.referral.qualified.v1"); // COM-059: Com059ReferralApiTest
        expected.remove("billing.membership.enrolled.v1"); // FIN-031: Fin031MembershipApiTest
        expected.remove("identity.person.linked.v1"); // IDC-033: Idc033PersonLinkApiTest
        expected.remove("consent.artefact.requested.v1"); // IDC-040: Idc040ConsentApiTest
        expected.remove("consent.artefact.activated.v1"); // IDC-040: Idc040ConsentApiTest
        expected.remove("consent.artefact.narrowed.v1"); // IDC-040: Idc040ConsentApiTest
        expected.remove("consent.artefact.mirrored.v1"); // IDC-058: Idc058AbdmHipApiTest
        expected.remove("exchange.chain_directory.looked_up.v1"); // IDC-054: Idc054ChainDirectoryApiTest
        expected.remove("identity.registration.verified.v1"); // IDC-037: Idc037PractitionerRegistrationApiTest
        assertThat(seen).isEqualTo(expected);

        // spot checks on content
        assertThat(envelopes(t, "AND envelope->>'type' = 'billing.invoice.paid.v1'")).singleElement()
                .satisfies(env -> assertThat(data(env)).containsEntry("invoiceId", id(inv)).containsEntry("totalMinor", 50000));
        assertThat(envelopes(t, "AND envelope->>'type' = 'scheduling.appointment.rescheduled.v1'")).singleElement()
                .satisfies(env -> assertThat(data(env)).containsEntry("appointmentId", moved).containsEntry("previousAppointmentId", appt));
        assertThat(envelopes(t, "AND envelope->>'type' = 'iam.session.revoked.v1'")).singleElement()
                .satisfies(env -> assertThat(data(env)).containsEntry("staffId", other.id().toString()));
        assertThat(envelopes(t, "AND envelope->>'type' = 'clinical.allergy.changed.v1'")).extracting(env -> data(env).get("change"))
                .containsExactly("recorded", "corrected", "removed");
        // PHI never appears anywhere in the rendered envelopes (the patient's own phone/name/allergy substance)
        String all = inTenantTx(t, () -> jdbc.queryForObject("SELECT string_agg(envelope::text, ' ') FROM outbox_cloudevents WHERE tenant_id = ?", String.class, t));
        assertThat(all).doesNotContain("Latex").doesNotContain("+91").doesNotContain("Qa ").doesNotContain("Paracetamol");
    }

    private java.time.ZoneId zone(UUID tenantId) {
        return clinicClock.zone(tenantId);
    }

    private LocalDate clinicClockToday(UUID tenantId) {
        return clinicClock.today(tenantId);
    }

    // ---- AC4: one NOTIFY per transaction ----

    @Test
    void aTransactionPublishingFiveEventsNotifiesOutboxOnceAndARollbackNotifiesNever() throws Exception {
        Env e = env();
        UUID t = e.tenant().id();
        try (Connection listener = superuserConnection(); Statement s = listener.createStatement()) {
            s.execute("LISTEN outbox");
            TransactionTemplate tx = new TransactionTemplate(txManager);
            int committedPid = tx.execute(st -> {
                for (int i = 0; i < 5; i++) {
                    UUID id = UUID.randomUUID();
                    publisher.publish(t, DomainEventType.ROLE_CHANGED, id, Map.of("roleId", id, "status", "updated"));
                }
                return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            });
            int rolledBackPid = tx.execute(st -> {
                UUID id = UUID.randomUUID();
                publisher.publish(t, DomainEventType.ROLE_CHANGED, id, Map.of("roleId", id, "status", "updated"));
                st.setRollbackOnly();
                return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            });
            List<PGNotification> got = new ArrayList<>();
            for (int i = 0; i < 6; i++) { // up to 3 s; other tests' notifications are told apart by sender pid
                PGNotification[] n = listener.unwrap(PGConnection.class).getNotifications(500);
                if (n != null) got.addAll(Arrays.asList(n));
            }
            // pooled connections can be the same backend for both transactions, so count by pid AND by delivered batches
            List<PGNotification> fromCommitted = got.stream().filter(n -> n.getPID() == committedPid && "outbox".equals(n.getName())).toList();
            if (committedPid == rolledBackPid) {
                assertThat(fromCommitted).as("one for the committed tx, none for the rolled-back one").hasSize(1);
            } else {
                assertThat(fromCommitted).hasSize(1);
                assertThat(got).noneMatch(n -> n.getPID() == rolledBackPid);
            }
        }
        assertThat(envelopes(t, "AND envelope->>'type' = 'iam.role.changed.v1'")).hasSize(5);
    }

    // ---- AC5: transactional outbox ----

    @Test
    void aRolledBackBusinessTransactionLeavesNoEvent() {
        Env e = env();
        UUID t = e.tenant().id();
        try {
            new TransactionTemplate(txManager).executeWithoutResult(st -> {
                UUID id = UUID.randomUUID();
                publisher.publish(t, DomainEventType.STAFF_CHANGED, id, Map.of("staffId", id, "status", "updated"));
                throw new IllegalStateException("business write failed after publishing");
            });
        } catch (IllegalStateException expected) {
            // rolled back
        }
        assertThat(envelopes(t, "")).isEmpty();
        // and over HTTP: a refused check-in (unknown doctor) publishes nothing
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(e.token(), Map.of(
                "patientId", patient(e.token()), "doctorId", UUID.randomUUID().toString())), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(envelopes(t, "")).isEmpty();
    }

    // ---- tenancy, dispatcher coverage ----

    @Test
    void anotherTenantSeesNoneOfTheEnvelopes() {
        Env a = env();
        Env b = env();
        checkIn(a);
        assertThat(envelopes(a.tenant().id(), "")).isNotEmpty();
        Integer leaked = inTenantTx(b.tenant().id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ?", Integer.class, a.tenant().id()));
        assertThat(leaked).isZero();
    }

    @Test
    void everyCatalogueTypeHasExactlyOneOutboxHandlerSoTheDispatcherNeverRetriesForever() {
        Map<String, Long> byType = handlers.stream().collect(Collectors.groupingBy(OutboxEventHandler::eventType, Collectors.counting()));
        for (DomainEventType t : DomainEventType.values()) {
            assertThat(byType.get(t.type())).as(t.type()).isEqualTo(1L);
        }
    }
}
