package com.nabd.hms.messaging;

import com.nabd.hms.common.CatalogueTemplates;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-012: starter template catalogue (16 keys x EN/HI/KN/TE, plus ACC-024 queue_paused (EN only)), instantiate endpoint, background submission, saga step. */
class TemplateCatalogueApiTest extends ApiTestBase {

    private static final String LIST = "/v1/setup/whatsapp-templates";

    @Autowired
    private TemplateLint lint;
    @Autowired
    private CatalogueSubmissionJob job;
    @Autowired
    private CatalogueTemplates catalogueTemplates;

    @Test
    void everyCatalogueTemplatePassesPhiLintMetaRulesAndRendersWithNoVariableLeft() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT key, language, category, body, example_values, slot_types FROM template_catalogue ORDER BY key, language");
        assertThat(rows).hasSize(271); // ACC-022: + queue_reassigned en + 4 langs; COM-058: complaint_ack + complaint_status in en, hi-Latn, ta, ml, bn (+10); V5390 (FEF-042): +24 = six later templates x 4 languages; COM-047: visit_intake_offer en; CLN-058: teleconsult_confirmed + teleconsult_join + teleconsult_hold_expired (en only); CLN-049: photo_followup_due + photo_followup_visit_due (en only); FEF-042: all 30 keys in hi-Latn, ta, ml, bn (+120); FIN-030: estimate_ready en/hi/kn/te; FIN-021: deposit_refunded en/hi/kn/te; PHL-015: rx_balance_ready; COM-043: appt_nudge; COM-044: package_session_nudge, package_grace; FEF-041: kn/te for those three and hi/kn/te for queue_paused; PHL-043: lab_fasting
        assertThat(rows.stream().map(r -> r.get("key")).distinct()).hasSize(39);
        assertThat(rows.stream().map(r -> r.get("language")).distinct()).containsExactlyInAnyOrder("en", "hi", "kn", "te", "hi-Latn", "ta", "ml", "bn");
        for (Map<String, Object> r : rows) {
            String body = (String) r.get("body");
            List<String> examples = strings(r.get("example_values"));
            List<String> types = strings(r.get("slot_types"));
            String id = r.get("key") + "/" + r.get("language");
            List<TemplateLint.Slot> slots = new java.util.ArrayList<>();
            for (int i = 0; i < types.size(); i++) {
                slots.add(new TemplateLint.Slot(i + 1, types.get(i)));
            }
            assertThat(lint.lint(body, slots)).as(id).isEmpty();                        // COM-014: no diagnosis, drug or result text
            assertThat(TemplateRules.checkBody(body, examples)).as(id).isEqualTo(types.size()); // Meta's syntax rules
            String rendered = body;
            for (int i = 0; i < examples.size(); i++) {
                rendered = rendered.replace("{{" + (i + 1) + "}}", examples.get(i));
            }
            assertThat(rendered).as(id).doesNotContain("{{").doesNotContain("}}");
            assertThat(body).as(id).doesNotContainPattern("[\\u200B-\\u200D\\uFEFF]");
            String script = switch ((String) r.get("language")) { // FEF-042: each new pack is in its own script (hi-Latn stays Latin)
                case "ta" -> "[\\u0B80-\\u0BFF]";
                case "ml" -> "[\\u0D00-\\u0D7F]";
                case "bn" -> "[\\u0980-\\u09FF]";
                default -> null;
            };
            if (script != null) {
                assertThat(Pattern.compile(script).matcher(rendered).find()).as(id).isTrue();
            }
            if ("hi-Latn".equals(r.get("language"))) {
                assertThat(Pattern.compile("[\\u0900-\\u097F]").matcher(rendered).find()).as(id).isFalse();
            }
            if ("hi".equals(r.get("language"))) {
                assertThat(Pattern.compile("[\\u0900-\\u097F]").matcher(rendered).find()).as(id).isTrue(); // Devanagari survives the database
            }
        }
        assertThat(rows.stream().filter(r -> "otp_login".equals(r.get("key"))).map(r -> r.get("category")).distinct()).containsExactly("AUTHENTICATION");
    }

    @Test
    void defaultLanguagesFollowTheMarket() {
        assertThat(TemplateCatalogueService.defaultLanguages("IN", null)).containsExactly("en", "hi");
        assertThat(TemplateCatalogueService.defaultLanguages("IN", "kn")).containsExactly("en", "hi", "kn");
        assertThat(TemplateCatalogueService.defaultLanguages("IN", "te")).containsExactly("en", "hi", "te");
        assertThat(TemplateCatalogueService.defaultLanguages("IN", "ta")).containsExactly("en", "hi");
        assertThat(TemplateCatalogueService.defaultLanguages("SA", "kn")).containsExactly("en");
        assertThat(TemplateCatalogueService.defaultLanguages("QA", null)).containsExactly("en");
    }

    @Test
    void instantiateQueuesTheCatalogueThenTheBackgroundJobSubmitsItAndOwnersSeeStatus() {
        SeededTenant tenant = seedTenant();
        String op = platformLoginAndGetAccessToken(seedOperator("cat-" + UUID.randomUUID() + "@nabd.health", "implementation", false));
        String path = "/internal/v1/tenants/" + tenant.id() + "/templates:instantiate";

        ResponseEntity<Map> resp = exchange(path, HttpMethod.POST, authedJsonBody(op, Map.of("languages", List.of("en", "hi"))), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(resp.getBody().get("submitted")).isEqualTo(67); // COM-058: + complaint_ack, complaint_status EN; COM-047: + visit_intake_offer EN; CLN-058: + 3 teleconsult templates EN; CLN-049: + photo_followup_due, photo_followup_visit_due EN; PHL-031: + refill_reminder, refill_visit_reminder, refill_ready EN/HI; FIN-030: + estimate_ready EN/HI; FIN-021: + deposit_refunded EN/HI; PHL-015: + rx_balance_ready EN/HI; PHL-043: + lab_fasting EN/HI; COM-044: + 2 package templates x EN/HI; FEF-041: queue_paused in HI

        String owner = ownerToken(tenant);
        List<Map<String, Object>> queued = exchange(LIST, HttpMethod.GET, authed(owner), List.class).getBody();
        assertThat(queued).hasSize(67).allMatch(t -> "catalogue".equals(t.get("source")) && "queued".equals(t.get("status")));
        assertThat(queued).allMatch(t -> ("Test Clinic " + tenant.slug()).equals(t.get("headerText"))); // NB-198: header = clinic name

        for (int i = 0; i < 300 && stillQueued(tenant); i++) {
            job.runOnce(); // paced: perRun templates per run, shared with whatever else is queued
        }
        List<Map<String, Object>> done = exchange(LIST, HttpMethod.GET, authed(owner), List.class).getBody();
        assertThat(done).hasSize(67).allMatch(t -> "approved".equals(t.get("status"))); // LoggingWhatsAppClient auto-approves
        assertThat(done.stream().map(t -> t.get("language")).distinct()).containsExactlyInAnyOrder("en", "hi");
        assertThat(done.stream().map(t -> t.get("key")).distinct()).hasSize(39);

        // the second call is refused; bad input and a clinic token are refused
        ResponseEntity<Map> again = exchange(path, HttpMethod.POST, authedJsonBody(op, Map.of("languages", List.of("en"))), Map.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody().get("code")).isEqualTo("ALREADY_INSTANTIATED");
        SeededTenant other = seedTenant();
        assertThat(exchange("/internal/v1/tenants/" + other.id() + "/templates:instantiate", HttpMethod.POST,
                authedJsonBody(op, Map.of("languages", List.of("fr"))), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(exchange("/internal/v1/tenants/" + other.id() + "/templates:instantiate", HttpMethod.POST,
                authedJsonBody(owner, Map.of("languages", List.of("en"))), Map.class).getStatusCode().is2xxSuccessful()).isFalse();
    }

    @Test
    void aTenantNeverSeesAnotherTenantsCatalogueRows() {
        SeededTenant a = seedTenant();
        SeededTenant b = seedTenant();
        catalogueTemplates.instantiateDefaults(a.id(), "SA");
        assertThat(exchange(LIST, HttpMethod.GET, authed(ownerToken(b)), List.class).getBody()).isEmpty();
        assertThat(exchange(LIST, HttpMethod.GET, authed(ownerToken(a)), List.class).getBody()).hasSize(39);
    }

    @Test
    void provisioningInstantiatesTheDefaultsForTheMarketAndARetryDoesNotDuplicate() {
        String token = platformLoginAndGetAccessToken(seedOperator("cat-prov-" + UUID.randomUUID() + "@nabd.health", "super_admin", false));
        String slug = "cat-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<Map> created = exchange("/v1/platform/provisioning-jobs", HttpMethod.POST, authedJsonBody(token, Map.of(
                "tenantSlug", slug, "tenantName", "Test Clinic " + slug, "region", "IN", "ownerEmail", "owner-" + slug + "@nabd.health",
                "ownerName", "Test Owner", "ownerMobile", "+9198765" + String.format("%05d", Math.abs(slug.hashCode() % 100000)),
                "brandName", "Test Brand " + slug, "path", "self_serve")), Map.class);
        String jobId = (String) created.getBody().get("id");
        Map<String, Object> last = null;
        for (int i = 0; i < 6; i++) {
            last = exchange("/v1/platform/provisioning-jobs/" + jobId + "/advance", HttpMethod.POST, authed(token), Map.class).getBody();
        }
        assertThat(last.get("status")).isEqualTo("done");
        UUID tenantId = UUID.fromString((String) last.get("createdTenantId"));
        assertThat(inTenantTx(tenantId, () -> jdbc.queryForObject("SELECT count(*) FROM whatsapp_templates WHERE catalogue_key IS NOT NULL", Integer.class)))
                .isEqualTo(67); // COM-058: + complaint_ack, complaint_status EN; COM-047: + visit_intake_offer EN; CLN-058: + 3 teleconsult templates EN; PHL-031: refill_reminder, refill_visit_reminder, refill_ready EN + HI; FIN-030: estimate_ready EN + HI; FIN-021: deposit_refunded EN + HI; PHL-015: rx_balance_ready EN + HI; PHL-043: lab_fasting EN + HI; India: EN + HI; FEF-041 queue_paused has HI too; COM-044 added 2 package templates (the clinic's state language is not recorded yet)
        assertThat(catalogueTemplates.instantiateDefaults(tenantId, "IN")).isZero();
    }

    private static List<String> strings(Object sqlArray) {
        try {
            return List.of((String[]) ((java.sql.Array) sqlArray).getArray());
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean stillQueued(SeededTenant t) {
        return inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT count(*) FROM whatsapp_templates WHERE status = 'queued'", Integer.class)) > 0;
    }

    private String ownerToken(SeededTenant tenant) {
        UUID roleId = seedFullAccessRole(tenant.id());
        return loginAndGetAccessToken(seedStaff(tenant, roleId, "o" + UUID.randomUUID().toString().substring(0, 8) + "@a.com",
                "+9198" + (10000000 + (int) (Math.random() * 89999999)), false));
    }

    @Autowired
    private CatalogueTopUpJob topUp;

    @Test
    void aClinicThatInstantiatedEarlierGetsRowsTheCatalogueGainedLater_andOnlyInItsOwnLanguages_andOnlyOnce() { // FEF-041
        org.springframework.jdbc.core.JdbcTemplate su = new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource());
        SeededTenant t = seedTenant();
        SeededTenant empty = seedTenant(); // never instantiated: the top-up leaves it alone
        inTenantTx(t.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status, catalogue_key, catalogue_version, purpose) "
                + "VALUES (?, 'old_one', ?, 'en', 'UTILITY', 'Clinic', 'Hello there.', 0, 'approved', 'old_one', 1, 'p')", t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String key = "w19_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        for (String lang : List.of("en", "hi")) {
            su.update("INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES (?, ?, 'UTILITY', 'Hello {{1}}, your visit is confirmed.', ARRAY['Asha']::text[], ARRAY['patient_first_name']::text[], 'p')", key, lang);
        }
        topUp.runFor(t.id(), t.slug()); // this clinic only: a whole-database run would queue rows for every other test's clinic and starve the submission test
        topUp.runFor(empty.id(), empty.slug());
        List<Map<String, Object>> rows = inTenantTx(t.id(), () -> jdbc.queryForList("SELECT language, status, header_text, param_count FROM whatsapp_templates WHERE catalogue_key = ?", key));
        assertThat(rows).hasSize(1); // en only: the clinic never had hi
        assertThat(rows.get(0)).containsEntry("language", "en").containsEntry("status", "queued").containsEntry("header_text", "Clinic").containsEntry("param_count", 1);
        assertThat(inTenantTx(empty.id(), () -> jdbc.queryForObject("SELECT count(*) FROM whatsapp_templates", Integer.class))).isZero();
        topUp.runFor(t.id(), t.slug());
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT count(*) FROM whatsapp_templates WHERE catalogue_key = ?", Integer.class, key))).isEqualTo(1);
        su.update("DELETE FROM whatsapp_templates WHERE catalogue_key = ?", key); // shared database: leave no queued row for the submission tests
        su.update("DELETE FROM template_catalogue WHERE key = ?", key);
    }
}
