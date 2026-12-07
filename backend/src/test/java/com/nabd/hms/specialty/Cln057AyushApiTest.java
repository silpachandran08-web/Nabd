package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-057: homeopathy long case sections (autosave and restore), remedy and herbal Rx lines, prakriti, panchakarma blocks and the
 * AYUSH rule routing. Drug and remedy words are the story's own acceptance examples, used as test input only; the formulation list
 * is created by the test (no starter content ships).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln057AyushApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 600_000);

    private record Clinic(SeededTenant t, String ownerToken, SeededStaff ayu, String ayuToken, SeededStaff hom, String homToken, String patientId, String visitId) {
    }

    private String phone() {
        return "+9196" + (10000000 + SEQ.incrementAndGet());
    }

    private SeededStaff doctor(SeededTenant t, String tag, String ownerToken, String profile) {
        UUID role = seedRole(t.id(), "Doctor " + tag, false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, true, false, false), new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff d = ClinicianFixture.licensed(seedStaff(t, role, tag + SEQ.incrementAndGet() + "@c57.test", phone(), false));
        assertThat(exchange("/v1/staff/" + d.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", profile)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return d;
    }

    private String patient(String token) {
        return (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "C57 Patient", "phone", phone(), "dob", "1985-03-04", "gender", "female")),
                Map.class).getBody().get("id");
    }

    private String checkIn(String ownerToken, String patientId, SeededStaff doctor) {
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("patientId", patientId, "doctorId", doctor.id().toString())),
                Map.class).getBody().get("id");
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c57.test", phone(), false);
        String ownerToken = loginAndGetAccessToken(owner);
        SeededStaff ayu = doctor(t, "ayu", ownerToken, "AYU");
        SeededStaff hom = doctor(t, "hom", ownerToken, "HOM");
        String patientId = patient(ownerToken);
        return new Clinic(t, ownerToken, ayu, loginAndGetAccessToken(ayu), hom, loginAndGetAccessToken(hom), patientId, checkIn(ownerToken, patientId, ayu));
    }

    private ResponseEntity<Map> rx(String token, String visit, Map<String, Object>... items) {
        return exchange("/v1/clinical/prescriptions/" + visit, HttpMethod.PATCH, authedJsonBody(token, Map.of("items", List.of(items))), Map.class);
    }

    private static Map<String, Object> remedyLine(String name, String potency, String form, String repetition) {
        return new HashMap<>(Map.of("drugName", name, "lineKind", "homeopathic",
                "remedy", new HashMap<>(Map.of("name", name, "potency", potency, "form", form, "repetition", repetition))));
    }

    private static Map<String, Object> herbalLine(String formulationId, String dose, String anupana, String timing, String duration) {
        Map<String, Object> herbal = new HashMap<>(Map.of("formulationId", formulationId, "dose", dose, "duration", duration));
        if (anupana != null) herbal.put("anupana", anupana);
        if (timing != null) herbal.put("timing", timing);
        return new HashMap<>(Map.of("drugName", "x", "lineKind", "ayurvedic", "herbal", herbal));
    }

    private String formulation(String token, String name) {
        ResponseEntity<Map> r = exchange("/v1/specialty/ayu/formulations", HttpMethod.POST, authedJsonBody(token, Map.of("name", name, "form", "churna", "classicalRef", "ref")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private ResponseEntity<Map> putSection(Clinic c, String set, Map<String, Object> values) {
        return exchange("/v1/specialty/visits/" + c.visitId() + "/observations/" + set, HttpMethod.PUT,
                authedJsonBody(c.homToken(), Map.of("version", 1, "values", values)), Map.class);
    }

    private static String codeOf(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("code"));
    }

    // AC1: every long-case section is restored; one section's save never touches another

    @Test
    void ac1_homeopathyCaseSectionsAreSavedAsYouGoAndRestored() {
        Clinic c = clinic();
        String visit = checkIn(c.ownerToken(), c.patientId(), c.hom());
        Clinic h = new Clinic(c.t(), c.ownerToken(), c.ayu(), c.ayuToken(), c.hom(), c.homToken(), c.patientId(), visit);
        ResponseEntity<Map> sets = exchange("/v1/specialty/field-sets/hom", HttpMethod.GET, authed(c.homToken()), Map.class);
        assertThat(sets.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sets.getBody().toString()).contains("hom_complaints", "hom_mentals", "hom_generals", "hom_history");

        assertThat(putSection(h, "hom_complaints", Map.of("complaints", List.of(Map.of("complaint", "Headache", "modalities", "worse in the sun, better lying down")))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(putSection(h, "hom_mentals", Map.of("mentals", "weeps easily, wants company")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(putSection(h, "hom_generals", Map.of("generals", "thirstless")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(putSection(h, "hom_history", Map.of("past_history", "measles", "family_history", "diabetes")).getStatusCode()).isEqualTo(HttpStatus.OK);
        // the tab is closed and reopened: a later edit of one section does not disturb the others
        assertThat(putSection(h, "hom_mentals", Map.of("mentals", "weeps easily")).getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> restored = exchange("/v1/specialty/visits/" + visit + "/observations", HttpMethod.GET, authed(c.homToken()), Map.class).getBody();
        String text = restored.toString();
        assertThat((List) restored.get("items")).hasSize(4);
        assertThat(text).contains("worse in the sun", "weeps easily", "thirstless", "measles", "diabetes").doesNotContain("wants company");
        // an unknown field is refused with the schema path
        ResponseEntity<Map> bad = putSection(h, "hom_generals", Map.of("thirst", "x"));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    // AC2: remedy line prints with potency and repetition and has a share link

    @Test
    void ac2_remedyLineIsSignedPrintedAndShared() {
        Clinic c = clinic();
        ResponseEntity<Map> saved = rx(c.ayuToken(), c.visitId(), remedyLine("Pulsatilla", "200c", "globules", "4 pills once weekly x 4"));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> item = (Map<String, Object>) ((List) saved.getBody().get("items")).get(0);
        assertThat(item).containsEntry("lineKind", "homeopathic").containsEntry("drugName", "Pulsatilla").containsEntry("interactionCheck", "not_applicable");
        assertThat((Map) item.get("remedy")).containsEntry("potency", "200C").containsEntry("form", "globules").containsEntry("repetition", "4 pills once weekly x 4");

        assertThat(exchange("/v1/clinical/prescriptions/" + c.visitId() + "/sign", HttpMethod.POST, authed(c.ayuToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<byte[]> pdf = exchange("/v1/clinical/prescriptions/" + c.visitId() + "/pdf", HttpMethod.GET, authed(c.ayuToken()), byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        String text = new String(pdf.getBody(), StandardCharsets.ISO_8859_1);
        assertThat(text).contains("Pulsatilla 200C", "Form: globules", "Repetition: 4 pills once weekly x 4");
        Map<String, Object> header = exchange("/v1/clinical/prescriptions/" + c.visitId() + "/print-header", HttpMethod.GET, authed(c.ayuToken()), Map.class).getBody();
        assertThat(String.valueOf(header.get("qrPayload"))).as("the secure link").isNotBlank();
        // reading it back keeps the line kind
        Map<String, Object> reread = exchange("/v1/clinical/prescriptions/" + c.visitId(), HttpMethod.GET, authed(c.ayuToken()), Map.class).getBody();
        assertThat(((Map) ((List) reread.get("items")).get(0))).containsEntry("lineKind", "homeopathic");
    }

    @Test
    void lineKindRuleIs422WithTheFieldsNamed() {
        Clinic c = clinic();
        String f = formulation(c.ayuToken(), "Triphala churna " + SEQ.incrementAndGet());
        Map<String, Object> allopathicWithRemedy = new HashMap<>(Map.of("drugName", "Amoxicillin", "remedy", Map.of("name", "A", "potency", "30C", "form", "f", "repetition", "r")));
        Map<String, Object> noRemedy = new HashMap<>(Map.of("drugName", "x", "lineKind", "homeopathic"));
        Map<String, Object> badPotency = remedyLine("Pulsatilla", "99Z", "globules", "once");
        Map<String, Object> noRepetition = remedyLine("Pulsatilla", "30C", "globules", " ");
        Map<String, Object> coded = remedyLine("Pulsatilla", "30C", "globules", "once");
        coded.put("drugId", "some-drug");
        Map<String, Object> noHerbal = new HashMap<>(Map.of("drugName", "x", "lineKind", "ayurvedic"));
        Map<String, Object> unknownFormulation = herbalLine(UUID.randomUUID().toString(), "5 g", null, null, "30 days");
        Map<String, Object> noDose = herbalLine(f, " ", null, null, "30 days");
        Map<String, Object> herbalOnHomeopathic = remedyLine("Pulsatilla", "30C", "globules", "once");
        herbalOnHomeopathic.put("herbal", Map.of("formulationId", f, "dose", "5 g", "duration", "1 day"));
        for (Map<String, Object> line : List.of(allopathicWithRemedy, noRemedy, badPotency, noRepetition, coded, noHerbal, unknownFormulation, noDose, herbalOnHomeopathic)) {
            ResponseEntity<Map> r = rx(c.ayuToken(), c.visitId(), line);
            assertThat(r.getStatusCode()).as("%s", line).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(codeOf(r)).as("%s", line).isEqualTo("LINE_KIND_FIELDS");
        }
        assertThat(((List) rx(c.ayuToken(), c.visitId(), noRemedy).getBody().get("fields"))).containsExactly("remedy");
        Map<String, Object> unknownKind = new HashMap<>(Map.of("drugName", "x", "lineKind", "surgical"));
        assertThat(rx(c.ayuToken(), c.visitId(), unknownKind).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // AC3: prakriti mix stored on the patient and shown on later visits

    @Test
    void ac3_prakritiMixIsComputedStoredAndShownLater() {
        Clinic c = clinic();
        List<String> answers = new ArrayList<>();
        for (int i = 0; i < 9; i++) answers.add("V");
        for (int i = 0; i < 7; i++) answers.add("P");
        for (int i = 0; i < 4; i++) answers.add("K");
        String url = "/v1/specialty/patients/" + c.patientId() + "/attributes/prakriti";
        ResponseEntity<Map> saved = exchange(url, HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("answers", answers)), Map.class);
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody()).containsEntry("vata", 45).containsEntry("pitta", 35).containsEntry("kapha", 20);

        checkIn(c.ownerToken(), c.patientId(), c.ayu()); // a later visit
        String attrs = exchange("/v1/specialty/patients/" + c.patientId() + "/attributes", HttpMethod.GET, authed(c.ayuToken()), Map.class).getBody().toString();
        assertThat(attrs).contains("prakriti", "vata=45", "pitta=35", "kapha=20");

        // a client-sent mix that does not follow from the answers is refused; the matching one is accepted; replay is a no-op
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("answers", answers, "result", Map.of("vata", 10, "pitta", 10, "kapha", 80))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("answers", answers, "result", Map.of("vata", 45, "pitta", 35, "kapha", 20))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM specialty_patient_attribute_events WHERE key = 'prakriti'", Integer.class))).isEqualTo(1);
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("answers", List.of("X"))), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // a doctor without the Ayurveda profile cannot write it
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(c.homToken(), Map.of("answers", answers)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void prakritiScoreAlwaysAddsTo100() {
        for (int v = 0; v <= 7; v++) {
            for (int p = 0; p <= 7 - v; p++) {
                List<String> a = new ArrayList<>();
                for (int i = 0; i < v; i++) a.add("V");
                for (int i = 0; i < p; i++) a.add("P");
                for (int i = 0; i < 7 - v - p; i++) a.add("K");
                AyuService.Prakriti r = AyuService.score(a);
                assertThat(r.vata() + r.pitta() + r.kapha()).as("%s", a).isEqualTo(100);
            }
        }
    }

    // AC4: herbal line fields are structured; formulation comes from the clinic list (tenant-scoped)

    @Test
    void ac4_herbalLineUsesTheClinicFormulationListAndSeparateAnupanaAndTiming() {
        Clinic c = clinic();
        String f = formulation(c.ayuToken(), "Triphala churna");
        assertThat(exchange("/v1/specialty/ayu/formulations", HttpMethod.POST, authedJsonBody(c.ayuToken(), Map.of("name", " triphala CHURNA ", "form", "churna")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        Map<String, Object> list = exchange("/v1/specialty/ayu/formulations", HttpMethod.GET, authed(c.ayuToken()), Map.class).getBody();
        assertThat(list.toString()).contains("Triphala churna", f);

        ResponseEntity<Map> saved = rx(c.ayuToken(), c.visitId(), herbalLine(f, "5 g", "warm water", "at bedtime", "30 days"));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> item = (Map<String, Object>) ((List) saved.getBody().get("items")).get(0);
        assertThat(item).containsEntry("lineKind", "ayurvedic").containsEntry("drugName", "Triphala churna");
        assertThat((Map) item.get("herbal")).containsEntry("formulationId", f).containsEntry("formulationName", "Triphala churna").containsEntry("dose", "5 g")
                .containsEntry("anupana", "warm water").containsEntry("timing", "at bedtime").containsEntry("duration", "30 days");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT herbal->>'anupana' FROM prescription_items WHERE line_kind = 'ayurvedic'", String.class))).isEqualTo("warm water");

        // renaming the formulation later does not change the saved line; signing prints the name at the time
        assertThat(exchange("/v1/specialty/ayu/formulations/" + f, HttpMethod.PATCH, authedJsonBody(c.ayuToken(), Map.of("name", "Triphala (renamed)")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + c.visitId() + "/sign", HttpMethod.POST, authed(c.ayuToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String text = new String(exchange("/v1/clinical/prescriptions/" + c.visitId() + "/pdf", HttpMethod.GET, authed(c.ayuToken()), byte[].class).getBody(), StandardCharsets.ISO_8859_1);
        assertThat(text).contains("Triphala churna", "Dose: 5 g", "Anupana: warm water", "Timing: at bedtime", "Duration: 30 days");

        // another clinic neither sees nor can use it; a deactivated one is refused
        Clinic other = clinic();
        assertThat(exchange("/v1/specialty/ayu/formulations", HttpMethod.GET, authed(other.ayuToken()), Map.class).getBody().toString()).doesNotContain(f);
        assertThat(rx(other.ayuToken(), other.visitId(), herbalLine(f, "5 g", null, null, "30 days")).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        String g = formulation(other.ayuToken(), "Ashwagandha");
        assertThat(exchange("/v1/specialty/ayu/formulations/" + g, HttpMethod.PATCH, authedJsonBody(other.ayuToken(), Map.of("active", false)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rx(other.ayuToken(), other.visitId(), herbalLine(g, "5 g", null, null, "30 days")).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(exchange("/v1/specialty/ayu/formulations", HttpMethod.GET, authed(other.ayuToken()), Map.class).getBody().toString()).doesNotContain("Ashwagandha");
        assertThat(exchange("/v1/specialty/ayu/formulations?includeInactive=true", HttpMethod.GET, authed(other.ayuToken()), Map.class).getBody().toString()).contains("Ashwagandha");
        // the owner holds no Ayurveda profile: no list, no write
        assertThat(exchange("/v1/specialty/ayu/formulations", HttpMethod.GET, authed(c.ownerToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // AC5: panchakarma block of 14 days

    @Test
    void ac5_panchakarmaDayMarkedAttendedLeavesEightDaysAndSchedulesTomorrowsReminder() {
        Clinic c = clinic();
        ResponseEntity<Map> started = exchange("/v1/specialty/ayu/panchakarma", HttpMethod.POST, authedJsonBody(c.ayuToken(),
                Map.of("patientId", c.patientId(), "name", "Panchakarma 14 days", "totalDays", 14)), Map.class);
        assertThat(started.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String block = (String) started.getBody().get("id");
        assertThat(started.getBody()).containsEntry("daysRemaining", 14).containsEntry("attendedCount", 0).containsEntry("status", "active");
        assertThat((List) started.getBody().get("days")).hasSize(14);
        String day1 = String.valueOf(started.getBody().get("startDate"));

        String url = "/v1/specialty/ayu/panchakarma/" + block + "/days/6";
        ResponseEntity<Map> marked = exchange(url, HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("attended", true, "therapistNote", "tolerated well")), Map.class);
        assertThat(marked.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(marked.getBody()).containsEntry("daysRemaining", 8).containsEntry("attendedCount", 1);
        assertThat(String.valueOf(marked.getBody().get("nextReminderOn"))).isEqualTo(java.time.LocalDate.parse(day1).plusDays(1).toString()); // started today, so tomorrow
        assertThat(((List<Map>) marked.getBody().get("days")).get(5)).containsEntry("attended", true).containsEntry("therapistNote", "tolerated well");

        // replay: same state; un-attending is refused; a day outside the block is 404
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("attended", true, "therapistNote", "tolerated well")), Map.class).getBody()).containsEntry("attendedCount", 1);
        ResponseEntity<Map> undo = exchange(url, HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("attended", false)), Map.class);
        assertThat(undo.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(codeOf(undo)).isEqualTo("DAY_ALREADY_ATTENDED");
        assertThat(exchange("/v1/specialty/ayu/panchakarma/" + block + "/days/15", HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("attended", true)), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // the last day completes the block and leaves no reminder
        ResponseEntity<Map> last = exchange("/v1/specialty/ayu/panchakarma/" + block + "/days/14", HttpMethod.PUT, authedJsonBody(c.ayuToken(), Map.of("attended", true)), Map.class);
        assertThat(last.getBody()).containsEntry("status", "completed").containsEntry("daysRemaining", 0);
        assertThat(last.getBody().get("nextReminderOn")).isNull();

        List<Map> listed = (List<Map>) exchange("/v1/specialty/ayu/patients/" + c.patientId() + "/panchakarma", HttpMethod.GET, authed(c.ayuToken()), Map.class).getBody().get("items");
        assertThat(listed).hasSize(1);
        // a clinic that does not own the block sees 404, and the length must be 7, 14 or 21
        Clinic other = clinic();
        assertThat(exchange("/v1/specialty/ayu/panchakarma/" + block + "/days/1", HttpMethod.PUT, authedJsonBody(other.ayuToken(), Map.of("attended", true)), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/specialty/ayu/panchakarma", HttpMethod.POST, authedJsonBody(c.ayuToken(), Map.of("patientId", c.patientId(), "name", "x", "totalDays", 10)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(exchange("/v1/specialty/ayu/patients/" + c.patientId() + "/panchakarma", HttpMethod.GET, authed(c.homToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // AC6: AYUSH lines skip the allopathic checks, the allergy text match still runs

    @Test
    void ac6_ayushLinesStillGetTheAllergyTextMatch() {
        Clinic c = clinic();
        assertThat(exchange("/v1/clinical/patients/" + c.patientId() + "/allergies", HttpMethod.POST,
                authedJsonBody(c.ayuToken(), Map.of("substance", "Honey", "severity", "severe", "reaction", "rash")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String f = formulation(c.ayuToken(), "Chyavanaprasha");
        ResponseEntity<Map> saved = rx(c.ayuToken(), c.visitId(), herbalLine(f, "10 g", "honey", "morning", "30 days"), remedyLine("Pulsatilla", "30C", "globules", "once daily"));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> items = (List<Map>) saved.getBody().get("items");
        List<Map> herbalWarnings = (List<Map>) items.get(0).get("warnings");
        assertThat(herbalWarnings).extracting(w -> w.get("kind")).containsExactly("allergy"); // the anupana matched; nothing else ran
        assertThat(items.get(0)).containsEntry("interactionCheck", "not_applicable");
        assertThat((List) items.get(1).get("warnings")).isEmpty();
        assertThat(exchange("/v1/clinical/prescriptions/" + c.visitId() + "/sign", HttpMethod.POST, authed(c.ayuToken()), Map.class).getStatusCode().is4xxClientError())
                .as("the severe allergy still needs a decision before signing").isTrue();
    }
}
