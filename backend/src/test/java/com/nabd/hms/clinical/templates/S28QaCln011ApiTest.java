package com.nabd.hms.clinical.templates;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S28 QA for CLN-011 (independent of the engineer's Cln011SharedTemplatesApiTest): tenant and doctor isolation incl. guessed ids
 * and codes, RLS at the SQL level, clinical:approve and setup:edit enforcement, partial PATCH, code regex edges, idempotency,
 * resolution order and source, audit rows, event payload vs the schema, and malformed bodies never surfacing as 500.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
class S28QaCln011ApiTest extends ApiTestBase {

    private static final String TPL = "/v1/clinical/note-templates";
    private static final String PHR = "/v1/clinical/smart-phrases";
    private static final String SET = "/v1/clinical/settings";

    /** approver: full access; x, y: doctors without approve; owner: setup + clinical without approve; clin: clinical incl. approve, no setup. */
    private record Fx(SeededTenant tenant, SeededStaff approver, String approverT, SeededStaff x, String xT, SeededStaff y, String yT,
                      String ownerT, String clinT) {
    }

    private Fx fx(String tag) {
        SeededTenant t = seedTenant();
        UUID full = seedFullAccessRole(t.id());
        ModuleGrant clinNoApprove = new ModuleGrant("clinical", true, true, true, true, false, false, false);
        UUID doc = seedRole(t.id(), "QA doctor " + tag, false, clinNoApprove);
        UUID own = seedRole(t.id(), "QA owner " + tag, false, fullGrant("setup"), clinNoApprove);
        UUID clin = seedRole(t.id(), "QA lead " + tag, false, new ModuleGrant("clinical", true, true, true, true, true, false, false));
        String n = String.valueOf(Math.abs(t.id().hashCode() % 100000));
        n = "00000".substring(n.length()) + n;
        SeededStaff a = seedStaff(t, full, "q11a" + tag + "@a.com", "+9196031" + n, false);
        SeededStaff x = seedStaff(t, doc, "q11x" + tag + "@a.com", "+9196032" + n, false);
        SeededStaff y = seedStaff(t, doc, "q11y" + tag + "@a.com", "+9196033" + n, false);
        SeededStaff o = seedStaff(t, own, "q11o" + tag + "@a.com", "+9196034" + n, false);
        SeededStaff c = seedStaff(t, clin, "q11c" + tag + "@a.com", "+9196035" + n, false);
        return new Fx(t, a, loginAndGetAccessToken(a), x, loginAndGetAccessToken(x), y, loginAndGetAccessToken(y),
                loginAndGetAccessToken(o), loginAndGetAccessToken(c));
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private ResponseEntity<Map> post(String token, Map<String, Object> body) {
        return exchange(TPL, HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<String> put(String token, String code, Map<String, Object> body) {
        return exchange(PHR + "/" + code, HttpMethod.PUT, authedJsonBody(token, body), String.class);
    }

    private ResponseEntity<String> patch(String path, String token, Object body) {
        return exchange(path, HttpMethod.PATCH, authedJsonBody(token, body), String.class);
    }

    private Map<String, Object> settings(String token, String query) {
        return exchange(SET + query, HttpMethod.GET, authed(token), Map.class).getBody();
    }

    private int count(String sql, Object... args) {
        return su().queryForObject(sql, Integer.class, args);
    }

    private static Map<String, Object> clinicTpl(String name) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("scope", "clinic");
        m.put("specialtyCode", "ent");
        m.put("subjective", "Sore throat");
        m.put("plan", "Warm saline gargles");
        m.put("tags", List.of("throat"));
        m.put("sections", Map.of("history", "No fever"));
        return m;
    }

    // cross-tenant ------------------------------------------------------------------------------------------------------

    @Test
    void anotherClinicGetsNothingFromGuessedIdsCodesOrDirectSql() {
        Fx a = fx("xa");
        Fx b = fx("xb");
        String clinicId = (String) post(a.approverT(), clinicTpl("A clinic")).getBody().get("id");
        String personalId = (String) post(a.xT(), Map.of("name", "A personal", "plan", "x")).getBody().get("id");
        assertThat(put(a.approverT(), ".sore", Map.of("text", "A clinic phrase", "scope", "clinic")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put(a.xT(), ".mine", Map.of("text", "A personal phrase")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(patch(SET + "/clinic", a.ownerT(), Map.of("consultMinutes", 30)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(patch(SET + "/me", a.xT(), Map.of("defaultFollowUpDays", 3)).getStatusCode()).isEqualTo(HttpStatus.OK);

        for (String id : List.of(clinicId, personalId)) {
            assertThat(patch(TPL + "/" + id, b.approverT(), Map.of("name", "Taken")).getStatusCode()).as(id).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(exchange(TPL + "/" + id, HttpMethod.DELETE, authed(b.approverT()), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThat(exchange(TPL + "?scope=clinic&specialty=ent", HttpMethod.GET, authed(b.approverT()), List.class).getBody()).isEmpty();
        assertThat((List) exchange(PHR, HttpMethod.GET, authed(b.xT()), Map.class).getBody().get("items")).isEmpty();
        Map<String, Object> bClinic = settings(b.ownerT(), "?level=clinic");
        assertThat(bClinic).containsEntry("consultMinutes", 15).containsEntry("defaultFollowUpDays", 7);
        assertThat((Map) bClinic.get("source")).containsEntry("consultMinutes", "nabd");

        // B reusing A's codes writes B's own rows; A is untouched
        assertThat(put(b.approverT(), ".sore", Map.of("text", "B clinic", "scope", "clinic")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put(b.xT(), ".mine", Map.of("text", "B personal")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<Map>) exchange(PHR, HttpMethod.GET, authed(a.xT()), Map.class).getBody().get("items"))
                .extracting(m -> m.get("code") + "=" + m.get("text")).containsExactlyInAnyOrder(".mine=A personal phrase", ".sore=A clinic phrase");
        assertThat(exchange(TPL + "/" + clinicId, HttpMethod.PATCH, authedJsonBody(a.approverT(), Map.of("tags", List.of("t"))), Map.class)
                .getBody()).containsEntry("name", "A clinic");

        // RLS: in B's transaction, A's rows can neither be read, updated, deleted nor inserted for A's tenant
        UUID aTenant = a.tenant().id();
        for (String table : List.of("note_templates", "smart_phrases", "clinical_settings")) {
            int rows = inTenantTx(b.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, aTenant));
            int upd = inTenantTx(b.tenant().id(), () -> jdbc.update("UPDATE " + table + " SET updated_at = now() WHERE tenant_id = ?", aTenant));
            int del = inTenantTx(b.tenant().id(), () -> jdbc.update("DELETE FROM " + table + " WHERE tenant_id = ?", aTenant));
            assertThat(rows + upd + del).as(table).isZero();
        }
        assertThat(count("SELECT count(*) FROM note_templates WHERE tenant_id = ?", aTenant)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM smart_phrases WHERE tenant_id = ?", aTenant)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM clinical_settings WHERE tenant_id = ?", aTenant)).isEqualTo(2);
        assertThatThrownBy(() -> inTenantTx(b.tenant().id(), () -> jdbc.update(
                "INSERT INTO smart_phrases (id, tenant_id, doctor_id, scope, code, text, updated_by) VALUES (?, ?, NULL, 'clinic', '.evil', 'x', ?)",
                UUID.randomUUID(), aTenant, a.approver().id()))).as("RLS WITH CHECK").isNotNull();
        assertThatThrownBy(() -> inTenantTx(b.tenant().id(), () -> jdbc.update(
                "INSERT INTO clinical_settings (id, tenant_id, doctor_id, settings, updated_by) VALUES (?, ?, NULL, '{}'::jsonb, ?)",
                UUID.randomUUID(), aTenant, a.approver().id()))).isNotNull();
    }

    // doctor X vs doctor Y --------------------------------------------------------------------------------------------

    @Test
    void oneDoctorsPersonalTemplatesPhrasesAndSettingsAreInvisibleToAnother() {
        Fx f = fx("xy");
        String xId = (String) post(f.xT(), Map.of("name", "X only", "subjective", "x text")).getBody().get("id");
        assertThat(put(f.xT(), ".hx", Map.of("text", "X wording")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(patch(SET + "/me", f.xT(), Map.of("consultMinutes", 25, "rxPrint", Map.of("language", "kn"))).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(exchange(TPL, HttpMethod.GET, authed(f.yT()), List.class).getBody()).isEmpty();
        assertThat(patch(TPL + "/" + xId, f.yT(), Map.of("name", "Y took it")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(TPL + "/" + xId, HttpMethod.DELETE, authed(f.yT()), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // an approver cannot see or change another doctor's personal template either
        assertThat(patch(TPL + "/" + xId, f.approverT(), Map.of("name", "Approver took it")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List) exchange(PHR, HttpMethod.GET, authed(f.yT()), Map.class).getBody().get("items")).isEmpty();
        assertThat(put(f.yT(), ".hx", Map.of("text", "Y wording")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<Map>) exchange(PHR, HttpMethod.GET, authed(f.xT()), Map.class).getBody().get("items"))
                .extracting(m -> m.get("text")).containsExactly("X wording");

        Map<String, Object> y = settings(f.yT(), "");
        assertThat(y).containsEntry("consultMinutes", 15);
        assertThat((Map) y.get("rxPrint")).containsEntry("language", "en");
        Map<String, Object> x = settings(f.xT(), "");
        assertThat(x).containsEntry("consultMinutes", 25);
        assertThat((Map) x.get("rxPrint")).containsEntry("language", "kn");
        // the clinic view is not affected by a doctor's own setting
        assertThat(settings(f.ownerT(), "?level=clinic")).containsEntry("consultMinutes", 15);
        assertThat(exchange(TPL + "/" + xId, HttpMethod.PATCH, authedJsonBody(f.xT(), Map.of("tags", List.of())), Map.class).getBody())
                .containsEntry("name", "X only");
    }

    // permissions ------------------------------------------------------------------------------------------------------

    @Test
    void clinicBodiesNeedClinicalApproveAndClinicSettingsNeedSetupEdit() {
        Fx f = fx("pm");
        String id = (String) post(f.approverT(), clinicTpl("Shared")).getBody().get("id");
        put(f.approverT(), ".gen", Map.of("text", "Clinic wording", "scope", "clinic"));

        // owner without clinical:approve
        ResponseEntity<Map> create = post(f.ownerT(), clinicTpl("Owner made"));
        assertThat(create.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(create.getBody())).contains("APPROVE_REQUIRED");
        for (Map<String, Object> body : List.of(Map.<String, Object>of("plan", "Owner edit"), Map.<String, Object>of("sections", Map.of("history", "y")),
                Map.<String, Object>of("favourite", true), Map.<String, Object>of("name", "Renamed"))) {
            ResponseEntity<String> r = patch(TPL + "/" + id, f.ownerT(), body);
            assertThat(r.getStatusCode()).as(body.toString()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(r.getBody()).contains("APPROVE_REQUIRED");
        }
        ResponseEntity<String> phrase = put(f.ownerT(), ".gen", Map.of("text", "Owner wording", "scope", "clinic"));
        assertThat(phrase.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(phrase.getBody()).contains("APPROVE_REQUIRED");
        ResponseEntity<String> newPhrase = put(f.ownerT(), ".new", Map.of("text", "Owner wording", "scope", "clinic"));
        assertThat(newPhrase.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // a doctor cannot escalate a template or phrase to clinic scope with a differently-cased scope
        for (String scope : List.of("CLINIC", "Clinic", " clinic")) {
            ResponseEntity<Map> r = post(f.xT(), Map.of("name", "Sneaky " + scope, "scope", scope));
            assertThat(r.getStatusCode().value()).as(scope).isIn(400, 403);
            assertThat(put(f.xT(), ".snk", Map.of("text", "s", "scope", scope)).getStatusCode().value()).as(scope).isIn(400, 403);
        }
        assertThat(count("SELECT count(*) FROM note_templates WHERE tenant_id = ? AND scope = 'clinic'", f.tenant().id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM smart_phrases WHERE tenant_id = ? AND scope = 'clinic'", f.tenant().id())).isEqualTo(1);
        assertThat(exchange(TPL + "/" + id, HttpMethod.PATCH, authedJsonBody(f.approverT(), Map.of("tags", List.of("throat"))), Map.class).getBody())
                .containsEntry("plan", "Warm saline gargles").containsEntry("name", "Shared");

        // a clinical approver without setup:edit can approve clinic templates but not change clinic settings
        assertThat(patch(TPL + "/" + id, f.clinT(), Map.of("plan", "Lead edit")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(patch(SET + "/clinic", f.clinT(), Map.of("consultMinutes", 20)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(patch(SET + "/clinic", f.xT(), Map.of("consultMinutes", 20)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(patch(SET + "/clinic", f.ownerT(), Map.of("consultMinutes", 20)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'clinical_settings.clinic_changed'", f.tenant().id())).isEqualTo(1);
    }

    // partial PATCH ----------------------------------------------------------------------------------------------------

    @Test
    void patchChangesOnlyWhatWasSent() {
        Fx f = fx("pp");
        assertThat(patch(SET + "/clinic", f.ownerT(), Map.of("consultMinutes", 10, "noteSections", List.of("subjective", "plan"),
                "rxPrint", Map.of("language", "ar", "genericFirst", true))).getStatusCode()).isEqualTo(HttpStatus.OK);
        patch(SET + "/clinic", f.ownerT(), Map.of("defaultFollowUpDays", 3));
        patch(SET + "/clinic", f.ownerT(), Map.of("rxPrint", Map.of("genericFirst", false)));
        Map<String, Object> s = settings(f.ownerT(), "?level=clinic");
        assertThat(s).containsEntry("consultMinutes", 10).containsEntry("defaultFollowUpDays", 3)
                .containsEntry("noteSections", List.of("subjective", "plan"));
        assertThat((Map) s.get("rxPrint")).containsEntry("language", "ar").containsEntry("genericFirst", false);
        // null clears one field back to Nabd; the rest stay
        Map<String, Object> cleared = new HashMap<>();
        cleared.put("consultMinutes", null);
        assertThat(patch(SET + "/clinic", f.ownerT(), cleared).getStatusCode()).isEqualTo(HttpStatus.OK);
        s = settings(f.ownerT(), "?level=clinic");
        assertThat(s).containsEntry("consultMinutes", 15).containsEntry("defaultFollowUpDays", 3);
        assertThat((Map) s.get("source")).containsEntry("consultMinutes", "nabd").containsEntry("defaultFollowUpDays", "clinic");
        assertThat(patch(SET + "/clinic", f.ownerT(), Map.of()).getStatusCode().value()).isLessThan(500);
        assertThat(settings(f.ownerT(), "?level=clinic")).containsEntry("defaultFollowUpDays", 3);

        String id = (String) post(f.approverT(), clinicTpl("Throat")).getBody().get("id");
        Map<String, Object> renamed = exchange(TPL + "/" + id, HttpMethod.PATCH, authedJsonBody(f.approverT(), Map.of("name", "Throat v2")), Map.class).getBody();
        assertThat(renamed).containsEntry("name", "Throat v2").containsEntry("subjective", "Sore throat").containsEntry("plan", "Warm saline gargles")
                .containsEntry("specialtyCode", "ent").containsEntry("scope", "clinic").containsEntry("tags", List.of("throat"))
                .containsEntry("sections", Map.of("history", "No fever"));
        Map<String, Object> resec = exchange(TPL + "/" + id, HttpMethod.PATCH, authedJsonBody(f.approverT(),
                Map.of("sections", Map.of("exam", "Tonsils"))), Map.class).getBody();
        assertThat(resec).containsEntry("name", "Throat v2").containsEntry("specialtyCode", "ent").containsEntry("sections", Map.of("exam", "Tonsils"));
        // scope in a PATCH body never moves a template between levels
        exchange(TPL + "/" + id, HttpMethod.PATCH, authedJsonBody(f.approverT(), Map.of("scope", "personal", "name", "Throat v3")), String.class);
        assertThat(su().queryForObject("SELECT scope FROM note_templates WHERE id = ?", String.class, UUID.fromString(id))).isEqualTo("clinic");
    }

    // code regex --------------------------------------------------------------------------------------------------------

    @Test
    void phraseCodesOutsideTheRegexAre422CodeInvalidNever500() {
        Fx f = fx("rx");
        for (String bad : List.of(".FEV", ".Fev", ".f", ".abcdefghijklm", "fev", "f.ev", ".fév", ".١٢", ".fe_v", ".fe-v", "..fe", ".fev.", ".f v")) {
            ResponseEntity<String> r = put(f.xT(), bad, Map.of("text", "x"));
            assertThat(r.getStatusCode().value()).as(bad).isEqualTo(422);
            assertThat(r.getBody()).as(bad).contains("CODE_INVALID");
        }
        for (String good : List.of(".ab", ".a1", ".abcdefghijkl", ".12")) {
            assertThat(put(f.xT(), good, Map.of("text", "ok " + good)).getStatusCode()).as(good).isEqualTo(HttpStatus.OK);
        }
        assertThat(put(f.xT(), ".long", Map.of("text", "a".repeat(2000))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put(f.xT(), ".toolong", Map.of("text", "a".repeat(2001))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(f.xT(), ".none", Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(f.xT(), ".bads", Map.of("text", "x", "scope", "global")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT count(*) FROM smart_phrases WHERE tenant_id = ?", f.tenant().id())).isEqualTo(5);
    }

    // idempotency --------------------------------------------------------------------------------------------------------

    @Test
    void postReplaysByKeyPutIsAnUpsertAndPatchWithAKeyAppliesOnce() {
        Fx f = fx("id");
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("name", "Once", "plan", "p");
        ResponseEntity<Map> one = exchange(TPL, HttpMethod.POST, authedJsonBodyWithHeader(f.xT(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> two = exchange(TPL, HttpMethod.POST, authedJsonBodyWithHeader(f.xT(), "Idempotency-Key", key, body), Map.class);
        assertThat(one.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(two.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(two.getBody().get("id")).isEqualTo(one.getBody().get("id"));
        assertThat(two.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        ResponseEntity<String> reused = exchange(TPL, HttpMethod.POST, authedJsonBodyWithHeader(f.xT(), "Idempotency-Key", key,
                Map.of("name", "Different")), String.class);
        assertThat(reused.getStatusCode().value()).isEqualTo(422);
        assertThat(reused.getBody()).contains("IDEMPOTENCY_KEY_REUSED");
        HttpHeaders noKey = new HttpHeaders();
        noKey.setContentType(MediaType.APPLICATION_JSON);
        noKey.setBearerAuth(f.xT());
        ResponseEntity<String> missing = exchange(TPL, HttpMethod.POST, new HttpEntity<>("{\"name\":\"No key\"}", noKey), String.class);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missing.getBody()).contains("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(count("SELECT count(*) FROM note_templates WHERE tenant_id = ?", f.tenant().id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'note_template.created'", f.tenant().id())).isEqualTo(1);

        for (int i = 0; i < 3; i++) {
            assertThat(put(f.xT(), ".rep", Map.of("text", "Same text")).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(count("SELECT count(*) FROM smart_phrases WHERE tenant_id = ? AND code = '.rep'", f.tenant().id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND entity_type = 'smart_phrase'", f.tenant().id())).isEqualTo(1);

        String pk = UUID.randomUUID().toString();
        for (int i = 0; i < 2; i++) {
            ResponseEntity<Map> r = exchange(SET + "/me", HttpMethod.PATCH, authedJsonBodyWithHeader(f.xT(), "Idempotency-Key", pk,
                    Map.of("consultMinutes", 40)), Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody()).containsEntry("consultMinutes", 40);
        }
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'clinical_settings.doctor_changed'", f.tenant().id())).isEqualTo(1);
    }

    /** Two first writes of the same new code racing each other must not hit uq_smart_phrases_code as a 500. */
    // CLN-011-D4 fixed by the scrum master's fix agent
    @Test
    void concurrentFirstPutsOfOneCodeNever500() throws Exception {
        Fx f = fx("cc");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Integer> statuses = new ArrayList<>();
            for (int round = 0; round < 6; round++) {
                String code = ".race" + round;
                List<Callable<Integer>> calls = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    int n = i;
                    calls.add(() -> put(f.xT(), code, Map.of("text", "Race " + n)).getStatusCode().value());
                }
                for (Future<Integer> fu : pool.invokeAll(calls)) {
                    statuses.add(fu.get());
                }
                assertThat(count("SELECT count(*) FROM smart_phrases WHERE tenant_id = ? AND code = ?", f.tenant().id(), code)).isEqualTo(1);
            }
            assertThat(statuses).as("statuses").allMatch(s -> s < 500);
        } finally {
            pool.shutdownNow();
        }
    }

    // resolution + source -------------------------------------------------------------------------------------------------

    @Test
    void everyFieldResolvesDoctorOverClinicOverNabdWithItsSource() {
        Fx f = fx("rs");
        Map<String, Object> nabd = settings(f.xT(), "");
        assertThat(nabd).containsEntry("consultMinutes", 15).containsEntry("defaultFollowUpDays", 7)
                .containsEntry("noteSections", List.of("subjective", "objective", "assessment", "plan"));
        assertThat((Map) nabd.get("rxPrint")).containsEntry("genericFirst", false).containsEntry("language", "en");
        assertThat(((Map<String, Object>) nabd.get("source")).values()).containsOnly("nabd");
        assertThat(((Map<String, Object>) nabd.get("source")).keySet())
                .containsExactlyInAnyOrder("consultMinutes", "noteSections", "rxPrint.genericFirst", "rxPrint.language", "defaultFollowUpDays");

        patch(SET + "/clinic", f.ownerT(), Map.of("consultMinutes", 10, "rxPrint", Map.of("language", "hi")));
        patch(SET + "/me", f.xT(), Map.of("consultMinutes", 20, "defaultFollowUpDays", 3, "noteSections", List.of("plan")));
        Map<String, Object> r = settings(f.xT(), "");
        assertThat(r).containsEntry("consultMinutes", 20).containsEntry("defaultFollowUpDays", 3).containsEntry("noteSections", List.of("plan"));
        assertThat((Map) r.get("rxPrint")).containsEntry("language", "hi").containsEntry("genericFirst", false);
        assertThat((Map) r.get("source")).containsEntry("consultMinutes", "doctor").containsEntry("defaultFollowUpDays", "doctor")
                .containsEntry("noteSections", "doctor").containsEntry("rxPrint.language", "clinic").containsEntry("rxPrint.genericFirst", "nabd");
        // the clinic view and another doctor ignore x's overrides
        assertThat(settings(f.xT(), "?level=clinic")).containsEntry("consultMinutes", 10).containsEntry("defaultFollowUpDays", 7);
        assertThat(settings(f.yT(), "")).containsEntry("consultMinutes", 10);

        Map<String, Object> clear = new HashMap<>();
        clear.put("consultMinutes", null);
        clear.put("rxPrint", null);
        patch(SET + "/me", f.xT(), clear);
        r = settings(f.xT(), "");
        assertThat(r).containsEntry("consultMinutes", 10);
        assertThat((Map) r.get("source")).containsEntry("consultMinutes", "clinic").containsEntry("rxPrint.language", "clinic");
        clear = new HashMap<>();
        clear.put("consultMinutes", null);
        patch(SET + "/clinic", f.ownerT(), clear);
        assertThat((Map) settings(f.xT(), "").get("source")).containsEntry("consultMinutes", "nabd");
    }

    // audit ---------------------------------------------------------------------------------------------------------------

    @Test
    void everyChangeIsAuditedWithActorBeforeAndAfter() {
        Fx f = fx("au");
        String id = (String) post(f.approverT(), clinicTpl("Audit me")).getBody().get("id");
        patch(TPL + "/" + id, f.approverT(), Map.of("name", "Audit me 2"));
        assertThat(exchange(TPL + "/" + id, HttpMethod.DELETE, authed(f.approverT()), String.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        put(f.xT(), ".au", Map.of("text", "First"));
        put(f.xT(), ".au", Map.of("text", "Second"));
        patch(SET + "/clinic", f.ownerT(), Map.of("consultMinutes", 25));
        patch(SET + "/clinic", f.ownerT(), Map.of("consultMinutes", 30));

        List<Map<String, Object>> rows = su().queryForList("SELECT action, entity_type, actor_id, actor_type, actor_name, before::text AS b, "
                + "after::text AS a FROM audit_log WHERE tenant_id = ? AND entity_type IN ('note_template', 'smart_phrase', 'clinical_settings') ORDER BY id",
                f.tenant().id());
        assertThat(rows).extracting(m -> m.get("action")).containsExactly("note_template.created", "note_template.updated", "note_template.deleted",
                "smart_phrase.created", "smart_phrase.updated", "clinical_settings.clinic_changed", "clinical_settings.clinic_changed");
        for (Map<String, Object> row : rows) {
            assertThat(row.get("actor_type")).isEqualTo("staff");
            assertThat(row.get("actor_id")).as(row.get("action").toString()).isNotNull();
            assertThat((String) row.get("actor_name")).as("actor_name").isNotBlank();
        }
        assertThat(rows.get(0).get("actor_id")).isEqualTo(f.approver().id());
        assertThat((String) rows.get(1).get("b")).contains("Audit me");
        assertThat((String) rows.get(1).get("a")).contains("Audit me 2");
        assertThat((String) rows.get(2).get("b")).contains("Audit me 2");
        assertThat(rows.get(3).get("actor_id")).isEqualTo(f.x().id());
        assertThat((String) rows.get(4).get("b")).contains("First");
        assertThat((String) rows.get(4).get("a")).contains("Second");
        assertThat((String) rows.get(6).get("b")).contains("25");
        assertThat((String) rows.get(6).get("a")).contains("30");
    }

    // event -----------------------------------------------------------------------------------------------------------------

    @Test
    void settingsEventCarriesFieldNamesOnlyAndMatchesTheCatalogueSchema() throws Exception {
        Fx f = fx("ev");
        patch(SET + "/clinic", f.ownerT(), Map.of("consultMinutes", 11, "rxPrint", Map.of("language", "te", "genericFirst", true),
                "noteSections", List.of("plan"), "defaultFollowUpDays", 9));
        patch(SET + "/me", f.xT(), Map.of("defaultFollowUpDays", 4));
        patch(SET + "/me", f.xT(), Map.of("defaultFollowUpDays", 4)); // no change: no event

        Path schemaFile = Path.of("..", "api", "events", "clinical.settings.changed.v1.schema.json");
        Map<String, Object> schema = objectMapper.readValue(Files.readString(schemaFile), Map.class);
        Set<String> allowed = ((Map<String, Object>) schema.get("properties")).keySet();
        List<String> required = (List<String>) schema.get("required");
        List<String> fieldEnum = (List<String>) ((Map) ((Map) ((Map) schema.get("properties")).get("fields")).get("items")).get("enum");

        List<String> payloads = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? "
                + "AND event_type = 'clinical.settings.changed.v1' ORDER BY id", String.class, f.tenant().id());
        assertThat(payloads).hasSize(2);
        for (String p : payloads) {
            Map<String, Object> m = objectMapper.readValue(p, Map.class);
            assertThat(m.keySet()).isSubsetOf(allowed).containsAll(required);
            assertThat((List<String>) m.get("fields")).isSubsetOf(fieldEnum).doesNotHaveDuplicates();
            assertThat(p).doesNotContain("\"te\"").doesNotContain("\"plan\"").doesNotContain("true");
            assertThat(m.values()).noneMatch(v -> v instanceof Map);
        }
        Map<String, Object> first = objectMapper.readValue(payloads.get(0), Map.class);
        assertThat((List<String>) first.get("fields")).containsExactlyInAnyOrder(fieldEnum.toArray(new String[0]));
        assertThat(first).doesNotContainKey("doctorId");
        assertThat(objectMapper.readValue(payloads.get(1), Map.class)).containsEntry("doctorId", f.x().id().toString())
                .containsEntry("fields", List.of("defaultFollowUpDays"));
    }

    // never 500 -------------------------------------------------------------------------------------------------------------

    @Test
    void malformedBodiesAre4xxNever500() {
        Fx f = fx("mf");
        List<Object> settingsBodies = List.of(
                Map.of("noteSections", "plan"), Map.of("noteSections", List.of("Plan")),
                Map.of("noteSections", List.of(1)), Map.of("rxPrint", "en"), Map.of("rxPrint", Map.of("language", 5)),
                Map.of("rxPrint", Map.of("language", "fr")), Map.of("rxPrint", Map.of("genericFirst", "yes")), Map.of("rxPrint", Map.of("colour", 1)),
                Map.of("consultMinutes", "10"), Map.of("consultMinutes", 10.5), Map.of("consultMinutes", 1e12), Map.of("consultMinutes", true),
                Map.of("consultMinutes", 4), Map.of("defaultFollowUpDays", -1), Map.of("defaultFollowUpDays", 366), List.of(1, 2));
        for (Object body : settingsBodies) {
            for (String path : List.of(SET + "/clinic", SET + "/me")) {
                String token = path.endsWith("clinic") ? f.ownerT() : f.xT();
                ResponseEntity<String> r = patch(path, token, body);
                assertThat(r.getStatusCode().value()).as(path + " " + body).isBetween(400, 499);
            }
        }
        for (String raw : List.of("null", "\"x\"", "{", "")) {
            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.APPLICATION_JSON);
            h.setBearerAuth(f.ownerT());
            h.set("Idempotency-Key", UUID.randomUUID().toString());
            assertThat(exchange(SET + "/clinic", HttpMethod.PATCH, new HttpEntity<>(raw, h), String.class).getStatusCode().value()).as(raw).isBetween(400, 499);
        }
        Map<String, Object> nullLang = new HashMap<>();
        nullLang.put("language", null);
        assertThat(patch(SET + "/clinic", f.ownerT(), Map.of("rxPrint", nullLang)).getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, String> thirteen = new LinkedHashMap<>();
        for (int i = 0; i < 13; i++) thirteen.put("s" + i, "v");
        List<Map<String, Object>> tplBodies = List.of(
                Map.of("name", "a", "sections", Map.of("Bad Key", "v")), Map.of("name", "a", "sections", thirteen),
                Map.of("name", "a", "sections", "text"), Map.of("name", "a", "sections", Map.of("history", Map.of("x", 1))),
                Map.of("name", "a", "specialtyCode", "!!"), Map.of("name", "a", "scope", "global"), Map.of("name", "a", "tags", "x"),
                Map.of("name", "a", "sections", Map.of("x".repeat(41), "v")), Map.of("name", "   "), Map.of("plan", "no name"));
        for (Map<String, Object> body : tplBodies) {
            assertThat(post(f.approverT(), body).getStatusCode().value()).as(body.toString()).isBetween(400, 499);
        }
        String id = (String) post(f.xT(), Map.of("name", "Mine")).getBody().get("id");
        for (Map<String, Object> body : tplBodies) {
            assertThat(patch(TPL + "/" + id, f.xT(), body).getStatusCode().value()).as("PATCH " + body).isLessThan(500);
        }
        assertThat(patch(TPL + "/" + UUID.randomUUID(), f.xT(), Map.of("name", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(patch(TPL + "/not-a-uuid", f.xT(), Map.of("name", "x")).getStatusCode().value()).isBetween(400, 404);
        assertThat(exchange(TPL + "?scope=nonsense", HttpMethod.GET, authed(f.xT()), String.class).getStatusCode().value()).isBetween(200, 499);
        assertThat(exchange(TPL + "?specialty=%21%21", HttpMethod.GET, authed(f.xT()), String.class).getStatusCode().value()).isBetween(200, 499);
    }

    /** CLN-011-D1: noteSections containing null hits List.of(..).containsAll(null) in ClinicalSettingsRules.sections -> NPE -> 500. */
    // CLN-011-D1 fixed by the scrum master's fix agent
    @Test
    void nullInsideNoteSectionsIs400() {
        Fx f = fx("nl");
        List<Object> withNull = new ArrayList<>();
        withNull.add(null);
        List<Object> mixed = new ArrayList<>(List.of("plan"));
        mixed.add(null);
        for (List<Object> v : List.of(withNull, mixed)) {
            assertThat(patch(SET + "/clinic", f.ownerT(), Map.of("noteSections", v)).getStatusCode().value()).as("clinic " + v).isEqualTo(400);
            assertThat(patch(SET + "/me", f.xT(), Map.of("noteSections", v)).getStatusCode().value()).as("me " + v).isEqualTo(400);
        }
    }

    /** A NUL character in free text is refused by Postgres; it must come back 400, not an unmapped integrity 500. */
    // CLN-011-D5 fixed by the scrum master's fix agent
    @Test
    void nulCharacterInTextIs4xx() {
        Fx f = fx("nu");
        assertThat(put(f.xT(), ".nul", Map.of("text", "a\u0000b")).getStatusCode().value()).as("phrase").isBetween(400, 499);
        assertThat(post(f.xT(), Map.of("name", "n", "plan", "a\u0000b")).getStatusCode().value()).as("template text").isBetween(400, 499);
        assertThat(post(f.xT(), Map.of("name", "n2", "sections", Map.of("history", "a\u0000b"))).getStatusCode().value()).as("template section").isBetween(400, 499);
    }

    /** CLN-011-D6: the committed generated spec (OpenApiSpecApiTest's source of truth) lacks every new CLN-011 path. */
    @Disabled("CLN-011-D6 open")
    @Test
    void committedCoreSpecListsTheNewPaths() throws Exception {
        String core = Files.readString(Path.of("..", "api", "openapi", "core.yaml"));
        for (String p : List.of("/v1/clinical/smart-phrases:", "/v1/clinical/smart-phrases/{code}:", "/v1/clinical/settings:",
                "/v1/clinical/settings/clinic:", "/v1/clinical/settings/me:")) {
            assertThat(core).as(p).contains("  " + p);
        }
    }
}
