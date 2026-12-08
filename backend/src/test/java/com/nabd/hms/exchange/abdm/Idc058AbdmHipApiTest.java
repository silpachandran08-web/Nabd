package com.nabd.hms.exchange.abdm;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.consent.api.ConsentArtefacts;
import com.nabd.hms.consent.internal.ConsentMigrateMain;
import com.nabd.hms.exchange.api.ConsentBundles;
import com.nabd.hms.exchange.reader.ClinicalRecordReader;
import com.nabd.hms.exchange.reader.ExchangeReaderDb;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.identity.api.AbdmHipGateway;
import com.nabd.hms.identity.api.AbdmTenants;
import com.nabd.hms.identity.api.HealthIds;
import com.nabd.hms.identity.api.PersonPatients;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * IDC-058: the HIP flow against a real Postgres with the real consent plane (own roles and Flyway, as Idc040) and the real nabd_exchange_reader role (as
 * Idc044): ABDM consent notification to a mirrored artefact, health-information request, doctor release, custodian bundle, Fidelius push, transfer
 * notification, revocation and escalation. The ABDM gateway, the HIU, the ABHA lookup and the identity plane are stood in; the consent plane, the
 * tenant plane, the custodian adapter and the encryption are real. TEST DATA: all synthetic.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Idc058AbdmHipApiTest extends ApiTestBase {

    private static final String OWNER_PW = "t_" + UUID.randomUUID();
    private static final String RUNTIME_PW = "t_" + UUID.randomUUID();
    private static final String READER_PW = "t_" + UUID.randomUUID();
    private static final JdbcTemplate SU = new JdbcTemplate(superuserDataSource());
    private static final JsonMapper JSON = new JsonMapper();
    private static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() * 1000);
    private static final String ABHA = "test.patient58@sbx";

    static {
        try {
            SU.execute(Files.readString(Path.of("../infra/db/bootstrap-consent-roles.sql")).replace(":'consent_owner_pw'", "'" + OWNER_PW + "'").replace(":'exchange_pw'", "'" + RUNTIME_PW + "'"));
            ConsentMigrateMain.migrate(superuserDataSource().getUrl(), "nabd_consent_owner", OWNER_PW, "filesystem:../db/consent/migrations");
            SU.execute(Files.readString(Path.of("../infra/db/bootstrap-exchange-reader-role.sql")).replace(":'exchange_reader_pw'", "'" + READER_PW + "'"));
            SU.execute(Files.readString(Path.of("../db/migrations/V5340__idc044_exchange_reader_grants.sql")));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void planes(DynamicPropertyRegistry r) {
        r.add("app.consent.db.url", () -> superuserDataSource().getUrl());
        r.add("app.consent.db.user", () -> "nabd_exchange");
        r.add("app.consent.db.password", () -> RUNTIME_PW);
        r.add("app.consent.db.pool-size", () -> "12");
        r.add("app.exchange.reader.url", () -> superuserDataSource().getUrl());
        r.add("app.exchange.reader.user", () -> "nabd_exchange_reader");
        r.add("app.exchange.reader.password", () -> READER_PW);
    }

    @AfterAll
    static void cleanUp() {
        SU.execute("DROP OWNED BY nabd_exchange_reader CASCADE");
        SU.execute("DROP ROLE nabd_exchange_reader");
        SU.execute("DROP OWNED BY nabd_exchange CASCADE");
        SU.execute("DROP OWNED BY nabd_consent_owner CASCADE");
        SU.execute("DROP ROLE nabd_consent_owner");
        SU.execute("DROP ROLE nabd_exchange");
    }

    @Autowired ConsentArtefacts consent;
    @Autowired ObjectProvider<ExchangeReaderDb> readerDb;
    @Autowired ClinicalRecordReader reader;
    @Autowired ClinicClock clock;
    @Autowired HiRequests repo;
    @Autowired TenantScope scope;
    @Autowired TenantContext tenantContext;
    @Autowired AuditService audit;
    @Autowired ActorDirectory actors;
    @Autowired com.nabd.hms.queue.api.VisitEncounters visits;

    private AbdmTenants tenants;
    private HealthIds healthIds;
    private AbdmHipGateway gateway;
    private HiuDataPush push;
    private AbdmHipService service;
    private World w;
    private KeyPair hiu;
    private byte[] hiuNonce;

    private record World(UUID tenant, UUID person, UUID patient, UUID doctor, UUID reception, UUID officer, UUID encounterMar, UUID encounterSep) {
    }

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
                Object a = args[i];
                if (a instanceof Instant t) p.setTimestamp(i + 1, Timestamp.from(t));
                else if (a instanceof String[] arr) p.setArray(i + 1, c.createArrayOf("text", arr));
                else p.setObject(i + 1, a);
            }
            p.executeUpdate();
        }
    }

    /** One clinic: a doctor (clinician), a receptionist and an owner (neither), one patient with a March visit (note, Rx, vitals) and a September visit (Rx). */
    private World seed() throws SQLException {
        SeededTenant t = seedTenant();
        UUID doctor = UUID.randomUUID(), reception = UUID.randomUUID(), officer = UUID.randomUUID(), patient = UUID.randomUUID();
        UUID visitMar = UUID.randomUUID(), visitSep = UUID.randomUUID(), encSep = UUID.randomUUID();
        Instant mar = Instant.parse("2026-03-10T09:00:00Z"), sep = Instant.parse("2026-09-10T09:00:00Z");
        UUID role = seedFullAccessRole(t.id()); // the actor directory joins the role
        try (Connection c = su()) {
            for (UUID s : List.of(doctor, reception, officer)) {
                ins(c, "INSERT INTO staff (id, tenant_id, role_id, email, name, status, is_clinician) VALUES (?, ?, ?, ?, ?, 'active', ?)", s, t.id(), role, "idc058-" + s + "@a.com",
                        s.equals(doctor) ? "Dr Test Releaser" : "Test Staff", s.equals(doctor));
            }
            ins(c, "INSERT INTO patients (id, tenant_id, name, phone, dob, gender, address, change_seq) VALUES (?, ?, 'Test Patient Fiftyeight', '+919800058058', '1990-05-05', 'female', 'Test Street 58', ?)",
                    patient, t.id(), SEQ.incrementAndGet());
            ins(c, "INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, queue_date, token_number, status, change_seq, department_id, encounter_id, current_stage) VALUES (?, ?, ?, ?, '2026-03-10', 1, 'completed', ?, ?, ?, 'COMPLETED')",
                    visitMar, t.id(), patient, doctor, SEQ.incrementAndGet(), UUID.randomUUID(), visitMar);
            ins(c, "INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, queue_date, token_number, status, encounter_id, change_seq, department_id, current_stage) VALUES (?, ?, ?, ?, '2026-09-10', 2, 'completed', ?, ?, ?, 'COMPLETED')",
                    visitSep, t.id(), patient, doctor, encSep, SEQ.incrementAndGet(), UUID.randomUUID());
            ins(c, "INSERT INTO clinical_notes (tenant_id, queue_entry_id, patient_id, doctor_id, subjective, assessment, status, signed_at, sensitivity) VALUES (?,?,?,?, 'cough', 'URTI', 'signed', ?, ?)",
                    t.id(), visitMar, patient, doctor, mar, new String[0]);
            UUID rx = UUID.randomUUID(), rx2 = UUID.randomUUID();
            ins(c, "INSERT INTO prescriptions (id, tenant_id, queue_entry_id, patient_id, doctor_id, status, signed_at, sensitivity, change_seq, signed_by) VALUES (?,?,?,?,?, 'signed', ?, ?, ?, ?)", rx, t.id(), visitMar, patient, doctor, mar, new String[0], SEQ.incrementAndGet(), doctor);
            ins(c, "INSERT INTO prescription_items (tenant_id, prescription_id, drug_name, dosage, display_order) VALUES (?,?, 'Testmed March', '1 tab', 1)", t.id(), rx);
            ins(c, "INSERT INTO prescriptions (id, tenant_id, queue_entry_id, patient_id, doctor_id, status, signed_at, sensitivity, change_seq, signed_by) VALUES (?,?,?,?,?, 'signed', ?, ?, ?, ?)", rx2, t.id(), visitSep, patient, doctor, sep, new String[0], SEQ.incrementAndGet(), doctor);
            ins(c, "INSERT INTO prescription_items (tenant_id, prescription_id, drug_name, dosage, display_order) VALUES (?,?, 'Testmed September', '1 tab', 1)", t.id(), rx2);
            ins(c, "INSERT INTO vitals (tenant_id, queue_entry_id, patient_id, recorded_by, recorded_at, pulse_bpm, change_seq) VALUES (?,?,?,?,?, 72, ?)", t.id(), visitMar, patient, doctor, mar, SEQ.incrementAndGet());
        }
        return new World(t.id(), UUID.randomUUID(), patient, doctor, reception, officer, visitMar, encSep);
    }

    @BeforeEach
    void setUp() throws Exception {
        w = seed();
        tenants = mock(AbdmTenants.class);
        healthIds = mock(HealthIds.class);
        gateway = mock(AbdmHipGateway.class);
        push = mock(HiuDataPush.class);
        when(tenants.tenantForHip("HIP-58")).thenReturn(Optional.of(w.tenant()));
        when(healthIds.patientByAbhaAddress(ABHA)).thenReturn(Optional.of(w.patient()));
        when(healthIds.facilityHfrId()).thenReturn(Optional.of("HIP-58"));
        when(push.acceptable(anyString())).thenReturn(true);
        PersonPatients people = new PersonPatients() {
            @Override
            public Optional<UUID> patientAt(String region, UUID personId, UUID tenantId) {
                return personId.equals(w.person()) && tenantId.equals(w.tenant()) ? Optional.of(w.patient()) : Optional.empty();
            }

            @Override
            public Optional<UUID> personOf(String region, UUID tenantId, UUID patientId) {
                return patientId.equals(w.patient()) && tenantId.equals(w.tenant()) ? Optional.of(w.person()) : Optional.empty();
            }
        };
        ConsentBundles bundles = com.nabd.hms.exchange.ConsentBundlesTestFactory.create(consent, people, readerDb, reader, clock);
        service = new AbdmHipService(tenants, consent, bundles, healthIds, people, gateway, push, repo, scope, tenantContext, clock, audit, actors, visits, Duration.ofMinutes(15), Duration.ofMinutes(5));
        hiu = KeyPairGenerator.getInstance("X25519").generateKeyPair();
        hiuNonce = new byte[32];
        new java.security.SecureRandom().nextBytes(hiuNonce);
    }

    // ------------------------------------------------------------------ builders

    private static String iso(Instant i) {
        return i.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private Map<String, Object> notify(String consentId, String status, List<String> hiTypes, String from, String to, Instant erase, List<UUID> contexts) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("consentId", consentId);
        detail.put("purpose", Map.of("code", "CAREMGT"));
        detail.put("patient", Map.of("id", ABHA));
        detail.put("hip", Map.of("id", "HIP-58"));
        detail.put("hiu", Map.of("id", "HIU-1"));
        detail.put("hiTypes", hiTypes);
        detail.put("permission", Map.of("accessMode", "VIEW", "dateRange", Map.of("from", from, "to", to), "dataEraseAt", iso(erase)));
        detail.put("careContexts", contexts.stream().map(c -> Map.of("patientReference", "p", "careContextReference", c.toString())).toList());
        return Map.of("notification", Map.of("consentId", consentId, "status", status, "consentDetail", detail));
    }

    private Map<String, Object> grant(String consentId) {
        return notify(consentId, "GRANTED", List.of("Prescription"), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", Instant.now().plus(90, ChronoUnit.DAYS), List.of(w.encounterMar()));
    }

    private Map<String, Object> hiRequest(String tx, String consentId, String from, String to, Instant keyExpiry) {
        return Map.of("transactionId", tx, "hiRequest", Map.of("consent", Map.of("id", consentId), "dateRange", Map.of("from", from, "to", to),
                "dataPushUrl", "https://hiu.example.org/push", "keyMaterial", Map.of("cryptoAlg", "ECDH", "curve", "Curve25519",
                        "dhPublicKey", Map.of("expiry", iso(keyExpiry), "parameters", "Curve25519/32byte random key", "keyValue", Base64.getEncoder().encodeToString(FideliusCrypto.rawPublic(hiu))),
                        "nonce", Base64.getEncoder().encodeToString(hiuNonce))));
    }

    private Map<String, Object> hiRequest(String tx, String consentId) {
        return hiRequest(tx, consentId, "2026-02-01T00:00:00Z", "2026-04-01T00:00:00Z", Instant.now().plus(1, ChronoUnit.DAYS));
    }

    private String artefactStatus(String consentId) {
        return SU.queryForObject("SELECT status FROM consent.consent_artefacts WHERE source = 'ABDM' AND external_ref = ?", String.class, consentId);
    }

    private long artefacts(String consentId) {
        return SU.queryForObject("SELECT count(*) FROM consent.consent_artefacts WHERE source = 'ABDM' AND external_ref = ?", Long.class, consentId);
    }

    private HiRequests.Row row(String tx) {
        return inTenantTx(w.tenant(), () -> repo.byTransaction(tx)).orElse(null);
    }

    private long mirroredEvents(String consentId) {
        return inTenantTx(w.tenant(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'consent.artefact.mirrored.v1' AND envelope->'data'->>'externalRef' = ?",
                Long.class, w.tenant(), consentId));
    }

    private String granted(String id) {
        service.consentNotify("HIP-58", "req-" + id, grant(id));
        return id;
    }

    private ApiException problem(Runnable r) {
        try {
            r.run();
        } catch (ApiException e) {
            return e;
        }
        throw new AssertionError("expected an ApiException");
    }

    private HiRequests.Row release(String tx, UUID by, boolean officer) {
        UUID id = row(tx).id();
        return inTenantTx(w.tenant(), () -> service.release(id, by, officer)).row();
    }

    // ------------------------------------------------------------------ AC1: the consent notification is mirrored

    @Test
    void ac1_aGrantedConsentIsMirroredAsAPatientApprovedArtefactWithItsExternalRef() {
        String id = "consent-" + UUID.randomUUID();
        service.consentNotify("HIP-58", "req-1", grant(id));

        assertThat(artefactStatus(id)).isEqualTo("PATIENT_APPROVED");
        Map<String, Object> a = SU.queryForMap("SELECT source, external_ref, categories::text AS categories, region, person_id, providing_tenant_id, external_scope::text AS scope FROM consent.consent_artefacts WHERE external_ref = ?", id);
        assertThat(a.get("source")).isEqualTo("ABDM");
        assertThat(a.get("categories")).isEqualTo("{prescriptions}"); // Prescription is exactly the prescriptions category: nothing else
        assertThat(a.get("person_id")).isEqualTo(w.person());
        assertThat(a.get("providing_tenant_id")).isEqualTo(w.tenant());
        assertThat((String) a.get("scope")).contains("Prescription").contains(w.encounterMar().toString());
        // the patient step is her ABDM approval, nothing else is approved yet
        assertThat(SU.queryForList("SELECT capacity || '/' || channel || '/' || decision FROM consent.consent_approvals a JOIN consent.consent_artefacts c ON c.id = a.artefact_id WHERE c.external_ref = ?", String.class, id))
                .containsExactly("PATIENT/ABDM/APPROVED");
        assertThat(mirroredEvents(id)).isEqualTo(1);
        verify(gateway, timeout(5000)).acknowledgeConsent("req-1", id, true);

        // a repeated notification changes nothing: one artefact, one event, still acknowledged
        service.consentNotify("HIP-58", "req-2", grant(id));
        assertThat(artefacts(id)).isEqualTo(1);
        assertThat(mirroredEvents(id)).isEqualTo(1);
        verify(gateway, timeout(5000)).acknowledgeConsent("req-2", id, true);
    }

    @Test
    void ac1_aRepeatedNotificationNeverWidensTheMirror() {
        String id = granted("consent-" + UUID.randomUUID());
        String before = SU.queryForObject("SELECT external_scope::text || categories::text || body_hash FROM consent.consent_artefacts WHERE external_ref = ?", String.class, id);
        // the same consent id again, now claiming more hiTypes, a longer range and more encounters: ignored
        service.consentNotify("HIP-58", "req-w", notify(id, "GRANTED", List.of("Prescription", "OPConsultation", "DiagnosticReport"), "2020-01-01T00:00:00Z", "2030-01-01T00:00:00Z",
                Instant.now().plus(400, ChronoUnit.DAYS), List.of(w.encounterMar(), w.encounterSep())));
        assertThat(SU.queryForObject("SELECT external_scope::text || categories::text || body_hash FROM consent.consent_artefacts WHERE external_ref = ?", String.class, id)).isEqualTo(before);
    }

    @Test
    void ac1_anUnreadableOrOverreachingNotificationMirrorsNothing() {
        List<Map<String, Object>> bad = new ArrayList<>();
        Instant far = Instant.now().plus(90, ChronoUnit.DAYS);
        bad.add(notify("c-nozone", "GRANTED", List.of("Prescription"), "2026-01-01T00:00:00", "2026-06-30T00:00:00", far, List.of(w.encounterMar()))); // no zone: never guessed
        bad.add(notify("c-unsupported", "GRANTED", List.of("ImmunizationRecord", "DischargeSummary"), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", far, List.of(w.encounterMar())));
        bad.add(notify("c-nocontext", "GRANTED", List.of("Prescription"), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", far, List.of())); // no list = "everything": never assumed
        bad.add(notify("c-expired", "GRANTED", List.of("Prescription"), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", Instant.now().minus(1, ChronoUnit.DAYS), List.of(w.encounterMar())));
        bad.add(notify("c-backwards", "GRANTED", List.of("Prescription"), "2026-06-30T00:00:00Z", "2026-01-01T00:00:00Z", far, List.of(w.encounterMar())));
        Map<String, Object> otherHip = notify("c-otherhip", "GRANTED", List.of("Prescription"), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", far, List.of(w.encounterMar()));
        // granted to another facility id than the one the callback names
        Map<String, Object> d = new LinkedHashMap<>((Map) ((Map) otherHip.get("notification")).get("consentDetail"));
        d.put("hip", Map.of("id", "HIP-OTHER"));
        bad.add(Map.of("notification", Map.of("consentId", "c-otherhip", "status", "GRANTED", "consentDetail", d)));
        int n = 0;
        for (Map<String, Object> b : bad) {
            service.consentNotify("HIP-58", "req-bad-" + n++, b);
        }
        for (String id : List.of("c-nozone", "c-unsupported", "c-nocontext", "c-expired", "c-backwards", "c-otherhip")) {
            assertThat(artefacts(id)).as(id).isZero();
            verify(gateway, timeout(5000)).acknowledgeConsent(anyString(), eq(id), eq(false));
        }
        // an ABHA address that matches no patient of this clinic, and a patient with no Nabd identity
        when(healthIds.patientByAbhaAddress(ABHA)).thenReturn(Optional.empty());
        service.consentNotify("HIP-58", "req-nopatient", grant("c-nopatient"));
        assertThat(artefacts("c-nopatient")).isZero();
        when(healthIds.patientByAbhaAddress(ABHA)).thenReturn(Optional.of(UUID.randomUUID())); // a patient with no person link
        service.consentNotify("HIP-58", "req-noperson", grant("c-noperson"));
        assertThat(artefacts("c-noperson")).isZero();
        // an unknown facility id is dropped without an answer
        service.consentNotify("HIP-UNKNOWN", "req-unknown", grant("c-unknown"));
        assertThat(artefacts("c-unknown")).isZero();
        verify(gateway, never()).acknowledgeConsent(eq("req-unknown"), anyString(), anyBoolean());
    }

    // ------------------------------------------------------------------ AC2: request, review, bundle, encrypted push

    @Test
    void ac2_aRequestIsReleasedByTheDoctorAndPushedEncryptedOnlyWithinTheConsent() throws Exception {
        String id = granted("consent-" + UUID.randomUUID());
        service.healthInformationRequest("HIP-58", "HIU-1", "req-hi", hiRequest("tx-1", id));
        verify(gateway, timeout(5000)).acknowledgeHealthInformationRequest("req-hi", "tx-1", true);
        HiRequests.Row queued = row("tx-1");
        assertThat(queued.status()).isEqualTo("AWAITING_REVIEW");
        assertThat(queued.hiTypes()).containsExactly("Prescription");
        assertThat(queued.reviewDueAt()).isAfter(queued.createdAt()).isBeforeOrEqualTo(queued.createdAt().plus(Duration.ofMinutes(15).plusSeconds(5)));
        assertThat(queued.escalateAt()).isBefore(queued.reviewDueAt());
        // a redelivery is acknowledged again and queues nothing new
        service.healthInformationRequest("HIP-58", "HIU-1", "req-hi2", hiRequest("tx-1", id));
        assertThat(inTenantTx(w.tenant(), () -> repo.list(null, 100))).hasSize(1);
        verify(gateway, never()).notifyTransfer(anyString(), anyString(), anyString(), anyBoolean(), anyList(), anyString());

        // nobody but the treating doctor may release; nothing leaves before that
        assertThat(problem(() -> release("tx-1", w.reception(), false)).typeSlug()).isEqualTo("review-not-allowed");
        assertThat(problem(() -> release("tx-1", w.officer(), true)).typeSlug()).isEqualTo("review-not-allowed"); // the officer only after escalation
        verify(push, never()).push(anyString(), any());
        assertThat(artefactStatus(id)).isEqualTo("PATIENT_APPROVED");

        HiRequests.Row released = release("tx-1", w.doctor(), false);
        assertThat(released.status()).isEqualTo("RELEASED");
        assertThat(artefactStatus(id)).isEqualTo("ACTIVE"); // the facility's doctor approval and the signature are the ordinary ones
        assertThat(SU.queryForObject("SELECT count(*) FROM consent.consent_approvals a JOIN consent.consent_artefacts c ON c.id = a.artefact_id WHERE c.external_ref = ?", Long.class, id)).isEqualTo(2);
        // a second release of the same request is single-use
        assertThat(problem(() -> release("tx-1", w.doctor(), false)).typeSlug()).isEqualTo("illegal-state");

        service.startPush(w.tenant(), row("tx-1").id()); // the controller does this right after the release, outside any transaction
        ArgumentCaptor<Map<String, Object>> sent = ArgumentCaptor.forClass(Map.class);
        verify(push).push(eq("https://hiu.example.org/push"), sent.capture());
        Map<String, Object> payload = sent.getValue();
        assertThat(payload.get("transactionId")).isEqualTo("tx-1");
        List<Map<String, Object>> entries = (List<Map<String, Object>>) payload.get("entries");
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).get("careContextReference")).isEqualTo(w.encounterMar().toString());
        Map<String, Object> km = (Map<String, Object>) payload.get("keyMaterial");
        assertThat(km.get("cryptoAlg")).isEqualTo("ECDH");
        assertThat(km.get("curve")).isEqualTo("Curve25519");
        String senderKey = (String) ((Map) km.get("dhPublicKey")).get("keyValue");
        // what went over the wire is ciphertext; the HIU, holding its private key, reads the bundle
        assertThat(payload.toString()).doesNotContain("Testmed").doesNotContain("resourceType");
        JsonNode bundle = JSON.readTree(new String(FideliusCrypto.decrypt(hiu, hiuNonce, senderKey, (String) km.get("nonce"), (String) entries.get(0).get("content"))));
        Set<String> types = new TreeSet<>();
        for (JsonNode e : bundle.get("entry")) types.add(e.get("resource").get("resourceType").asString());
        assertThat(types).containsExactlyInAnyOrder("Patient", "Organization", "MedicationRequest", "Provenance"); // the hiType Prescription: no note, no vitals
        assertThat(bundle.toString()).contains("Testmed March").doesNotContain("Testmed September").doesNotContain("URTI").doesNotContain("+919800058058").doesNotContain("Test Street 58");

        assertThat(row("tx-1").status()).isEqualTo("PUSHED");
        assertThat(SU.queryForObject("SELECT count(*) FROM consent.access_log a JOIN consent.consent_artefacts c ON c.id = a.artefact_id WHERE c.external_ref = ?", Long.class, id)).isEqualTo(1);
        // the gateway is told the transfer happened (the job's notification pass)
        service.runTenant(w.tenant());
        verify(gateway).notifyTransfer(eq(id), eq("tx-1"), eq("HIP-58"), eq(true), eq(List.of(w.encounterMar().toString())), anyString());
        service.runTenant(w.tenant());
        verify(gateway, Mockito.times(1)).notifyTransfer(anyString(), anyString(), anyString(), anyBoolean(), anyList(), anyString());
    }

    @Test
    void ac2_aRequestOutsideTheConsentIsNeverQueued() {
        String id = granted("consent-" + UUID.randomUUID());
        Instant keyOk = Instant.now().plus(1, ChronoUnit.DAYS);
        Map<String, Map<String, Object>> bad = new LinkedHashMap<>();
        bad.put("tx-early", hiRequest("tx-early", id, "2025-12-31T23:59:59Z", "2026-04-01T00:00:00Z", keyOk));    // one second before the granted range
        bad.put("tx-late", hiRequest("tx-late", id, "2026-02-01T00:00:00Z", "2026-06-30T00:00:01Z", keyOk));      // one second after it
        bad.put("tx-wide", hiRequest("tx-wide", id, "2020-01-01T00:00:00Z", "2030-01-01T00:00:00Z", keyOk));
        bad.put("tx-nozone", hiRequest("tx-nozone", id, "2026-02-01T00:00:00", "2026-04-01T00:00:00", keyOk));
        bad.put("tx-keyexpired", hiRequest("tx-keyexpired", id, "2026-02-01T00:00:00Z", "2026-04-01T00:00:00Z", Instant.now().minus(1, ChronoUnit.MINUTES)));
        bad.put("tx-unknown", hiRequest("tx-unknown", "no-such-consent"));
        Map<String, Object> badKey = new LinkedHashMap<>(hiRequest("tx-badkey", id));
        Map<String, Object> hr = new LinkedHashMap<>((Map) badKey.get("hiRequest"));
        Map<String, Object> km = new LinkedHashMap<>((Map) hr.get("keyMaterial"));
        km.put("nonce", Base64.getEncoder().encodeToString(new byte[8]));
        hr.put("keyMaterial", km);
        badKey.put("hiRequest", hr);
        bad.put("tx-badkey", badKey);
        for (Map.Entry<String, Map<String, Object>> e : bad.entrySet()) {
            service.healthInformationRequest("HIP-58", "HIU-1", "req-" + e.getKey(), e.getValue());
            assertThat(row(e.getKey())).as(e.getKey()).isNull();
            verify(gateway, timeout(5000)).acknowledgeHealthInformationRequest("req-" + e.getKey(), e.getKey(), false);
        }
        // a push URL the clinic may not call
        when(push.acceptable("https://hiu.example.org/push")).thenReturn(false);
        service.healthInformationRequest("HIP-58", "HIU-1", "req-url", hiRequest("tx-url", id));
        assertThat(row("tx-url")).isNull();
        // the same transaction id for another consent is never a replay
        when(push.acceptable(anyString())).thenReturn(true);
        service.healthInformationRequest("HIP-58", "HIU-1", "req-ok", hiRequest("tx-ok", id));
        assertThat(row("tx-ok")).isNotNull();
        String other = granted("consent-other-" + UUID.randomUUID());
        service.healthInformationRequest("HIP-58", "HIU-1", "req-reuse", hiRequest("tx-ok", other));
        verify(gateway, timeout(5000)).acknowledgeHealthInformationRequest("req-reuse", "tx-ok", false);
        assertThat(row("tx-ok").consentRef()).isEqualTo(id);
    }

    @Test
    void in3d1_aPatientWhoOptedOutOfExchangeIsRefusedEvenOnAValidConsent() throws Exception {
        String id = granted("consent-" + UUID.randomUUID());
        try (Connection c = su()) {
            ins(c, "INSERT INTO hie_opt_outs (tenant_id, patient_id) VALUES (?, ?)", w.tenant(), w.patient());
        }
        service.healthInformationRequest("HIP-58", "HIU-1", "req-optout", hiRequest("tx-optout", id));
        verify(gateway, timeout(5000)).acknowledgeHealthInformationRequest("req-optout", "tx-optout", false);
        assertThat(row("tx-optout")).isNull();
    }

    @Test
    void ac2_anotherClinicCannotUseTheConsentOfThisOne() throws Exception {
        String id = granted("consent-" + UUID.randomUUID());
        World mine = w;
        w = seed(); // a second clinic
        when(tenants.tenantForHip("HIP-OTHER")).thenReturn(Optional.of(w.tenant()));
        service.healthInformationRequest("HIP-OTHER", "HIU-1", "req-x", hiRequest("tx-x", id));
        assertThat(row("tx-x")).isNull(); // the consent plane shows the artefact to its own clinic only
        verify(gateway, timeout(5000)).acknowledgeHealthInformationRequest("req-x", "tx-x", false);
        w = mine;
    }

    // ------------------------------------------------------------------ Opus gate #1, #4, #9 (IN-3b)

    @Test
    void gate1_onlyTheTreatingDoctorReleasesOrSeesTheRequest_aSecondClinicianGets403() throws Exception {
        UUID other = UUID.randomUUID();
        try (Connection c = su()) {
            ins(c, "INSERT INTO staff (id, tenant_id, role_id, email, name, status, is_clinician) VALUES (?, ?, (SELECT role_id FROM staff WHERE id = ?), ?, 'Dr Other Test', 'active', true)",
                    other, w.tenant(), w.doctor(), "idc058-" + other + "@a.com");
        }
        String id = granted("consent-" + UUID.randomUUID());
        service.healthInformationRequest("HIP-58", "HIU-1", "req-g1", hiRequest("tx-g1", id));
        assertThat(problem(() -> release("tx-g1", other, false)).typeSlug()).isEqualTo("review-not-allowed");
        UUID rid = row("tx-g1").id();
        assertThat(problem(() -> inTenantTx(w.tenant(), () -> service.deny(rid, other, false))).typeSlug()).isEqualTo("review-not-allowed");
        assertThat(row("tx-g1").status()).isEqualTo("AWAITING_REVIEW");
        // the queue: the treating doctor sees it, the other clinician does not, compliance:view sees all
        assertThat(inTenantTx(w.tenant(), () -> service.list(null, w.doctor(), false))).extracting(HiRequests.Row::id).contains(rid);
        assertThat(inTenantTx(w.tenant(), () -> service.list(null, other, false))).extracting(HiRequests.Row::id).doesNotContain(rid);
        assertThat(inTenantTx(w.tenant(), () -> service.list(null, other, true))).extracting(HiRequests.Row::id).contains(rid);
        assertThat(release("tx-g1", w.doctor(), false).status()).isEqualTo("RELEASED");
    }

    @Test
    void gate4_onlyTheConsentedHiuMayAsk_andAConsentWithoutAnHiuIsNotMirrored() {
        String id = granted("consent-" + UUID.randomUUID());
        service.healthInformationRequest("HIP-58", "other-hiu", "req-g4a", hiRequest("tx-g4a", id));
        service.healthInformationRequest("HIP-58", null, "req-g4b", hiRequest("tx-g4b", id));
        assertThat(row("tx-g4a")).isNull();
        assertThat(row("tx-g4b")).isNull();
        verify(gateway, timeout(5000)).acknowledgeHealthInformationRequest("req-g4a", "tx-g4a", false);
        service.healthInformationRequest("HIP-58", "HIU-1", "req-g4c", hiRequest("tx-g4c", id));
        assertThat(row("tx-g4c").status()).isEqualTo("AWAITING_REVIEW");

        String noHiu = "consent-" + UUID.randomUUID();
        Map<String, Object> n = grant(noHiu);
        ((Map) ((Map) ((Map) n.get("notification")).get("consentDetail"))).remove("hiu"); // the detail map is the notify() LinkedHashMap
        service.consentNotify("HIP-58", "req-g4d", n);
        assertThat(artefacts(noHiu)).isZero();
    }

    // ------------------------------------------------------------------ AC3: ABDM revokes or expires

    @Test
    void ac3_aRevokedOrExpiredConsentClosesTheMirrorAtOnceAndEndsOpenRequests() {
        String id = granted("consent-" + UUID.randomUUID());
        service.healthInformationRequest("HIP-58", "HIU-1", "req-a", hiRequest("tx-a", id));
        assertThat(row("tx-a").status()).isEqualTo("AWAITING_REVIEW");
        Instant start = Instant.now();
        service.consentNotify("HIP-58", "req-rev", notify(id, "REVOKED", List.of(), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", Instant.now().plusSeconds(60), List.of()));
        assertThat(artefactStatus(id)).isEqualTo("REVOKED");
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMinutes(1));
        assertThat(row("tx-a").status()).isEqualTo("FAILED");
        assertThat(row("tx-a").failureCode()).isEqualTo("consent-ended");
        assertThat(problem(() -> release("tx-a", w.doctor(), false)).typeSlug()).isEqualTo("illegal-state");
        // nothing new is accepted for it, and a late GRANTED for the same id does not reopen it
        service.healthInformationRequest("HIP-58", "HIU-1", "req-b", hiRequest("tx-b", id));
        assertThat(row("tx-b")).isNull();
        service.consentNotify("HIP-58", "req-again", grant(id));
        assertThat(artefactStatus(id)).isEqualTo("REVOKED");
        verify(gateway, timeout(5000)).acknowledgeConsent("req-rev", id, true);

        String id2 = granted("consent-" + UUID.randomUUID());
        service.consentNotify("HIP-58", "req-exp", notify(id2, "EXPIRED", List.of(), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", Instant.now().plusSeconds(60), List.of()));
        assertThat(artefactStatus(id2)).isEqualTo("EXPIRED");
        // a revocation of an ACTIVE (already released) consent too, and a push that was due is then never made
        String id3 = granted("consent-" + UUID.randomUUID());
        service.healthInformationRequest("HIP-58", "HIU-1", "req-c", hiRequest("tx-c", id3));
        release("tx-c", w.doctor(), false);
        service.consentNotify("HIP-58", "req-rev3", notify(id3, "REVOKED", List.of(), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", Instant.now().plusSeconds(60), List.of()));
        assertThat(artefactStatus(id3)).isEqualTo("REVOKED");
        service.startPush(w.tenant(), row("tx-c").id());
        verify(push, never()).push(anyString(), any());
        assertThat(row("tx-c").status()).isEqualTo("FAILED");
        // revoking a consent this clinic never mirrored is acknowledged and harmless
        service.consentNotify("HIP-58", "req-nothing", notify("never-seen", "REVOKED", List.of(), "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", Instant.now().plusSeconds(60), List.of()));
        verify(gateway, timeout(5000)).acknowledgeConsent("req-nothing", "never-seen", true);
    }

    // ------------------------------------------------------------------ review window: escalation and time-out

    @Test
    void anUnreviewedRequestEscalatesToThePrivacyOfficerAndThenTimesOutWithoutReleasing() throws Exception {
        String id = granted("consent-" + UUID.randomUUID());
        service.healthInformationRequest("HIP-58", "HIU-1", "req-e", hiRequest("tx-e", id));
        service.healthInformationRequest("HIP-58", "HIU-1", "req-t", hiRequest("tx-t", id));
        // the escalation point passes
        SU.update("UPDATE abdm_hi_requests SET escalate_at = now() - interval '1 minute' WHERE transaction_id IN ('tx-e', 'tx-t')");
        service.runTenant(w.tenant());
        assertThat(row("tx-e").status()).isEqualTo("ESCALATED");
        assertThat(row("tx-e").escalatedAt()).isNotNull();
        // the officer may now release (the doctor still may); a receptionist never
        assertThat(problem(() -> release("tx-e", w.reception(), false)).typeSlug()).isEqualTo("review-not-allowed");
        assertThat(release("tx-e", w.officer(), true).status()).isEqualTo("RELEASED");
        // the review window of the other one closes: it times out, nothing is pushed, the HIU is told it failed
        SU.update("UPDATE abdm_hi_requests SET review_due_at = now() - interval '1 second' WHERE transaction_id = 'tx-t'");
        assertThat(problem(() -> release("tx-t", w.doctor(), false)).typeSlug()).isEqualTo("review-window-closed");
        service.runTenant(w.tenant());
        assertThat(row("tx-t").status()).isEqualTo("TIMED_OUT");
        verify(gateway).notifyTransfer(eq(id), eq("tx-t"), eq("HIP-58"), eq(false), anyList(), anyString());
        assertThat(problem(() -> release("tx-t", w.doctor(), false)).typeSlug()).isEqualTo("illegal-state");
        assertThat(artefactStatus(id)).isEqualTo("ACTIVE"); // only tx-e was released
    }

    @Test
    void aDeniedRequestIsNeverPushed_andAFailingPushRetriesThenFails() throws Exception {
        String id = granted("consent-" + UUID.randomUUID());
        service.healthInformationRequest("HIP-58", "HIU-1", "req-d", hiRequest("tx-d", id));
        UUID d = row("tx-d").id();
        assertThat(inTenantTx(w.tenant(), () -> service.deny(d, w.doctor(), false)).status()).isEqualTo("DENIED");
        assertThat(problem(() -> release("tx-d", w.doctor(), false)).typeSlug()).isEqualTo("illegal-state");
        service.runTenant(w.tenant());
        verify(push, never()).push(anyString(), any());
        verify(gateway).notifyTransfer(eq(id), eq("tx-d"), eq("HIP-58"), eq(false), anyList(), anyString());

        service.healthInformationRequest("HIP-58", "HIU-1", "req-f", hiRequest("tx-f", id));
        release("tx-f", w.doctor(), false);
        Mockito.doThrow(new IllegalStateException("hiu down")).when(push).push(anyString(), any());
        UUID f = row("tx-f").id();
        for (int i = 1; i <= 8; i++) {
            assertThat(row("tx-f").status()).isEqualTo("RELEASED");
            SU.update("UPDATE abdm_hi_requests SET next_attempt_at = now() - interval '1 second' WHERE id = ?", f);
            service.pushOne(w.tenant(), f);
            assertThat(row("tx-f").attempts()).isEqualTo(i);
        }
        assertThat(row("tx-f").status()).isEqualTo("FAILED");
        assertThat(row("tx-f").failureCode()).isEqualTo("push-failed");
        // the disclosure was logged once, not once per attempt
        assertThat(SU.queryForObject("SELECT count(*) FROM consent.access_log a JOIN consent.consent_artefacts c ON c.id = a.artefact_id WHERE c.external_ref = ?", Long.class, id)).isEqualTo(1);
        service.runTenant(w.tenant());
        verify(gateway).notifyTransfer(eq(id), eq("tx-f"), eq("HIP-58"), eq(false), anyList(), anyString());
    }
}
