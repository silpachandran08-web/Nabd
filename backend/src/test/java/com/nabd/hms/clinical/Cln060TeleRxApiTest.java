package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.SafetyDictionaryBundle;
import com.nabd.hms.clinical.dto.SafetyDictionaryBundle.Item;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-060: TPG 2020 tele-Rx drug lists on teleconsult prescriptions, end to end (PATCH warnings, sign gate, PDF, versioning, tenant
 * isolation of the context). The list contents are test input (the story's own examples plus synthetic "t60lb"); the real lists are
 * CSO content and are NOT seeded by V5520.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln060TeleRxApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 600_000);

    @Autowired SafetyDictionaryService dictionaries;

    private Runnable restoreDictionaries;

    private record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9196" + String.format("%08d", SEQ.incrementAndGet());
    }

    @BeforeEach
    void seed() {
        restoreDictionaries = SafetyDictionaryFixtures.snapshotState(superuserDataSource(), dictionaries);
    }

    @AfterEach
    void clean() {
        if (restoreDictionaries != null) {
            restoreDictionaries.run();
        }
    }

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "c60" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        return new Clinic(tenant, staff, loginAndGetAccessToken(staff));
    }

    private String patient(Clinic c) {
        return (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Tele Patient " + SEQ.incrementAndGet(),
                "phone", phone(), "dob", java.time.LocalDate.of(1970, 1, 1).plusDays(SEQ.incrementAndGet() % 9000).toString(), "gender", "male")),
                Map.class).getBody().get("id");
    }

    /** A visit of the patient with the clinic's doctor; tele = booked as a video visit (queue_entries.class, CLN-058). */
    private String visit(Clinic c, String patientId, boolean tele) {
        ResponseEntity<Map> in = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patientId, "doctorId", c.staff().id().toString())), Map.class);
        assertThat(in.getStatusCode()).as("%s", in.getBody()).isEqualTo(HttpStatus.CREATED);
        String id = (String) in.getBody().get("id");
        if (tele) {
            su().update("UPDATE queue_entries SET class = 'teleconsult' WHERE id = ?::uuid", id);
        }
        return id;
    }

    private static Map<String, Object> line(String drugName) {
        return new HashMap<>(Map.of("drugName", drugName, "quantity", 10, "quantityUnit", "tablets"));
    }

    private ResponseEntity<Map> save(Clinic c, String qe, String modality, Map<String, Object>... items) {
        Map<String, Object> body = new HashMap<>(Map.of("items", List.of(items)));
        if (modality != null) body.put("teleModality", modality);
        return exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), body), Map.class);
    }

    private ResponseEntity<Map> sign(Clinic c, String qe) {
        return exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class);
    }

    private static String slug(ResponseEntity<Map> r) {
        String type = String.valueOf(r.getBody().get("type"));
        return type.substring(type.lastIndexOf('/') + 1);
    }

    private static List<Map> warnings(ResponseEntity<Map> r, int item) {
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map>) ((Map) ((List) r.getBody().get("items")).get(item)).get("warnings");
    }

    private static List<Map> teleWarnings(ResponseEntity<Map> r, int item) {
        return warnings(r, item).stream().filter(w -> "tele_rx".equals(w.get("kind"))).toList();
    }

    private String operator() {
        return platformLoginAndGetAccessToken(seedOperator("super_admin-cln060-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
    }

    private static SafetyDictionaryBundle withTele(List<Item> tele) {
        SafetyDictionaryBundle in = SafetyDictionaryFixtures.bundle("IN");
        return new SafetyDictionaryBundle(in.classes(), in.terms(), in.stems(), in.exclusions(), in.pregnancyRisk(), in.controlled(), in.labels(), null, tele);
    }

    private static Item t(String list, String value) {
        return new Item(list, value, null, "term");
    }

    private static final List<Item> LISTS = List.of(t("list_o", "paracetamol"), t("list_a", "amoxicillin"), t("list_b", "t60lb"),
            t("prohibited", "alprazolam"));

    private ResponseEntity<Map> upload(String op, SafetyDictionaryBundle b) {
        return exchange("/internal/v1/safety-dictionaries/IN/versions", HttpMethod.POST, authedJsonBody(op, b), Map.class);
    }

    private void activate(SafetyDictionaryBundle b) {
        String op = operator();
        ResponseEntity<Map> up = upload(op, b);
        assertThat(up.getStatusCode()).as("%s", up.getBody()).isEqualTo(HttpStatus.CREATED);
        Object id = up.getBody().get("versionId");
        assertThat(exchange("/internal/v1/safety-dictionaries/IN/versions/" + id + "/approve", HttpMethod.POST, authedJsonBody(op,
                Map.of("csoApprovalRef", "CSO-T60-" + SEQ.incrementAndGet(), "approvedBy", "Test CSO")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String ref = su().queryForObject("SELECT cso_approval_ref FROM safety_dictionary_versions WHERE id = ?::uuid", String.class, id);
        assertThat(exchange("/internal/v1/safety-dictionaries/IN/versions/" + id + "/activate", HttpMethod.POST, authedJsonBody(op,
                Map.of("csoApprovalRef", ref, "reason", "CLN-060 test")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── fail closed: no tele-Rx content is active (the shipped state) ──

    @Test
    void withNoTeleRxListsActiveEveryMedicineOnATeleconsultIsAHardStopAndCannotBeSignedButAnOrdinaryVisitIsUntouched() {
        Clinic c = clinic();
        String tele = visit(c, patient(c), true);
        ResponseEntity<Map> saved = save(c, tele, "video", line("Paracetamol 500 mg"));
        assertThat(teleWarnings(saved, 0)).hasSize(1);
        Map w = teleWarnings(saved, 0).get(0);
        assertThat(w).containsEntry("tier", "hard_stop").containsEntry("requiresDecision", false).containsEntry("resolved", false);
        assertThat((String) w.get("message")).contains("Not on any tele-Rx list");
        ResponseEntity<Map> signed = sign(c, tele);
        assertThat(signed.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(slug(signed)).isEqualTo("TELE_RX_HARD_STOP");
        assertThat(su().queryForObject("SELECT status FROM prescriptions WHERE queue_entry_id = ?::uuid", String.class, tele)).isEqualTo("draft");

        String ordinary = visit(c, patient(c), false);
        assertThat(teleWarnings(save(c, ordinary, null, line("Paracetamol 500 mg")), 0)).isEmpty();
        assertThat(sign(c, ordinary).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── AC1 + AC2: amoxicillin (List A), first consult: blocked on audio, allowed on video ──

    @Test
    void amoxicillinOnAFirstConsultIsBlockedOnAudioAndAllowedOnVideoAndTheSignedPdfSaysTeleconsultationVideoWithTheRegistrationNumber() {
        activate(withTele(LISTS));
        Clinic c = clinic();
        String qe = visit(c, patient(c), true);

        ResponseEntity<Map> audio = save(c, qe, "audio", line("Amoxicillin 500 mg"));
        assertThat(teleWarnings(audio, 0)).singleElement().satisfies(w -> {
            assertThat(w).containsEntry("tier", "hard_stop").containsEntry("requiresDecision", false);
            assertThat(w.get("message")).isEqualTo("Not permitted on audio for a first consult (TPG 2020 List A)");
        });
        assertThat(audio.getBody().get("teleRx")).isEqualTo(Map.of("modality", "audio", "consultType", "first"));
        assertThat(slug(sign(c, qe))).isEqualTo("TELE_RX_HARD_STOP");

        ResponseEntity<Map> video = save(c, qe, "video", line("Amoxicillin 500 mg"));
        assertThat(teleWarnings(video, 0)).isEmpty();
        ResponseEntity<Map> signed = sign(c, qe);
        assertThat(signed.getStatusCode()).as("%s", signed.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(signed.getBody().get("teleRx")).isEqualTo(Map.of("modality", "video", "consultType", "first"));
        assertThat(su().queryForMap("SELECT tele_modality, tele_consult_type FROM prescriptions WHERE queue_entry_id = ?::uuid", qe))
                .containsEntry("tele_modality", "video").containsEntry("tele_consult_type", "first");

        ResponseEntity<byte[]> pdf = exchange("/v1/clinical/prescriptions/" + qe + "/pdf", HttpMethod.GET, authed(c.token()), byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        String text = new String(pdf.getBody(), StandardCharsets.ISO_8859_1);
        String reg = su().queryForObject("SELECT professional_registration_no FROM staff WHERE id = ?::uuid", String.class, c.staff().id().toString());
        assertThat(text).contains("Teleconsultation \\(video\\)").contains("Reg. no: " + reg); // PDF string escapes the brackets
        // an ordinary prescription's PDF carries no such line
        String ordinary = visit(c, patient(c), false);
        assertThat(save(c, ordinary, null, line("Paracetamol 500 mg")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c, ordinary).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(exchange("/v1/clinical/prescriptions/" + ordinary + "/pdf", HttpMethod.GET, authed(c.token()), byte[].class).getBody(),
                StandardCharsets.ISO_8859_1)).doesNotContain("Teleconsultation");
    }

    // ── AC3: prohibited, any teleconsult, no override ──

    @Test
    void alprazolamIsBlockedOnAnyTeleconsultAndANamedOverrideDoesNotLiftIt() {
        activate(withTele(LISTS));
        Clinic c = clinic();
        String qe = visit(c, patient(c), true);
        Map<String, Object> alp = line("Alprazolam 0.25 mg");
        Map<String, Object> withOverride = line("Alprazolam 0.25 mg");
        withOverride.put("overrides", List.of(Map.of("kind", "tele_rx", "reasonCode", "documentation_confirmed", "matched", "alprazolam")));
        assertThat(save(c, qe, "video", withOverride).getStatusCode()).as("tele_rx is not an overridable kind").isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> saved = save(c, qe, "video", alp);
        assertThat(teleWarnings(saved, 0)).singleElement().satisfies(w -> {
            assertThat(w).containsEntry("tier", "hard_stop").containsEntry("resolved", false);
            assertThat((String) w.get("message")).contains("Prohibited");
            assertThat((List) w.get("reasonOptions")).as("nothing to decide on").isEmpty();
        });
        assertThat(slug(sign(c, qe))).isEqualTo("TELE_RX_HARD_STOP");
        // a POST decision on the warning is refused too
        Map item = (Map) ((List) saved.getBody().get("items")).get(0);
        Map w = teleWarnings(saved, 0).get(0);
        ResponseEntity<Map> decide = exchange("/v1/clinical/prescriptions/" + qe + "/items/" + item.get("id") + "/decisions", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("warningKey", w.get("warningKey"), "reasonCode", "documentation_confirmed")), Map.class);
        assertThat(decide.getStatusCode()).as("%s", decide.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(slug(decide)).isEqualTo("REASON_NOT_ALLOWED");
        // removing the line clears the stop
        assertThat(sign(c, qe).getStatusCode().is4xxClientError()).isTrue();
        assertThat(save(c, qe, "video", line("Paracetamol 500 mg")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c, qe).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── AC4: a follow-up allows List B (and List A on audio); a first consult does not ──

    @Test
    void aFollowUpOfAPatientTheDoctorAlreadySignedForAllowsListBAndListAOnAudioButAFirstConsultDoesNot() {
        activate(withTele(LISTS));
        Clinic c = clinic();
        String patient = patient(c);
        String first = visit(c, patient, true);
        assertThat(teleWarnings(save(c, first, "video", line("t60lb 5 mg")), 0)).as("List B on a first consult").hasSize(1);
        assertThat(save(c, first, "video", line("Paracetamol 500 mg")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c, first).getStatusCode()).isEqualTo(HttpStatus.OK);
        // Opus #2: a signed TELECONSULT Rx is not a prior consult; only an in-person one (TPG 2020) makes the next a follow-up
        String inPerson = visit(c, patient, false);
        assertThat(save(c, inPerson, null, line("Paracetamol 500 mg")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c, inPerson).getStatusCode()).isEqualTo(HttpStatus.OK);

        String followUp = visit(c, patient, true);
        ResponseEntity<Map> b = save(c, followUp, "audio", line("t60lb 5 mg"), line("Amoxicillin 500 mg"));
        assertThat(b.getBody().get("teleRx")).isEqualTo(Map.of("modality", "audio", "consultType", "follow_up"));
        assertThat(teleWarnings(b, 0)).as("List B on a follow-up").isEmpty();
        assertThat(teleWarnings(b, 1)).as("List A on a follow-up, audio").isEmpty();
        assertThat(sign(c, followUp).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT tele_consult_type FROM prescriptions WHERE queue_entry_id = ?::uuid", String.class, followUp)).isEqualTo("follow_up");

        // another patient of the same doctor is a first consult; so is the same patient with a different doctor's history (none signed here)
        String other = visit(c, patient(c), true);
        assertThat(teleWarnings(save(c, other, "audio", line("t60lb 5 mg")), 0)).hasSize(1);
        // the doctor cannot declare a follow-up: the field does not exist and the type is derived
        ResponseEntity<Map> forged = exchange("/v1/clinical/prescriptions/" + other, HttpMethod.PATCH, authedJsonBody(c.token(),
                Map.of("items", List.of(line("t60lb 5 mg")), "teleModality", "video", "consultType", "follow_up")), Map.class);
        assertThat(teleWarnings(forged, 0)).as("a client-sent consultType is ignored").hasSize(1);
        // a bad modality is a 400, not a pass
        assertThat(save(c, other, "telepathy", line("Paracetamol 500 mg")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── Opus gate #2: a chain of teleconsults never unlocks List B ──

    @Test
    void aChainOfSignedTeleconsultsNeverMakesTheNextOneAFollowUp() {
        activate(withTele(LISTS));
        Clinic c = clinic();
        String patient = patient(c);
        for (int n = 0; n < 2; n++) {
            String earlier = visit(c, patient, true);
            assertThat(save(c, earlier, "video", line("Paracetamol 500 mg")).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(sign(c, earlier).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<Map> next = save(c, visit(c, patient, true), "audio", line("t60lb 5 mg"));
        assertThat(next.getBody().get("teleRx")).isEqualTo(Map.of("modality", "audio", "consultType", "first"));
        assertThat(teleWarnings(next, 0)).as("List B still blocked").hasSize(1);
    }

    // ── Opus gate #1: an undeclared modality is unknown = audio, never video ──

    @Test
    void anUndeclaredModalityIsTreatedAsAudioSoListAIsBlockedOnAFirstConsult() {
        activate(withTele(LISTS));
        Clinic c = clinic();
        ResponseEntity<Map> r = save(c, visit(c, patient(c), true), null, line("Amoxicillin 500 mg"));
        assertThat(((Map) r.getBody().get("teleRx")).get("modality")).isNull();
        assertThat(teleWarnings(r, 0)).as("List A needs video on a first consult").hasSize(1);
    }

    // ── Opus gate #3 + #13: AYUSH lines are still checked against the Prohibited list; a refusal is audited without drug text ──

    @Test
    void anAyushLineNamingAProhibitedMedicineIsStoppedAndTheRefusalIsAuditedWithoutDrugText() {
        activate(withTele(LISTS));
        Clinic c = clinic();
        String qe = visit(c, patient(c), true);
        Map<String, Object> homeo = new HashMap<>(Map.of("drugName", "Alprazolam 30C", "lineKind", "homeopathic",
                "remedy", new HashMap<>(Map.of("name", "Alprazolam", "potency", "30C", "form", "pellets", "repetition", "twice daily"))));
        ResponseEntity<Map> saved = save(c, qe, "video", homeo);
        assertThat(teleWarnings(saved, 0)).singleElement().satisfies(w -> assertThat(w).containsEntry("tier", "hard_stop"));
        assertThat(slug(sign(c, qe))).isEqualTo("TELE_RX_HARD_STOP");
        // the refusal rolled the sign back, yet its audit row (own transaction) is there: rx id, modality and list reason, no drug text
        List<Map<String, Object>> rows = su().queryForList("SELECT after::text AS after FROM audit_log WHERE tenant_id = ? AND action = 'clinical.tele_rx_hard_stop'", c.tenant().id());
        assertThat(rows).hasSize(1);
        assertThat((String) rows.get(0).get("after")).contains("video", "prohibited").doesNotContainIgnoringCase("alprazolam");
    }

    // ── AC6: a new CSO-activated version applies to new teleconsult prescriptions only; a signed one keeps its record ──

    @Test
    void anActivatedVersionNeverReEvaluatesASignedTeleRxButAppliesToTheNextOne() {
        activate(withTele(LISTS));
        Clinic c = clinic();
        String before = visit(c, patient(c), true);
        assertThat(save(c, before, "video", line("Amoxicillin 500 mg")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c, before).getStatusCode()).isEqualTo(HttpStatus.OK);

        List<Item> v2 = new ArrayList<>(LISTS);
        v2.removeIf(i -> "amoxicillin".equals(i.value()));
        v2.add(t("prohibited", "amoxicillin")); // synthetic change: the CSO moved it
        activate(withTele(v2));

        ResponseEntity<Map> reread = exchange("/v1/clinical/prescriptions/" + before, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(teleWarnings(reread, 0)).as("signed under the earlier version: unchanged").isEmpty();
        String after = visit(c, patient(c), true);
        assertThat(teleWarnings(save(c, after, "video", line("Amoxicillin 500 mg")), 0)).singleElement()
                .satisfies(w -> assertThat((String) w.get("message")).contains("Prohibited"));
    }

    // ── content upload is validated at the trust boundary ──

    @Test
    void aTeleRxBundleWithAnUnknownListOrNoMatchKindIsRefusedAndTheListsMapToTheEntryKind() {
        String op = operator();
        ResponseEntity<Map> bad = upload(op, withTele(List.of(t("list_z", "paracetamol"))));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(bad.getBody().get("type"))).endsWith("BUNDLE_INVALID");
        ResponseEntity<Map> noKind = upload(op, withTele(List.of(new Item("list_o", "paracetamol", null, null))));
        assertThat(noKind.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        ResponseEntity<Map> ok = upload(op, withTele(LISTS));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT count(*) FROM safety_dictionary_entries WHERE version_id = ?::uuid AND kind = 'tele_rx_category'",
                Integer.class, ok.getBody().get("versionId"))).isEqualTo(4);
    }

    // ── tenancy: one clinic's context never leaks to another ──

    @Test
    void aTeleconsultInOneClinicDoesNotMakeAnotherClinicsVisitATeleconsult() {
        activate(withTele(LISTS));
        Clinic a = clinic();
        Clinic b = clinic();
        save(a, visit(a, patient(a), true), "audio", line("Amoxicillin 500 mg"));
        String other = visit(b, patient(b), false);
        ResponseEntity<Map> r = save(b, other, "audio", line("Amoxicillin 500 mg"));
        assertThat(r.getBody().get("teleRx")).isNull();
        assertThat(teleWarnings(r, 0)).isEmpty();
    }
}
