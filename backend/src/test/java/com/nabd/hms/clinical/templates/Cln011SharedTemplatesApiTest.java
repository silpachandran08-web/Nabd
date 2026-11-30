package com.nabd.hms.clinical.templates;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-011: clinic-shared note templates (approvers only), smart phrases (personal over clinic) and clinical settings
 * resolved doctor > clinic > Nabd, with audit (actor, before, after), the field-names-only event, idempotent retries and
 * tenant isolation.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
class Cln011SharedTemplatesApiTest extends ApiTestBase {

    private static final String TPL = "/v1/clinical/note-templates";
    private static final String PHR = "/v1/clinical/smart-phrases";
    private static final String SET = "/v1/clinical/settings";

    /** approver: full access incl. clinical:approve; doctor: clinical edit, no approve, no setup; owner: setup + clinical edit, no approve. */
    private record Fx(SeededTenant tenant, SeededStaff approver, String approverToken, String doctorToken, SeededStaff doctor,
                      String ownerToken) {
    }

    private Fx fixture(String tag) {
        SeededTenant t = seedTenant();
        UUID full = seedFullAccessRole(t.id());
        UUID doc = seedRole(t.id(), "Doctor " + tag, false, new ModuleGrant("clinical", true, true, true, true, false, false, false),
                new ModuleGrant("queue", true, true, true, false, false, false, false));
        UUID own = seedRole(t.id(), "Owner no approve " + tag, false, fullGrant("setup"),
                new ModuleGrant("clinical", true, true, true, true, false, false, false));
        String n = String.valueOf(Math.abs(t.id().hashCode() % 100000));
        SeededStaff a = seedStaff(t, full, "c11a" + tag + "@a.com", "+9196011" + pad(n), false);
        SeededStaff d = seedStaff(t, doc, "c11d" + tag + "@a.com", "+9196012" + pad(n), false);
        SeededStaff o = seedStaff(t, own, "c11o" + tag + "@a.com", "+9196013" + pad(n), false);
        return new Fx(t, a, loginAndGetAccessToken(a), loginAndGetAccessToken(d), d, loginAndGetAccessToken(o));
    }

    private static String pad(String n) {
        return "00000".substring(n.length()) + n;
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private ResponseEntity<Map> clinicTemplate(String token, String name) {
        return exchange(TPL, HttpMethod.POST, authedJsonBody(token, Map.of("name", name, "scope", "clinic",
                "specialtyCode", "general", "subjective", "Fever for .", "plan", "Paracetamol as advised",
                "sections", Map.of("history", "No travel"))), Map.class);
    }

    // AC1 + AC6 + AC5 -------------------------------------------------------------------------------------------------

    @Test
    void aClinicTemplateIsSharedWithEveryDoctorButOnlyApproversChangeIt() {
        Fx f = fixture("s");
        ResponseEntity<Map> created = clinicTemplate(f.approverToken(), "Fever visit");
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody()).containsEntry("scope", "clinic").containsEntry("specialtyCode", "general");
        assertThat(created.getBody().get("sections")).isEqualTo(Map.of("history", "No travel"));
        String id = (String) created.getBody().get("id");

        // a doctor's own template is listed before the clinic one, and stays invisible to other doctors
        assertThat(exchange(TPL, HttpMethod.POST, authedJsonBody(f.doctorToken(), Map.of("name", "Mine")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<Map> seen = exchange(TPL, HttpMethod.GET, authed(f.doctorToken()), List.class).getBody();
        assertThat(seen).extracting(m -> m.get("scope")).containsExactly("personal", "clinic");
        assertThat((List<Map>) exchange(TPL, HttpMethod.GET, authed(f.approverToken()), List.class).getBody())
                .extracting(m -> m.get("name")).containsExactly("Fever visit");
        assertThat((List<Map>) exchange(TPL + "?scope=clinic&specialty=general", HttpMethod.GET, authed(f.doctorToken()), List.class).getBody())
                .extracting(m -> m.get("id")).containsExactly(id);

        // non-approvers (a doctor, and an owner-style role without clinical:approve) get 403 APPROVE_REQUIRED
        for (String token : List.of(f.doctorToken(), f.ownerToken())) {
            ResponseEntity<String> patch = exchange(TPL + "/" + id, HttpMethod.PATCH, authedJsonBody(token, Map.of("plan", "Changed")), String.class);
            assertThat(patch.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(patch.getBody()).contains("APPROVE_REQUIRED");
            assertThat(exchange(TPL + "/" + id, HttpMethod.DELETE, authed(token), String.class).getBody()).contains("APPROVE_REQUIRED");
            assertThat(clinicTemplate(token, "Not allowed").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }

        ResponseEntity<Map> edited = exchange(TPL + "/" + id, HttpMethod.PATCH,
                authedJsonBody(f.approverToken(), Map.of("plan", "Paracetamol 500 mg if needed")), Map.class);
        assertThat(edited.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(edited.getBody()).containsEntry("subjective", "Fever for .").containsEntry("scope", "clinic");

        // AC5: actor, before and after on the audit row
        Map<String, Object> audit = su().queryForMap("SELECT actor_id, actor_type, before->>'plan' AS b, after->>'plan' AS a FROM audit_log "
                + "WHERE tenant_id = ? AND action = 'note_template.updated' AND entity_id = ?", f.tenant().id(), UUID.fromString(id));
        assertThat(audit.get("actor_id")).isEqualTo(f.approver().id());
        assertThat(audit).containsEntry("actor_type", "staff").containsEntry("b", "Paracetamol as advised")
                .containsEntry("a", "Paracetamol 500 mg if needed");
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'note_template.created'",
                Integer.class, f.tenant().id())).isEqualTo(2);
    }

    // AC2 ------------------------------------------------------------------------------------------------------------

    @Test
    void aPersonalPhraseOverridesTheClinicPhraseAndBadCodesAre422() {
        Fx f = fixture("p");
        assertThat(exchange(PHR + "/.fev", HttpMethod.PUT, authedJsonBody(f.approverToken(),
                Map.of("text", "Clinic fever wording", "scope", "clinic")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> denied = exchange(PHR + "/.fev", HttpMethod.PUT, authedJsonBody(f.doctorToken(),
                Map.of("text", "Hijack", "scope", "clinic")), String.class);
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(denied.getBody()).contains("APPROVE_REQUIRED");
        assertThat(exchange(PHR + "/.fev", HttpMethod.PUT, authedJsonBody(f.doctorToken(), Map.of("text", "My fever wording")), Map.class)
                .getBody()).containsEntry("scope", "personal");

        List<Map> items = (List<Map>) exchange(PHR, HttpMethod.GET, authed(f.doctorToken()), Map.class).getBody().get("items");
        assertThat(items).extracting(m -> m.get("scope") + ":" + m.get("text"))
                .containsExactly("personal:My fever wording", "clinic:Clinic fever wording");
        List<Map> approverItems = (List<Map>) exchange(PHR, HttpMethod.GET, authed(f.approverToken()), Map.class).getBody().get("items");
        assertThat(approverItems).extracting(m -> m.get("text")).containsExactly("Clinic fever wording");

        for (String bad : List.of("fev", ".f", ".FEV", ".fev-1", ".abcdefghijklm")) {
            ResponseEntity<String> r = exchange(PHR + "/" + bad, HttpMethod.PUT, authedJsonBody(f.doctorToken(), Map.of("text", "x")), String.class);
            assertThat(r.getStatusCode().value()).as(bad).isEqualTo(422);
            assertThat(r.getBody()).contains("CODE_INVALID");
        }
        assertThat(exchange(PHR + "/.bp", HttpMethod.PUT, authedJsonBody(f.doctorToken(), Map.of("text", " ")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // a repeated PUT with the same text is a no-op: no second audit row
        exchange(PHR + "/.fev", HttpMethod.PUT, authedJsonBody(f.doctorToken(), Map.of("text", "My fever wording")), Map.class);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND entity_type = 'smart_phrase'",
                Integer.class, f.tenant().id())).isEqualTo(2);
    }

    // AC4 + AC5 + event ----------------------------------------------------------------------------------------------

    @Test
    void settingsResolveDoctorOverClinicOverNabd() {
        Fx f = fixture("c");
        Map<String, Object> start = exchange(SET, HttpMethod.GET, authed(f.doctorToken()), Map.class).getBody();
        assertThat(start).containsEntry("consultMinutes", 15).containsEntry("defaultFollowUpDays", 7);
        assertThat((Map) start.get("source")).containsEntry("consultMinutes", "nabd");

        ResponseEntity<Map> clinic = exchange(SET + "/clinic", HttpMethod.PATCH, authedJsonBody(f.ownerToken(),
                Map.of("consultMinutes", 10, "noteSections", List.of("plan", "subjective", "assessment"))), Map.class);
        assertThat(clinic.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(clinic.getBody()).containsEntry("consultMinutes", 10)
                .containsEntry("noteSections", List.of("subjective", "assessment", "plan"));

        Map<String, Object> doc = exchange(SET, HttpMethod.GET, authed(f.doctorToken()), Map.class).getBody();
        assertThat(doc).containsEntry("consultMinutes", 10).containsEntry("noteSections", List.of("subjective", "assessment", "plan"));
        assertThat((Map) doc.get("source")).containsEntry("consultMinutes", "clinic").containsEntry("noteSections", "clinic");

        exchange(SET + "/me", HttpMethod.PATCH, authedJsonBody(f.doctorToken(), Map.of("consultMinutes", 20)), Map.class);
        Map<String, Object> mine = exchange(SET, HttpMethod.GET, authed(f.doctorToken()), Map.class).getBody();
        assertThat(mine).containsEntry("consultMinutes", 20).containsEntry("noteSections", List.of("subjective", "assessment", "plan"));
        assertThat((Map) mine.get("source")).containsEntry("consultMinutes", "doctor").containsEntry("noteSections", "clinic");
        assertThat(exchange(SET + "?level=clinic", HttpMethod.GET, authed(f.ownerToken()), Map.class).getBody())
                .containsEntry("consultMinutes", 10);
        // another doctor (the approver) is untouched by the first doctor's override
        assertThat(exchange(SET, HttpMethod.GET, authed(f.approverToken()), Map.class).getBody()).containsEntry("consultMinutes", 10);

        // permissions and validation
        assertThat(exchange(SET + "/clinic", HttpMethod.PATCH, authedJsonBody(f.doctorToken(), Map.of("consultMinutes", 30)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(SET + "/clinic", HttpMethod.PATCH, authedJsonBody(f.ownerToken(), Map.of("consultMinutes", 500)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(SET + "/clinic", HttpMethod.PATCH, authedJsonBody(f.ownerToken(), Map.of("noteSections", List.of())), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(SET + "/clinic", HttpMethod.PATCH, authedJsonBody(f.ownerToken(), Map.of("colour", "red")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // AC5: audit row with actor, before and after
        Map<String, Object> audit = su().queryForMap("SELECT actor_type, before::text AS b, after->>'consultMinutes' AS a FROM audit_log "
                + "WHERE tenant_id = ? AND action = 'clinical_settings.clinic_changed'", f.tenant().id());
        assertThat(audit).containsEntry("actor_type", "staff").containsEntry("b", "{}").containsEntry("a", "10");
        assertThat(su().queryForObject("SELECT actor_id FROM audit_log WHERE tenant_id = ? AND action = 'clinical_settings.doctor_changed'",
                UUID.class, f.tenant().id())).isEqualTo(f.doctor().id());

        // event: field names only, never values or text
        List<String> payloads = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? "
                + "AND event_type = 'clinical.settings.changed.v1' ORDER BY id", String.class, f.tenant().id());
        assertThat(payloads).hasSize(2);
        Map<String, Object> first = readJson(payloads.get(0));
        assertThat(first).containsEntry("level", "clinic").containsEntry("tenantId", f.tenant().id().toString());
        assertThat((List<Object>) first.get("fields")).containsExactlyInAnyOrder("consultMinutes", "noteSections");
        assertThat(first.keySet()).isSubsetOf(Set.of("tenantId", "level", "doctorId", "fields", "version"));
        assertThat(readJson(payloads.get(1))).containsEntry("level", "doctor").containsEntry("doctorId", f.doctor().id().toString());
    }

    // idempotency ------------------------------------------------------------------------------------------------------

    @Test
    void retriedWritesApplyOnce() {
        Fx f = fixture("i");
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("name", "Retry me", "scope", "clinic");
        ResponseEntity<Map> one = exchange(TPL, HttpMethod.POST, authedJsonBodyWithHeader(f.approverToken(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> two = exchange(TPL, HttpMethod.POST, authedJsonBodyWithHeader(f.approverToken(), "Idempotency-Key", key, body), Map.class);
        assertThat(two.getBody().get("id")).isEqualTo(one.getBody().get("id"));
        assertThat(two.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(exchange(TPL, HttpMethod.GET, authed(f.approverToken()), List.class).getBody()).hasSize(1);

        String pk = UUID.randomUUID().toString();
        for (int i = 0; i < 2; i++) {
            assertThat(exchange(SET + "/clinic", HttpMethod.PATCH, authedJsonBodyWithHeader(f.ownerToken(), "Idempotency-Key", pk,
                    Map.of("consultMinutes", 12)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        // a fresh key with the same value changes nothing, so it is not audited or published either
        exchange(SET + "/clinic", HttpMethod.PATCH, authedJsonBody(f.ownerToken(), Map.of("consultMinutes", 12)), Map.class);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND entity_type = 'clinical_settings'",
                Integer.class, f.tenant().id())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'clinical.settings.changed.v1'",
                Integer.class, f.tenant().id())).isEqualTo(1);
    }

    // cross-tenant ------------------------------------------------------------------------------------------------------

    @Test
    void anotherClinicCannotSeeOrChangeTemplatesPhrasesOrSettings() {
        Fx a = fixture("ta");
        Fx b = fixture("tb");
        String tplId = (String) clinicTemplate(a.approverToken(), "A only").getBody().get("id");
        exchange(PHR + "/.fev", HttpMethod.PUT, authedJsonBody(a.approverToken(), Map.of("text", "A wording", "scope", "clinic")), Map.class);
        exchange(SET + "/clinic", HttpMethod.PATCH, authedJsonBody(a.ownerToken(), Map.of("consultMinutes", 10)), Map.class);

        assertThat(exchange(TPL, HttpMethod.GET, authed(b.approverToken()), List.class).getBody()).isEmpty();
        assertThat((List) exchange(PHR, HttpMethod.GET, authed(b.approverToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange(SET, HttpMethod.GET, authed(b.doctorToken()), Map.class).getBody()).containsEntry("consultMinutes", 15);
        assertThat(exchange(TPL + "/" + tplId, HttpMethod.PATCH, authedJsonBody(b.approverToken(), Map.of("name", "Taken")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(TPL + "/" + tplId, HttpMethod.DELETE, authed(b.approverToken()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // B writing the same code creates B's own row; A's text is unchanged
        exchange(PHR + "/.fev", HttpMethod.PUT, authedJsonBody(b.approverToken(), Map.of("text", "B wording", "scope", "clinic")), Map.class);
        assertThat((List<Map>) exchange(PHR, HttpMethod.GET, authed(a.doctorToken()), Map.class).getBody().get("items"))
                .extracting(m -> m.get("text")).containsExactly("A wording");

        // RLS: with B's context and no tenant predicate, none of A's rows are visible
        for (String table : List.of("note_templates", "smart_phrases", "clinical_settings")) {
            Integer seenByB = inTenantTx(b.tenant().id(), () -> jdbc.queryForObject(
                    "SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, a.tenant().id()));
            Integer seenByA = inTenantTx(a.tenant().id(), () -> jdbc.queryForObject(
                    "SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, a.tenant().id()));
            assertThat(seenByB).as(table).isZero();
            assertThat(seenByA).as(table).isEqualTo(1);
        }
    }

    // AC3: timed ---------------------------------------------------------------------------------------------------------

    @Test
    void aTemplateAndTwoPhrasesCompleteANoteInUnderSixtySeconds() {
        Fx f = fixture("t");
        clinicTemplate(f.approverToken(), "Fever visit");
        exchange(PHR + "/.fev", HttpMethod.PUT, authedJsonBody(f.approverToken(), Map.of("text", "Fever 3 days, no rash", "scope", "clinic")), Map.class);
        exchange(PHR + "/.adv", HttpMethod.PUT, authedJsonBody(f.doctorToken(), Map.of("text", "Fluids and rest; review in 3 days")), Map.class);

        long t0 = System.nanoTime();
        // what the consult screen does: load templates, phrases and settings, apply the template, expand two phrases
        Map tpl = (Map) exchange(TPL + "?scope=clinic", HttpMethod.GET, authed(f.doctorToken()), List.class).getBody().get(0);
        List<Map> phrases = (List<Map>) exchange(PHR, HttpMethod.GET, authed(f.doctorToken()), Map.class).getBody().get("items");
        Map settings = exchange(SET, HttpMethod.GET, authed(f.doctorToken()), Map.class).getBody();
        String subjective = expand((String) tpl.get("subjective") + " .fev ", phrases);
        String plan = expand(tpl.get("plan") + ". .adv ", phrases);
        Duration took = Duration.ofNanos(System.nanoTime() - t0);

        assertThat(subjective).contains("Fever 3 days, no rash").doesNotContain(".fev");
        assertThat(plan).contains("Fluids and rest; review in 3 days");
        assertThat((List) settings.get("noteSections")).contains("subjective", "plan");
        assertThat(took).isLessThan(Duration.ofSeconds(60));
    }

    /** Same rule as the staff-web expandPhrase: a code followed by a space expands; personal wins (it is listed first). */
    private static String expand(String text, List<Map> phrases) {
        String out = text;
        for (Map p : phrases) { // personal is listed first, so it replaces the code before the clinic phrase can
            out = out.replace(p.get("code") + " ", p.get("text") + " ");
        }
        return out;
    }

    private Map<String, Object> readJson(String json) {
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }
}
