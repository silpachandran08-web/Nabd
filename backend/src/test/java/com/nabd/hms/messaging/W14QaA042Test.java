package com.nabd.hms.messaging;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-A wave 14: independent checks of FEF-042 (patient language packs, backend side). See reports/auto-w14-qa-a.md A042-*. */
@SuppressWarnings({"unchecked", "rawtypes"})
@ExtendWith(OutputCaptureExtension.class)
class W14QaA042Test extends ApiTestBase {

    private static final List<String> NEW = List.of("hi-Latn", "ta", "ml", "bn");
    private static final AtomicInteger SEQ = new AtomicInteger(42_000_000);
    private static final Pattern VAR = Pattern.compile("\\{\\{(\\d+)\\}\\}");
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired NotificationService notifications;
    @Autowired JwtEncoder encoder;

    private record Clinic(SeededTenant t, String owner, String viewer) {
    }

    private static String phone() {
        return "+9194" + String.format("%08d", SEQ.incrementAndGet());
    }

    private static String sha(String phone) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(phone.replaceAll("\\D", "").getBytes(StandardCharsets.UTF_8)));
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String owner = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "q42o" + SEQ.incrementAndGet() + "@a.com", phone(), false));
        UUID vr = seedRole(t.id(), "Viewer", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        return new Clinic(t, owner, loginAndGetAccessToken(seedStaff(t, vr, "q42v" + SEQ.incrementAndGet() + "@a.com", phone(), false)));
    }

    private UUID patient(Clinic c, String ph) {
        UUID id = inTenantTx(c.t().id(), () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1980-01-01','female') RETURNING id",
                UUID.class, c.t().id(), "Meena Iyer", ph));
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'data_processing'),(?,?,'messaging')", c.t().id(), id, c.t().id(), id));
        return id;
    }

    private ResponseEntity<Map> put(String token, UUID patient, String language) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("language", language);
        m.put("channel", "whatsapp");
        m.put("categories", Map.of());
        m.put("caregivers", List.of());
        return exchange("/v1/patients/" + patient + "/notification-preferences", HttpMethod.PUT, authedJsonBody(token, m), Map.class);
    }

    // ---- A042-01 / 02 ----
    @Test
    void a01_a02_catalogueIsCompleteAndMetaValid() throws Exception {
        List<Map<String, Object>> rows = su.queryForList("SELECT key, language, body, example_values, slot_types FROM template_catalogue");
        Map<String, Map<String, Map<String, Object>>> byKey = new LinkedHashMap<>();
        for (var r : rows) {
            byKey.computeIfAbsent((String) r.get("key"), k -> new LinkedHashMap<>()).put((String) r.get("language"), r);
        }
        List<String> problems = new ArrayList<>();
        for (var e : byKey.entrySet()) {
            Map<String, Object> en = e.getValue().get("en");
            if (en == null) continue;
            int slots = vars((String) en.get("body")).size();
            for (String lang : NEW) {
                Map<String, Object> r = e.getValue().get(lang);
                if (r == null) {
                    problems.add(e.getKey() + " missing " + lang);
                    continue;
                }
                String body = (String) r.get("body");
                List<Integer> v = vars(body);
                if (v.size() != slots) problems.add(e.getKey() + "/" + lang + " slot count " + v.size() + " vs " + slots);
                for (int i = 0; i < v.size(); i++) if (v.get(i) != i + 1) problems.add(e.getKey() + "/" + lang + " variables out of order " + v);
                if (Pattern.compile("\\}\\}\\s*\\{\\{").matcher(body).find()) problems.add(e.getKey() + "/" + lang + " adjacent variables");
                if (body.trim().startsWith("{{") || body.trim().endsWith("}}")) problems.add(e.getKey() + "/" + lang + " variable at start or end");
                if (body.length() > 1024) problems.add(e.getKey() + "/" + lang + " too long");
                if (java.util.Arrays.asList((String[]) ((java.sql.Array) r.get("example_values")).getArray()).size() != slots) problems.add(e.getKey() + "/" + lang + " example count");
                if (!java.util.Arrays.equals((String[]) ((java.sql.Array) r.get("slot_types")).getArray(), (String[]) ((java.sql.Array) en.get("slot_types")).getArray())) problems.add(e.getKey() + "/" + lang + " slot types differ");
                if (body.isBlank() || body.equals(en.get("body"))) problems.add(e.getKey() + "/" + lang + " blank or untranslated");
            }
        }
        assertThat(problems).as("catalogue problems (English keys: %d)", byKey.size()).isEmpty();
        for (String lang : NEW) {
            assertThat(rows.stream().filter(r -> lang.equals(r.get("language"))).count()).as(lang).isEqualTo(byKey.entrySet().stream().filter(e -> e.getValue().containsKey("en")).count());
        }
    }

    private static List<Integer> vars(String body) {
        List<Integer> out = new ArrayList<>();
        Matcher m = VAR.matcher(body);
        while (m.find()) out.add(Integer.parseInt(m.group(1)));
        return out;
    }

    // ---- A042-03 ----
    @Test
    void a03_deskPutAcceptsTheFourNewLanguagesAndRejectsOthers() {
        Clinic c = clinic();
        Clinic other = clinic();
        UUID p = patient(c, phone());
        for (String lang : NEW) {
            ResponseEntity<Map> r = put(c.owner(), p, lang);
            assertThat(r.getStatusCode()).as(lang).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody()).containsEntry("language", lang);
            assertThat(exchange("/v1/patients/" + p + "/notification-preferences", HttpMethod.GET, authed(c.viewer()), Map.class).getBody()).containsEntry("language", lang);
        }
        for (String bad : List.of("xx", "TA", "ta-IN", "hi_Latn", "hi-latn", "", "bn ")) {
            assertThat(put(c.owner(), p, bad).getStatusCode()).as("'" + bad + "'").isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(put(c.viewer(), p, "ta").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put(other.owner(), p, "ta").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su.queryForObject("SELECT language FROM patient_notification_preferences WHERE patient_id = ?", String.class, p)).isEqualTo("bn");
        // idempotent: same value again does not bump the version
        Object v1 = put(c.owner(), p, "ml").getBody().get("version");
        assertThat(put(c.owner(), p, "ml").getBody().get("version")).isEqualTo(v1);
        String audit = su.queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'patient.notification_preferences_changed' ORDER BY created_at DESC LIMIT 1", String.class, c.t().id());
        assertThat(audit).contains("ml").doesNotContain("Meena");
    }

    // ---- A042-04 ----
    @Test
    void a04_edgeHouseholdPatchSetsAllMembersAndIsTenantBound() throws Exception {
        Clinic c = clinic();
        Clinic other = clinic();
        String ph = phone();
        UUID a = patient(c, ph), b = patient(c, ph);
        String edge = InternalTestTokens.mint(encoder, "patient-access-edge", c.t().id());
        String path = "/internal/v1/tenants/" + c.t().id() + "/households/" + sha(ph) + "/notification-preferences";
        for (String lang : NEW) {
            ResponseEntity<Map> r = exchange(path, HttpMethod.PATCH, authedJsonBody(edge, Map.of("language", lang)), Map.class);
            assertThat(r.getStatusCode()).as(lang).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody()).containsEntry("language", lang);
        }
        assertThat(su.queryForList("SELECT language FROM patient_notification_preferences WHERE patient_id IN (?, ?)", String.class, a, b)).containsOnly("bn");
        assertThat(exchange(path, HttpMethod.PATCH, authedJsonBody(edge, Map.of("language", "fr")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/internal/v1/tenants/" + c.t().id() + "/households/not-a-hash/notification-preferences", HttpMethod.PATCH, authedJsonBody(edge, Map.of("language", "ta")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        String otherEdge = InternalTestTokens.mint(encoder, "patient-access-edge", other.t().id());
        assertThat(exchange(path, HttpMethod.PATCH, authedJsonBody(otherEdge, Map.of("language", "ta")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(path.replace(c.t().id().toString(), other.t().id().toString()), HttpMethod.PATCH, authedJsonBody(otherEdge, Map.of("language", "ta")), Map.class).getStatusCode()).as("number not in the other clinic").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(path, HttpMethod.PATCH, authedJsonBody(c.owner(), Map.of("language", "ta")), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(su.queryForList("SELECT language FROM patient_notification_preferences WHERE patient_id IN (?, ?)", String.class, a, b)).containsOnly("bn");
    }

    // ---- A042-05 ----
    @Test
    void a05_nextReminderUsesThePickedLanguage_fallsBackToEnglishWithALogLine(CapturedOutput output) {
        Clinic c = clinic();
        UUID t = c.t().id();
        for (String lang : List.of("en", "ml", "bn")) {
            inTenantTx(t, () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                    + "VALUES (?, 'appt_reminder_24h', ?, ?, 'UTILITY', 'Clinic', 'Message', 3, 'approved')", t, "m_" + UUID.randomUUID().toString().replace("-", ""), lang));
        }
        // ta exists but is only queued (not approved by Meta yet)
        inTenantTx(t, () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'appt_reminder_24h', ?, 'ta', 'UTILITY', 'Clinic', 'Message', 3, 'queued')", t, "m_" + UUID.randomUUID().toString().replace("-", "")));
        UUID ml = patient(c, phone()), bn = patient(c, phone()), ta = patient(c, phone());
        put(c.owner(), ml, "ml");
        put(c.owner(), bn, "bn");
        put(c.owner(), ta, "ta");
        assertThat(notifications.claim(remind(t, ml, "k-ml")).language()).isEqualTo("ml");
        assertThat(notifications.claim(remind(t, bn, "k-bn")).language()).isEqualTo("bn");
        assertThat(notifications.claim(remind(t, ta, "k-ta")).language()).as("unapproved Tamil falls back").isEqualTo("en");
        assertThat(output.getAll()).contains("template language fallback: appt_reminder_24h has no approved 'ta' version").doesNotContain("Meena");
        // a PUT of only another field later does not forget the language: re-read
        assertThat(exchange("/v1/patients/" + ml + "/notification-preferences", HttpMethod.GET, authed(c.owner()), Map.class).getBody()).containsEntry("language", "ml");
    }

    private UUID remind(UUID t, UUID patient, String key) {
        return inTenantTx(t, () -> notifications.request(new NotificationRequest(NotificationPurpose.APPT_REMINDER_24H, "appointment", UUID.randomUUID(), patient,
                null, null, List.of("Meena", "12 March", "10:30"), null, null, Instant.now().plusSeconds(3600), key)).requestId());
    }

    // ---- A042-06 ----
    @Test
    void a06_instantiateTemplatesInTheNewLanguages() {
        SeededTenant t = seedTenant();
        String op = platformLoginAndGetAccessToken(seedOperator("q42-" + UUID.randomUUID() + "@nabd.health", "implementation", false));
        String path = "/internal/v1/tenants/" + t.id() + "/templates:instantiate";
        int perLang = su.queryForObject("SELECT count(*) FROM template_catalogue WHERE language = 'ta'", Integer.class);
        assertThat(perLang).isGreaterThan(0);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(op, Map.of("languages", List.of("xx"))), Map.class).getStatusCode().is4xxClientError()).as("unknown language refused").isTrue();
        ResponseEntity<Map> r = exchange(path, HttpMethod.POST, authedJsonBody(op, Map.of("languages", List.of("ta", "ml", "bn"))), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.getBody().get("submitted")).as("3 languages x catalogue keys").isEqualTo(3 * perLang);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(op, Map.of("languages", List.of("ta"))), Map.class).getStatusCode()).as("replay is refused as already instantiated").isEqualTo(HttpStatus.CONFLICT);
        // a clinic user may not instantiate
        String owner = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "q42x" + SEQ.incrementAndGet() + "@a.com", phone(), false));
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(owner, Map.of("languages", List.of("ta"))), Map.class).getStatusCode().is4xxClientError()).isTrue();
    }
}
