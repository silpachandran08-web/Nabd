package com.nabd.hms.exchange;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.consent.api.ConsentArtefacts;
import com.nabd.hms.exchange.api.ConsentBundles;
import com.nabd.hms.exchange.reader.ClinicalRecordReader;
import com.nabd.hms.exchange.reader.ExchangeReaderDb;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IDC-044: the consent-scoped bundle against a real Postgres with the real nabd_exchange_reader role (bootstrap file + V5340 grants). The artefact
 * (consent plane) and the person link (identity plane) are stood in by two tiny stubs: those planes are IDC-040 / IDC-033's own tests. Clinical rows are
 * seeded as the superuser with foreign keys switched off (session_replication_role), only the columns the reader looks at. TEST DATA: all synthetic.
 */
class Idc044ConsentBundleApiTest extends ApiTestBase {

    private static final String READER_PW = "t_" + UUID.randomUUID();
    private static final JdbcTemplate SU = new JdbcTemplate(superuserDataSource());
    private static final Instant JAN = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant JUL = Instant.parse("2026-07-01T00:00:00Z");

    static {
        try {
            SU.execute(Files.readString(Path.of("../infra/db/bootstrap-exchange-reader-role.sql")).replace(":'exchange_reader_pw'", "'" + READER_PW + "'"));
            // Flyway ran before the role existed (the grant is a no-op then): apply the migration's grants now, as the migration itself would
            SU.execute(Files.readString(Path.of("../db/migrations/V5340__idc044_exchange_reader_grants.sql")));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void reader(DynamicPropertyRegistry r) {
        r.add("app.exchange.reader.url", () -> superuserDataSource().getUrl());
        r.add("app.exchange.reader.user", () -> "nabd_exchange_reader");
        r.add("app.exchange.reader.password", () -> READER_PW);
    }

    @AfterAll
    static void cleanUp() {
        SU.execute("DROP OWNED BY nabd_exchange_reader CASCADE");
        SU.execute("DROP ROLE nabd_exchange_reader");
    }

    @Autowired ObjectProvider<ExchangeReaderDb> readerDb;
    @Autowired ClinicalRecordReader reader;
    @Autowired ClinicClock clock;

    private record World(UUID tenant, String facility, UUID person, UUID patient, UUID visitMar, UUID visitSep, UUID encounterSep) {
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

    private static final java.util.concurrent.atomic.AtomicLong SEQ = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis() * 1000);

    private static String[] none() {
        return new String[0];
    }

    /**
     * One clinic, one patient, two visits. March visit: signed note, signed Rx (2 lines), vitals; September visit: signed Rx (1 line) labelled
     * mental_health, note labelled mental_health. Labs: one released result and report in February, one released result in August. An allergy in March.
     */
    private World seed(int extraAllergies) throws SQLException {
        SeededTenant t = seedTenant();
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID visitMar = UUID.randomUUID();
        UUID visitSep = UUID.randomUUID();
        UUID encounterSep = UUID.randomUUID();
        UUID test = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        UUID item = UUID.randomUUID();
        UUID order2 = UUID.randomUUID();
        UUID item2 = UUID.randomUUID();
        Instant mar = Instant.parse("2026-03-10T09:00:00Z");
        Instant feb = Instant.parse("2026-02-05T09:00:00Z");
        Instant sep = Instant.parse("2026-09-10T09:00:00Z");
        Instant aug = Instant.parse("2026-08-05T09:00:00Z");
        try (Connection c = su()) {
            ins(c, "INSERT INTO staff (id, tenant_id, role_id, email, name, status) VALUES (?, ?, ?, ?, 'Dr Test Custodian', 'active')", doctor, t.id(), UUID.randomUUID(),
                    "idc044-" + doctor + "@a.com");
            ins(c, "INSERT INTO patients (id, tenant_id, name, phone, dob, gender, address, change_seq) VALUES (?, ?, 'Test Patient Fortyfour', '+919800044044', '1990-04-04', 'female', 'Test Street 44', ?)",
                    patient, t.id(), SEQ.incrementAndGet());
            ins(c, "INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, queue_date, token_number, status, change_seq, department_id, encounter_id, current_stage) VALUES (?, ?, ?, ?, '2026-03-10', 1, 'completed', ?, ?, ?, 'COMPLETED')", visitMar, t.id(), patient, doctor, SEQ.incrementAndGet(), UUID.randomUUID(), visitMar);
            ins(c, "INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, queue_date, token_number, status, encounter_id, change_seq, department_id, current_stage) VALUES (?, ?, ?, ?, '2026-09-10', 2, 'completed', ?, ?, ?, 'COMPLETED')",
                    visitSep, t.id(), patient, doctor, encounterSep, SEQ.incrementAndGet(), UUID.randomUUID());
            // March: note, Rx with two lines, vitals
            ins(c, "INSERT INTO clinical_notes (tenant_id, queue_entry_id, patient_id, doctor_id, subjective, assessment, status, signed_at, sensitivity) VALUES (?,?,?,?, 'cough', 'URTI', 'signed', ?, ?)",
                    t.id(), visitMar, patient, doctor, mar, none());
            UUID rx = UUID.randomUUID();
            ins(c, "INSERT INTO prescriptions (id, tenant_id, queue_entry_id, patient_id, doctor_id, status, signed_at, sensitivity, change_seq, signed_by) VALUES (?,?,?,?,?, 'signed', ?, ?, ?, ?)", rx, t.id(), visitMar, patient, doctor, mar, none(), SEQ.incrementAndGet(), doctor);
            ins(c, "INSERT INTO prescription_items (tenant_id, prescription_id, drug_name, dosage, display_order) VALUES (?,?, 'Testmed A', '1 tab', 1)", t.id(), rx);
            ins(c, "INSERT INTO prescription_items (tenant_id, prescription_id, drug_name, dosage, display_order) VALUES (?,?, 'Testmed B', '2 tab', 2)", t.id(), rx);
            ins(c, "INSERT INTO vitals (tenant_id, queue_entry_id, patient_id, recorded_by, recorded_at, pulse_bpm, change_seq) VALUES (?,?,?,?,?, 72, ?)", t.id(), visitMar, patient, doctor, mar, SEQ.incrementAndGet());
            ins(c, "INSERT INTO patient_allergies (tenant_id, patient_id, substance, severity, recorded_by, recorded_at, sensitivity) VALUES (?,?, 'Testpollen', 'mild', ?, ?, ?)", t.id(), patient, doctor, mar, none());
            for (int i = 0; i < extraAllergies; i++) {
                ins(c, "INSERT INTO patient_allergies (tenant_id, patient_id, substance, severity, recorded_by, recorded_at, sensitivity) VALUES (?,?, ?, 'mild', ?, ?, ?)", t.id(), patient, "Bulk" + i, doctor, mar, none());
            }
            // September: labelled Rx (one line) and labelled note
            UUID rx2 = UUID.randomUUID();
            ins(c, "INSERT INTO prescriptions (id, tenant_id, queue_entry_id, patient_id, doctor_id, status, signed_at, sensitivity, change_seq, signed_by) VALUES (?,?,?,?,?, 'signed', ?, ?, ?, ?)", rx2, t.id(), visitSep, patient, doctor, sep, new String[]{"mental_health"}, SEQ.incrementAndGet(), doctor);
            ins(c, "INSERT INTO prescription_items (tenant_id, prescription_id, drug_name, dosage, display_order) VALUES (?,?, 'Testmed Psy', '1 tab', 1)", t.id(), rx2);
            ins(c, "INSERT INTO clinical_notes (tenant_id, queue_entry_id, patient_id, doctor_id, subjective, status, signed_at, sensitivity) VALUES (?,?,?,?, 'low mood', 'signed', ?, ?)",
                    t.id(), visitSep, patient, doctor, sep, new String[]{"mental_health"});
            // labs: February in range, August out of range
            ins(c, "INSERT INTO lab_tests (id, tenant_id, code, name, sample_type, container, tat_minutes, charge_item_id) VALUES (?,?, 'HB', 'Test Haemoglobin', 'blood', 'edta', 60, ?)", test, t.id(), UUID.randomUUID());
            ins(c, "INSERT INTO lab_orders (id, tenant_id, patient_id, queue_entry_id, source, priority, destination_kind, status) VALUES (?,?,?,?, 'consult', 'routine', 'inhouse', 'released')", order, t.id(), patient, visitMar);
            ins(c, "INSERT INTO lab_order_items (id, tenant_id, order_id, test_id, price_snapshot, display_order) VALUES (?,?,?,?, 0, 1)", item, t.id(), order, test);
            ins(c, "INSERT INTO lab_results (tenant_id, order_item_id, sample_id, test_id, patient_id, value_numeric, unit, flag, status, released_at, sensitivity) VALUES (?,?,?,?,?, 13.5, 'g/dL', 'N', 'released', ?, ?)",
                    t.id(), item, UUID.randomUUID(), test, patient, feb, none());
            ins(c, "INSERT INTO lab_reports (tenant_id, order_id, patient_id, version, status, file_id, pdf_sha256, verify_code, created_by, released_at) VALUES (?,?,?, 1, 'released', ?, 'x', ?, ?, ?)",
                    t.id(), order, patient, UUID.randomUUID(), "V-" + UUID.randomUUID(), doctor, feb);
            ins(c, "INSERT INTO lab_orders (id, tenant_id, patient_id, queue_entry_id, source, priority, destination_kind, status) VALUES (?,?,?,?, 'consult', 'routine', 'inhouse', 'released')", order2, t.id(), patient, visitSep);
            ins(c, "INSERT INTO lab_order_items (id, tenant_id, order_id, test_id, price_snapshot, display_order) VALUES (?,?,?,?, 0, 1)", item2, t.id(), order2, test);
            ins(c, "INSERT INTO lab_results (tenant_id, order_item_id, sample_id, test_id, patient_id, value_numeric, unit, flag, status, released_at, sensitivity) VALUES (?,?,?,?,?, 11.0, 'g/dL', 'L', 'released', ?, ?)",
                    t.id(), item2, UUID.randomUUID(), test, patient, aug, none());
        }
        String name = jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, t.id());
        return new World(t.id(), name, UUID.randomUUID(), patient, visitMar, visitSep, encounterSep);
    }

    /** The consent and identity planes, stood in: an artefact of these categories in this state, and the person's patient at the providing clinic. */
    private ConsentBundleService service(World w, String status, List<String> categories, Integer max, int count, boolean linked) {
        String ref = "C-IN-2026-000044";
        ConsentArtefacts consent = (ConsentArtefacts) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ConsentArtefacts.class}, (p, m, a) -> {
            if (!m.getName().equals("standing")) throw new UnsupportedOperationException(m.getName());
            return new ConsentArtefacts.Standing((UUID) a[0], ref, "IN", w.person(), UUID.randomUUID(), w.tenant(), status, categories,
                    clock.now().plus(1, ChronoUnit.DAYS), max, count);
        });
        return new ConsentBundleService(consent, (region, person, tenant) -> linked && person.equals(w.person()) && tenant.equals(w.tenant()) ? Optional.of(w.patient()) : Optional.empty(),
                readerDb, reader, clock);
    }

    private static Set<String> clinicalTypes(ObjectNode bundle) {
        Set<String> out = new TreeSet<>();
        for (JsonNode e : bundle.get("entry")) {
            String t = e.get("resource").get("resourceType").asString();
            if (!Set.of("Patient", "Organization", "Provenance").contains(t)) out.add(t);
        }
        return out;
    }

    private static long count(ObjectNode bundle, String type) {
        long n = 0;
        for (JsonNode e : bundle.get("entry")) if (type.equals(e.get("resource").get("resourceType").asString())) n++;
        return n;
    }

    private static String medicines(ObjectNode bundle) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode e : bundle.get("entry")) {
            JsonNode r = e.get("resource");
            if ("MedicationRequest".equals(r.get("resourceType").asString())) sb.append(r.get("medicationCodeableConcept").get("text").asString()).append(';');
        }
        return sb.toString();
    }

    @Test
    void labsAndPrescriptionsInTheWindowOnly() throws Exception {
        World w = seed(0);
        UUID access = UUID.randomUUID();
        ObjectNode b = service(w, "ACTIVE", List.of("labs", "prescriptions"), null, 0, true)
                .buildBundle(new ConsentBundles.Scope(UUID.randomUUID(), JAN, JUL, null), access);

        assertThat(b.get("resourceType").asString()).isEqualTo("Bundle");
        assertThat(clinicalTypes(b)).containsExactlyInAnyOrder("Observation", "DiagnosticReport", "MedicationRequest");
        assertThat(count(b, "MedicationRequest")).isEqualTo(2); // the March Rx; the September one is out of range
        assertThat(medicines(b)).contains("Testmed A").contains("Testmed B").doesNotContain("Psy");
        assertThat(count(b, "Observation")).isEqualTo(1); // February result only (the pulse, the August result and the allergy are not in scope)
        assertThat(count(b, "DiagnosticReport")).isEqualTo(1);
        assertThat(count(b, "Patient")).isEqualTo(1);
        // Provenance names the custodian and the consent; Bundle.meta carries the access id
        assertThat(b.get("meta").toString()).contains(access.toString()).contains("urn:nabd:exchange:access-id");
        ObjectNode prov = null;
        for (JsonNode e : b.get("entry")) if ("Provenance".equals(e.get("resource").get("resourceType").asString())) prov = (ObjectNode) e.get("resource");
        assertThat(prov).isNotNull();
        assertThat(prov.get("agent").get(0).get("who").get("display").asString()).isEqualTo(w.facility());
        assertThat(prov.get("agent").get(0).get("who").get("reference").asString()).isEqualTo("Organization/" + w.tenant());
        assertThat(prov.toString()).contains("C-IN-2026-000044");
        // nothing of the patient's phone or address leaves
        assertThat(b.toString()).doesNotContain("+919800044044").doesNotContain("Test Street 44");
    }

    @Test
    void aSensitiveRowIsAbsentUnlessTheArtefactNamesItsLabel() throws Exception {
        World w = seed(0);
        Instant from = Instant.parse("2026-01-01T00:00:00Z");
        Instant to = Instant.parse("2026-12-31T00:00:00Z");
        ObjectNode without = service(w, "ACTIVE", List.of("notes", "prescriptions"), null, 0, true)
                .buildBundle(new ConsentBundles.Scope(UUID.randomUUID(), from, to, null), UUID.randomUUID());
        assertThat(medicines(without)).doesNotContain("Psy");
        assertThat(count(without, "Composition")).isEqualTo(1); // the unlabelled March note only
        assertThat(without.toString()).doesNotContain("low mood").doesNotContain("PSY");

        ObjectNode with = service(w, "ACTIVE", List.of("notes", "prescriptions", "mental_health"), null, 0, true)
                .buildBundle(new ConsentBundles.Scope(UUID.randomUUID(), from, to, null), UUID.randomUUID());
        assertThat(medicines(with)).contains("Psy");
        assertThat(count(with, "Composition")).isEqualTo(2);
    }

    @Test
    void careContextsOnlyNarrow() throws Exception {
        World w = seed(0);
        ObjectNode b = service(w, "ACTIVE", List.of("prescriptions", "allergies", "labs", "mental_health"), null, 0, true)
                .buildBundle(new ConsentBundles.Scope(UUID.randomUUID(), null, null, List.of(w.encounterSep())), UUID.randomUUID());
        assertThat(medicines(b)).isEqualTo("Testmed Psy;"); // only the September encounter (named by its encounter id)
        assertThat(count(b, "AllergyIntolerance")).isZero(); // an allergy belongs to no encounter
        assertThat(count(b, "Observation")).isEqualTo(1);   // the August result of the September order
        assertThat(count(b, "DiagnosticReport")).isZero();
    }

    @Test
    void unsupportedAndRefusedArtefactsAreNotBuilt() throws Exception {
        World w = seed(0);
        ConsentBundles.Scope scope = new ConsentBundles.Scope(UUID.randomUUID(), null, null, null);
        for (String status : List.of("REQUESTED", "REVOKED", "EXPIRED", "PATIENT_APPROVED")) {
            assertThatThrownBy(() -> service(w, status, List.of("labs"), null, 0, true).buildBundle(scope, UUID.randomUUID()))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(410));
        }
        assertThatThrownBy(() -> service(w, "ACTIVE", List.of("labs"), 3, 3, true).buildBundle(scope, UUID.randomUUID()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(410)); // access cap reached
        assertThatThrownBy(() -> service(w, "ACTIVE", List.of("labs"), null, 0, false).buildBundle(scope, UUID.randomUUID()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(404)); // person not linked there
        assertThatThrownBy(() -> service(w, "ACTIVE", List.of("labs"), null, 0, true).buildBundle(new ConsentBundles.Scope(scope.artefactId(), JUL, JAN, null), UUID.randomUUID()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(400));
        // an unknown or sensitive-only category reads nothing: patient, organisation and provenance only
        ObjectNode empty = service(w, "ACTIVE", List.of("imaging", "mental_health"), null, 0, true).buildBundle(scope, UUID.randomUUID());
        assertThat(clinicalTypes(empty)).isEmpty();
    }

    @Test
    void theReaderCanOnlySelectAndOnlySeesOneTenant() throws Exception {
        World a = seed(0);
        World b = seed(0);
        ExchangeReaderDb db = readerDb.getObject();
        // privileges: SELECT and nothing else, anywhere; no bypass of row security
        assertThat(SU.queryForObject("SELECT count(*) FROM information_schema.table_privileges WHERE grantee = 'nabd_exchange_reader' AND privilege_type <> 'SELECT'", Integer.class)).isZero();
        assertThat(SU.queryForObject("SELECT count(*) FROM information_schema.column_privileges WHERE grantee = 'nabd_exchange_reader' AND privilege_type <> 'SELECT'", Integer.class)).isZero();
        assertThat(SU.queryForObject("SELECT rolbypassrls OR rolsuper FROM pg_roles WHERE rolname = 'nabd_exchange_reader'", Boolean.class)).isFalse();
        for (String stmt : List.of("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, queue_date, token_number) VALUES (gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), now(), 1)",
                "UPDATE patients SET name = 'x'", "DELETE FROM clinical_notes", "UPDATE tenants SET name = 'x'")) {
            assertThatThrownBy(() -> db.inTenant(a.tenant(), j -> j.update(stmt))).isInstanceOf(DataAccessException.class);
        }
        // columns outside the grant stay unreadable
        assertThatThrownBy(() -> db.inTenant(a.tenant(), j -> j.queryForList("SELECT phone FROM patients"))).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> db.inTenant(a.tenant(), j -> j.queryForList("SELECT national_id_enc FROM patients"))).isInstanceOf(DataAccessException.class);
        // one tenant per transaction: the widening setting is never set, and the other tenant's rows are invisible
        String widening = db.inTenant(a.tenant(), j -> j.queryForObject("SELECT coalesce(current_setting('app.accessible_tenant_ids', true), '') || coalesce(current_setting('app.visible_tenant_ids', true), '')", String.class));
        assertThat(widening).isEmpty();
        Integer otherPatient = db.inTenant(a.tenant(), j -> j.queryForObject("SELECT count(*) FROM patients WHERE id = ?", Integer.class, b.patient()));
        Integer ownPatient = db.inTenant(a.tenant(), j -> j.queryForObject("SELECT count(*) FROM patients WHERE id = ?", Integer.class, a.patient()));
        Integer otherNotes = db.inTenant(a.tenant(), j -> j.queryForObject("SELECT count(*) FROM clinical_notes WHERE patient_id = ?", Integer.class, b.patient()));
        assertThat(otherPatient).isZero();
        assertThat(ownPatient).isEqualTo(1);
        assertThat(otherNotes).isZero();
        // asked for tenant B's patient under tenant A's context, the adapter finds nothing
        Optional<ClinicalRecordReader.Snapshot> crossed = db.inTenant(a.tenant(), j -> reader.read(j, a.tenant(), b.patient(), Set.of("notes"), null, null));
        assertThat(crossed).isEmpty();
        // no tenant bound at all: nothing is visible (fail closed)
        assertThat(db.jdbc().queryForObject("SELECT count(*) FROM patients", Integer.class)).isZero();
    }

    @Test
    void aBundleOfThreeHundredResourcesBuildsWell() throws Exception {
        World w = seed(290);
        ConsentBundleService svc = service(w, "ACTIVE", List.of("allergies", "labs"), null, 0, true);
        ConsentBundles.Scope scope = new ConsentBundles.Scope(UUID.randomUUID(), null, null, null);
        svc.buildBundle(scope, UUID.randomUUID()); // warm the pool and the mapper
        List<Long> ms = new ArrayList<>();
        ObjectNode b = null;
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            b = svc.buildBundle(scope, UUID.randomUUID());
            ms.add((System.nanoTime() - t0) / 1_000_000);
        }
        assertThat(b.get("entry").size()).isGreaterThanOrEqualTo(290);
        ms.sort(null);
        assertThat(ms.get(ms.size() - 1)).as("slowest of 10 builds, ms").isLessThan(2000);
    }
}
