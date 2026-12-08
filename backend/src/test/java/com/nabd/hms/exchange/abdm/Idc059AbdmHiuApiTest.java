package com.nabd.hms.exchange.abdm;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.identity.api.AbdmHiuGateway;
import com.nabd.hms.identity.api.HealthIds;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * IDC-059: the HIU flow against a real Postgres: the doctor's consent request, the gateway's callbacks (on-init, notify, on-fetch, on-request), the encrypted data
 * push (Fidelius round trip), the read-only viewer, revocation and erasure, the ABDM switch and tenant isolation. The gateway stands in; the tenant plane, the sealed
 * key and the encryption are real. TEST DATA: all synthetic.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Idc059AbdmHiuApiTest extends ApiTestBase {

    private static final JdbcTemplate SU = new JdbcTemplate(superuserDataSource());
    private static final JsonMapper JSON = new JsonMapper();
    private static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() * 1000);
    private static final String ABHA = "test.patient59@sbx";

    @Autowired HiuStore repo;
    @Autowired TenantScope scope;
    @Autowired AuditService audit;
    @Autowired ActorDirectory actors;
    @Autowired ClinicClock clock;
    @Autowired FieldCipher cipher;

    private AbdmHiuGateway gateway;
    private HealthIds healthIds;
    private AbdmHiuService service;
    private AbdmHiuJob job;
    private UUID tenant, doctor, reception, patient;
    private boolean enabled;

    private Connection su() throws SQLException {
        Connection c = superuserConnection();
        try (Statement s = c.createStatement()) {
            s.execute("SET session_replication_role = replica");
        }
        return c;
    }

    private static void ins(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i] instanceof Instant t ? Timestamp.from(t) : args[i]);
            }
            p.executeUpdate();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        SeededTenant t = seedTenant();
        tenant = t.id();
        doctor = UUID.randomUUID();
        reception = UUID.randomUUID();
        patient = UUID.randomUUID();
        UUID role = seedFullAccessRole(tenant);
        try (Connection c = su()) {
            for (UUID s : List.of(doctor, reception)) {
                ins(c, "INSERT INTO staff (id, tenant_id, role_id, email, name, status, is_clinician) VALUES (?, ?, ?, ?, ?, 'active', ?)", s, tenant, role, "idc059-" + s + "@a.com",
                        s.equals(doctor) ? "Dr Test Requester" : "Test Staff", s.equals(doctor));
            }
            ins(c, "INSERT INTO patients (id, tenant_id, name, phone, dob, gender, address, change_seq) VALUES (?, ?, 'Test Patient Fiftynine', '+919800059059', '1990-05-05', 'female', 'Test Street 59', ?)",
                    patient, tenant, SEQ.incrementAndGet());
        }
        gateway = mock(AbdmHiuGateway.class);
        healthIds = mock(HealthIds.class);
        enabled = true;
        when(healthIds.abdmEnabled()).thenAnswer(i -> enabled);
        when(healthIds.facilityHfrId()).thenReturn(java.util.Optional.of("HFR-59"));
        when(healthIds.ofPatient(patient)).thenReturn(new HealthIds.PatientIds(null, ABHA));
        service = new AbdmHiuService(repo, gateway, healthIds, scope, tenantContext, clock, audit, actors, cipher, Duration.ofHours(24), Duration.ofHours(2), 3);
        job = new AbdmHiuJob(jdbc, service);
    }

    // ------------------------------------------------------------------ helpers

    private UUID raise() {
        Instant now = Instant.now();
        return inTenantTx(tenant, () -> service.create(doctor, new AbdmHiuService.CreateCmd(patient, "CAREMGT", List.of("Prescription", "DiagnosticReport"),
                now.minus(365, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS), now.plus(30, ChronoUnit.DAYS))));
    }

    private HiuStore.Row row(UUID id) {
        return inTenantTx(tenant, () -> repo.find(id, false)).orElseThrow();
    }

    private String ts(Instant i) {
        return i.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /** Drives the request to REQUESTED with a consent request id, and returns its row. */
    private HiuStore.Row requested(UUID id, String consentRequestId) {
        service.startSend(tenant, id);
        ArgumentCaptor<UUID> req = ArgumentCaptor.forClass(UUID.class);
        verify(gateway, org.mockito.Mockito.atLeastOnce()).requestConsent(req.capture(), eq("HFR-59"), eq(ABHA), eq("Dr Test Requester"), eq("CAREMGT"), anyList(), any(), any(), any());
        assertThat(row(id).status()).isEqualTo("REQUESTED");
        service.onInit(Map.of("response", Map.of("requestId", req.getAllValues().get(req.getAllValues().size() - 1).toString()), "consentRequest", Map.of("id", consentRequestId)));
        assertThat(row(id).consentRequestId()).isEqualTo(consentRequestId);
        return row(id);
    }

    private UUID pendingOf(UUID id) {
        return row(id).pendingRequestId();
    }

    private Map<String, Object> fetchBody(UUID pending, String consentId, Instant from, Instant to, Instant erase, String mode) {
        return Map.of("response", Map.of("requestId", pending.toString()), "consent", Map.of("status", "GRANTED", "consentDetail", Map.of("consentId", consentId,
                "permission", Map.of("accessMode", mode, "dateRange", Map.of("from", ts(from), "to", ts(to)), "dataEraseAt", ts(erase)))));
    }

    /** CR-1 granted, fetched and data requested: returns the id; the data request's key material is in the row. */
    private UUID awaitingData(String tx) {
        UUID id = raise();
        requested(id, "CR-" + tx);
        service.onNotify(UUID.randomUUID().toString(), Map.of("notification", Map.of("consentRequestId", "CR-" + tx, "status", "GRANTED", "consentArtefacts", List.of(Map.of("id", "ART-" + tx)))));
        assertThat(row(id).status()).isEqualTo("GRANTED");
        verify(gateway, timeout(2000)).fetchConsent(any(), eq("ART-" + tx));
        Instant now = Instant.now();
        service.onFetch(fetchBody(pendingOf(id), "ART-" + tx, now.minus(400, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS), now.plus(10, ChronoUnit.DAYS), "VIEW"));
        HiuStore.Row f = row(id);
        assertThat(f.status()).isEqualTo("FETCHED");
        verify(gateway, timeout(2000)).requestHealthInformation(any(), eq("ART-" + tx), any(), any(), anyString(), anyString(), any());
        service.onRequest(Map.of("response", Map.of("requestId", pendingOf(id).toString()), "hiRequest", Map.of("transactionId", tx, "sessionStatus", "ACKNOWLEDGED")));
        assertThat(row(id).status()).isEqualTo("DATA_REQUESTED");
        return id;
    }

    private static String bundle(boolean withRx) {
        List<Map<String, Object>> entries = new ArrayList<>();
        entries.add(Map.of("resource", Map.of("resourceType", "Patient", "name", List.of(Map.of("text", "Synthetic Person")))));
        if (withRx) {
            entries.add(Map.of("resource", Map.of("resourceType", "MedicationRequest", "authoredOn", "2026-03-10T09:00:00+05:30",
                    "medicationCodeableConcept", Map.of("text", "Testmed Outside 10mg"))));
        }
        entries.add(Map.of("resource", Map.of("resourceType", "DiagnosticReport", "effectiveDateTime", "2026-02-01", "code", Map.of("text", "Synthetic panel"))));
        return JSON.writeValueAsString(Map.of("resourceType", "Bundle", "type", "collection", "entry", entries));
    }

    /** What a HIP pushes: encrypted to the key the clinic sent. */
    private Map<String, Object> push(UUID id, String tx, String bundleJson, boolean badChecksum) throws Exception {
        HiuStore.Row r = row(id);
        FideliusCrypto hip = new FideliusCrypto(r.publicKey(), r.nonce());
        byte[] plain = bundleJson.getBytes(StandardCharsets.UTF_8);
        FideliusCrypto.Encrypted e = hip.encrypt(plain);
        String sum = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(plain));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("content", e.content());
        entry.put("media", "application/fhir+json");
        entry.put("checksum", badChecksum ? "0".repeat(32) : sum);
        entry.put("careContextReference", "ctx-1");
        return Map.of("pageNumber", 0, "pageCount", 1, "transactionId", tx, "entries", List.of(entry),
                "keyMaterial", Map.of("cryptoAlg", "ECDH", "curve", "Curve25519", "dhPublicKey", Map.of("keyValue", e.senderPublicKey()), "nonce", e.senderNonce()));
    }

    // ------------------------------------------------------------------ the flow

    @Test
    void doctorRequestsThePatientGrantsDataArrivesAndIsReadOnlyTaggedAbdm() throws Exception {
        UUID id = awaitingData("TX-1");
        HiuStore.Row waiting = row(id);
        assertThat(waiting.privateKey()).isNotNull();
        assertThat(new String(waiting.privateKey(), StandardCharsets.ISO_8859_1)).doesNotContain("PRIVATE"); // sealed, not a PEM
        assertThat(waiting.grantedFrom()).isNotNull();

        service.receive(push(id, "TX-1", bundle(true), false));

        HiuStore.Row done = row(id);
        assertThat(done.status()).isEqualTo("RECEIVED");
        assertThat(done.privateKey()).isNull(); // the one-time key is gone
        AbdmHiuService.Viewed v = inTenantTx(tenant, () -> service.view(id, doctor));
        assertThat(v.items()).extracting(HiuStore.Item::resourceType).containsExactlyInAnyOrder("MedicationRequest", "DiagnosticReport"); // Patient is left out
        assertThat(v.items()).extracting(HiuStore.Item::title).contains("Testmed Outside 10mg", "Synthetic panel");
        assertThat(v.items()).allSatisfy(i -> assertThat(i.eraseAt()).isEqualTo(done.eraseAt()));
        assertThat(SU.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'exchange.abdm.hiu_viewed' AND entity_id = ?", Long.class, tenant, id)).isEqualTo(1);
        assertThat(SU.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'exchange.abdm.hiu_received' AND entity_id = ?", Long.class, tenant, id)).isEqualTo(1);
        // the notification was acknowledged to the gateway
        verify(gateway, timeout(2000)).acknowledgeConsentNotification(anyString(), eq("CR-TX-1"), eq(List.of("ART-TX-1")));
    }

    @Test
    void aSecondOrReplayedPushChangesNothing() throws Exception {
        UUID id = awaitingData("TX-2");
        Map<String, Object> first = push(id, "TX-2", bundle(true), false);
        service.receive(first);
        long n = SU.queryForObject("SELECT count(*) FROM abdm_hiu_records WHERE request_id = ?", Long.class, id);
        assertThat(n).isEqualTo(2);
        service.receive(first);
        service.receive(Map.of("transactionId", "TX-2", "pageCount", 1, "entries", List.of(), "keyMaterial", Map.of()));
        assertThat(SU.queryForObject("SELECT count(*) FROM abdm_hiu_records WHERE request_id = ?", Long.class, id)).isEqualTo(n);
        assertThat(row(id).status()).isEqualTo("RECEIVED");
    }

    @Test
    void aTamperedChecksumOrGarbageIsRefusedAndStoresNothing() throws Exception {
        UUID id = awaitingData("TX-3");
        assertThatThrownBy(() -> service.receive(push(id, "TX-3", bundle(true), true))).isInstanceOf(ApiException.class).hasMessageContaining("");
        Map<String, Object> garbage = new LinkedHashMap<>(push(id, "TX-3", bundle(true), false));
        List<Map<String, Object>> entries = new ArrayList<>((List<Map<String, Object>>) garbage.get("entries"));
        Map<String, Object> e0 = new LinkedHashMap<>(entries.get(0));
        e0.put("content", Base64.getEncoder().encodeToString("not the ciphertext".getBytes(StandardCharsets.UTF_8)));
        garbage.put("entries", List.of(e0));
        assertThatThrownBy(() -> service.receive(garbage)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.receive(push(id, "TX-3", "{\"resourceType\":\"Observation\"}", false))).isInstanceOf(ApiException.class); // not a Bundle
        assertThat(row(id).status()).isEqualTo("DATA_REQUESTED");
        assertThat(SU.queryForObject("SELECT count(*) FROM abdm_hiu_records WHERE request_id = ?", Long.class, id)).isZero();
        service.receive(push(id, "TX-3", bundle(false), false)); // the genuine push still goes through
        assertThat(row(id).status()).isEqualTo("RECEIVED");
    }

    @Test
    void aPushForAnUnknownTransactionIsDropped() throws Exception {
        UUID id = awaitingData("TX-4");
        Map<String, Object> p = push(id, "TX-4", bundle(true), false);
        service.receive(new LinkedHashMap<>(p) {{ put("transactionId", "TX-NOPE"); }});
        assertThat(row(id).status()).isEqualTo("DATA_REQUESTED");
    }

    @Test
    void theGrantCanOnlyNarrowAndErasureFollowsTheConsent() throws Exception {
        UUID id = raise();
        requested(id, "CR-5");
        service.onNotify(null, Map.of("notification", Map.of("consentRequestId", "CR-5", "status", "GRANTED", "consentArtefacts", List.of(Map.of("id", "ART-5")))));
        Instant now = Instant.now();
        HiuStore.Row asked = row(id);
        // a grant that is wider than the request and wants the data kept for ever: the range is clamped, the copy is capped at the clinic's view retention
        service.onFetch(fetchBody(pendingOf(id), "ART-5", now.minus(900, ChronoUnit.DAYS), now.plus(5, ChronoUnit.DAYS), now.plus(900, ChronoUnit.DAYS), "VIEW"));
        HiuStore.Row f = row(id);
        assertThat(f.grantedFrom()).isEqualTo(asked.from());
        assertThat(f.grantedTo()).isEqualTo(asked.to());
        assertThat(f.eraseAt()).isBefore(now.plus(25, ChronoUnit.HOURS));
    }

    @Test
    void aStoreModeGrantOrAnotherArtefactEndsTheRequest() {
        UUID a = raise();
        requested(a, "CR-6A");
        service.onNotify(null, Map.of("notification", Map.of("consentRequestId", "CR-6A", "status", "GRANTED", "consentArtefacts", List.of(Map.of("id", "ART-6A")))));
        Instant now = Instant.now();
        service.onFetch(fetchBody(pendingOf(a), "ART-6A", now.minus(30, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS), now.plus(5, ChronoUnit.DAYS), "STORE"));
        assertThat(row(a).status()).isEqualTo("FAILED");
        assertThat(row(a).failureCode()).isEqualTo("consent-window");
    }

    @Test
    void erasureDeletesTheCopiesWhenTheirTimeComesAndRevocationDeletesThemAtOnce() throws Exception {
        UUID a = awaitingData("TX-7A");
        service.receive(push(a, "TX-7A", bundle(true), false));
        assertThat(SU.queryForObject("SELECT count(*) FROM abdm_hiu_records WHERE request_id = ?", Long.class, a)).isEqualTo(2);
        SU.update("UPDATE abdm_hiu_records SET erase_at = now() - interval '1 minute' WHERE request_id = ?", a);
        // the viewer already hides what is due, before the job has run
        assertThat(inTenantTx(tenant, () -> service.view(a, doctor)).items()).isEmpty();
        job.runOnce();
        assertThat(SU.queryForObject("SELECT count(*) FROM abdm_hiu_records WHERE request_id = ?", Long.class, a)).isZero();
        assertThat(row(a).recordsErasedAt()).isNotNull();
        assertThat(SU.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'exchange.abdm.hiu_erased' AND entity_id = ?", Long.class, tenant, a)).isEqualTo(1);

        UUID b = awaitingData("TX-7B");
        service.receive(push(b, "TX-7B", bundle(true), false));
        service.onNotify(null, Map.of("notification", Map.of("consentRequestId", "CR-TX-7B", "status", "REVOKED")));
        assertThat(row(b).status()).isEqualTo("REVOKED");
        assertThat(SU.queryForObject("SELECT count(*) FROM abdm_hiu_records WHERE request_id = ?", Long.class, b)).isZero();
    }

    @Test
    void deniedAndExpiredAreTracked() {
        UUID a = raise();
        requested(a, "CR-8A");
        service.onNotify(null, Map.of("notification", Map.of("consentRequestId", "CR-8A", "status", "DENIED")));
        assertThat(row(a).status()).isEqualTo("DENIED");
        UUID b = raise();
        SU.update("UPDATE abdm_hiu_requests SET expiry = now() - interval '1 minute' WHERE id = ?", b);
        job.runOnce();
        assertThat(row(b).status()).isEqualTo("EXPIRED");
    }

    // ------------------------------------------------------------------ the gates

    @Test
    void theRequestIsGatedOnAbdmOnAFacilityIdAnAbhaAddressAndADoctor() {
        Instant now = Instant.now();
        AbdmHiuService.CreateCmd cmd = new AbdmHiuService.CreateCmd(patient, "CAREMGT", List.of("Prescription"), now.minus(30, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS), now.plus(5, ChronoUnit.DAYS));
        enabled = false;
        assertThatThrownBy(() -> inTenantTx(tenant, () -> service.create(doctor, cmd))).isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).status().value()).isEqualTo(409);
        enabled = true;
        assertThatThrownBy(() -> inTenantTx(tenant, () -> service.create(reception, cmd))).isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).status().value()).isEqualTo(403);
        when(healthIds.ofPatient(patient)).thenReturn(new HealthIds.PatientIds(null, null));
        assertThatThrownBy(() -> inTenantTx(tenant, () -> service.create(doctor, cmd))).isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).status().value()).isEqualTo(422);
        when(healthIds.ofPatient(patient)).thenReturn(new HealthIds.PatientIds(null, ABHA));
        AbdmHiuService.CreateCmd future = new AbdmHiuService.CreateCmd(patient, "CAREMGT", List.of("Prescription"), now.minus(30, ChronoUnit.DAYS), now.plus(1, ChronoUnit.DAYS), now.plus(5, ChronoUnit.DAYS));
        assertThatThrownBy(() -> inTenantTx(tenant, () -> service.create(doctor, future))).isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).status().value()).isEqualTo(400);
        AbdmHiuService.CreateCmd badType = new AbdmHiuService.CreateCmd(patient, "CAREMGT", List.of("Everything"), now.minus(30, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS), now.plus(5, ChronoUnit.DAYS));
        assertThatThrownBy(() -> inTenantTx(tenant, () -> service.create(doctor, badType))).isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).status().value()).isEqualTo(400);
        assertThat(SU.queryForObject("SELECT count(*) FROM abdm_hiu_requests WHERE tenant_id = ?", Long.class, tenant)).isZero();
    }

    @Test
    void whenAbdmIsSwitchedOffNothingIsSentAndCallbacksAreDropped() throws Exception {
        UUID id = awaitingData("TX-9");
        enabled = false;
        service.receive(push(id, "TX-9", bundle(true), false));
        assertThat(row(id).status()).isEqualTo("DATA_REQUESTED");
        enabled = true;
        UUID queued = raise();
        enabled = false;
        job.runOnce();
        verify(gateway, org.mockito.Mockito.times(1)).requestConsent(any(), anyString(), anyString(), anyString(), anyString(), anyList(), any(), any(), any()); // only the earlier request's
        assertThat(row(queued).status()).isEqualTo("QUEUED");
        assertThat(row(queued).attempts()).isZero();
    }

    @Test
    void aFailedSendIsRetriedByTheJobAndGivesUp() {
        UUID id = raise();
        org.mockito.Mockito.doThrow(new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "abdm-unavailable", "x", "y")).when(gateway)
                .requestConsent(any(), anyString(), anyString(), anyString(), anyString(), anyList(), any(), any(), any());
        service.startSend(tenant, id);
        assertThat(row(id).status()).isEqualTo("QUEUED");
        assertThat(row(id).attempts()).isEqualTo(1);
        service.startSend(tenant, id); // not due yet: no second attempt
        assertThat(row(id).attempts()).isEqualTo(1);
        for (int i = 0; i < 3; i++) {
            SU.update("UPDATE abdm_hiu_requests SET next_attempt_at = now() - interval '1 second' WHERE id = ?", id);
            job.runOnce();
        }
        assertThat(row(id).status()).isEqualTo("FAILED");
        assertThat(row(id).failureCode()).isEqualTo("send-failed");
    }

    // ------------------------------------------------------------------ tenancy

    @Test
    void anotherClinicNeitherSeesNorResolvesTheRequest() throws Exception {
        UUID id = awaitingData("TX-10");
        service.receive(push(id, "TX-10", bundle(true), false));
        SeededTenant other = seedTenant();
        assertThatThrownBy(() -> inTenantTx(other.id(), () -> service.get(id))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> inTenantTx(other.id(), () -> service.view(id, doctor))).isInstanceOf(ApiException.class);
        assertThat(inTenantTx(other.id(), () -> repo.list(null, 10))).isEmpty();
        assertThat(inTenantTx(other.id(), () -> repo.items(id, Instant.now().minus(1, ChronoUnit.DAYS)))).isEmpty();
        // the definer resolves the owner clinic only
        assertThat(repo.tenantFor("transaction", "TX-10")).contains(tenant);
        assertThat(repo.tenantFor("request", "not-a-uuid")).isEmpty();
        assertThat(repo.tenantFor("other", "TX-10")).isEmpty();
    }
}
