package com.nabd.hms.consent;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.Jcs;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.consent.api.ConsentArtefacts;
import com.nabd.hms.consent.internal.ConsentDb;
import com.nabd.hms.consent.internal.ConsentMigrateMain;
import com.nabd.hms.consent.internal.ConsentSigner;
import com.nabd.hms.consent.internal.ConsentStore;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IDC-040: the consent plane against a real Postgres with its own roles and Flyway (as Idc033), driven through ConsentArtefactService and the
 * HTTP read APIs. The consent tables are read with the superuser to prove what was stored. Passwords are throwaway test values.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Idc040ConsentApiTest extends ApiTestBase {

    private static final String OWNER_PW = "t_" + UUID.randomUUID();
    private static final String RUNTIME_PW = "t_" + UUID.randomUUID();
    private static final JdbcTemplate SU = new JdbcTemplate(superuserDataSource());
    private static final JsonMapper JSON = new JsonMapper();

    static {
        try {
            String sql = Files.readString(Path.of("../infra/db/bootstrap-consent-roles.sql"))
                    .replace(":'consent_owner_pw'", "'" + OWNER_PW + "'").replace(":'exchange_pw'", "'" + RUNTIME_PW + "'");
            SU.execute(sql);
            ConsentMigrateMain.migrate(superuserDataSource().getUrl(), "nabd_consent_owner", OWNER_PW, "filesystem:../db/consent/migrations");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void consentPlane(DynamicPropertyRegistry r) {
        r.add("app.consent.db.url", () -> superuserDataSource().getUrl());
        r.add("app.consent.db.user", () -> "nabd_exchange");
        r.add("app.consent.db.password", () -> RUNTIME_PW);
        r.add("app.consent.db.pool-size", () -> "12");
    }

    @AfterAll
    static void cleanUp() {
        // leave the shared container as other suites expect it: no consent schema and no consent roles
        SU.execute("DROP OWNED BY nabd_exchange CASCADE");
        SU.execute("DROP OWNED BY nabd_consent_owner CASCADE");
        SU.execute("DROP ROLE nabd_consent_owner");
        SU.execute("DROP ROLE nabd_exchange");
    }

    @Autowired ConsentArtefactService service;
    @Autowired ConsentStore store;
    @Autowired ConsentDb consentDb;
    @Autowired ConsentSigner signer;

    private record Clinic(SeededTenant t, UUID staff, String token) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff st = seedStaff(t, seedFullAccessRole(t.id()), "i40-" + UUID.randomUUID() + "@a.com", "+9197" + String.format("%08d", 10_000_000 + (int) (Math.random() * 80_000_000)), false);
        return new Clinic(t, st.id(), loginAndGetAccessToken(st));
    }

    private <T> T as(Clinic c, Supplier<T> work) {
        return inTenantTx(c.t().id(), work);
    }

    private ConsentArtefacts.RequestCmd cmd(Clinic provider, List<String> categories) {
        return new ConsentArtefacts.RequestCmd(UUID.randomUUID(), provider.t().id(), "continuity_of_care", categories, Instant.now().plus(30, ChronoUnit.DAYS), false, null, "VIEW", null, null);
    }

    private ConsentArtefacts.Created request(Clinic requester, Clinic provider, List<String> categories) {
        return as(requester, () -> service.request(requester.staff(), cmd(provider, categories)));
    }

    private String status(UUID id) {
        return SU.queryForObject("SELECT status FROM consent.consent_artefacts WHERE id = ?", String.class, id);
    }

    private long events(UUID id) {
        return SU.queryForObject("SELECT count(*) FROM consent.consent_events WHERE artefact_id = ?", Long.class, id);
    }

    private String hash(UUID id) {
        return SU.queryForObject("SELECT body_hash FROM consent.consent_artefacts WHERE id = ?", String.class, id);
    }

    private void patientApproves(Clinic requester, UUID id) {
        as(requester, () -> service.approve(id, "PATIENT", UUID.randomUUID(), "WHATSAPP", hash(id)));
    }

    private void doctorApproves(Clinic provider, UUID id) {
        as(provider, () -> service.approve(id, "DOCTOR", provider.staff(), "APP", hash(id)));
    }

    /** Request, both approvals, activation: an ACTIVE artefact. */
    private ConsentArtefacts.Created active(Clinic a, Clinic b, List<String> categories) {
        ConsentArtefacts.Created c = request(a, b, categories);
        patientApproves(a, c.id());
        doctorApproves(b, c.id());
        as(a, () -> service.activate(c.id()));
        return c;
    }

    private static ApiException problem(Runnable r) {
        try {
            r.run();
        } catch (ApiException e) {
            return e;
        }
        throw new AssertionError("expected an ApiException");
    }

    // AC1: nabd_app has no privilege on consent.*; nabd_exchange reads and executes the functions, and nothing else
    @Test
    void ac1_theTenantRoleHasNothing_andTheRuntimeRoleOnlyReadsAndExecutes() {
        assertThat(SU.queryForObject("SELECT has_schema_privilege('nabd_app', 'consent', 'USAGE,CREATE') OR has_schema_privilege('nabd_reports', 'consent', 'USAGE,CREATE')", Boolean.class)).isFalse();
        List<String> tenantGrants = SU.queryForList("SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'consent' AND c.relkind IN ('r','p','v') "
                + "AND (has_table_privilege('nabd_app', c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE') OR has_table_privilege('nabd_reports', c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE'))", String.class);
        assertThat(tenantGrants).isEmpty();
        assertThat(SU.queryForList("SELECT p.oid::regprocedure::text FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = 'consent' AND has_function_privilege('nabd_app', p.oid, 'EXECUTE')", String.class)).isEmpty();
        List<String> writable = SU.queryForList("SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'consent' AND c.relkind = 'r' "
                + "AND has_table_privilege('nabd_exchange', c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')", String.class);
        assertThat(writable).as("tables the runtime role can change directly").isEmpty();
        assertThat(SU.queryForObject("SELECT rolbypassrls OR rolsuper FROM pg_roles WHERE rolname = 'nabd_exchange'", Boolean.class)).isFalse();
        assertThat(SU.queryForList("SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'consent' AND c.relkind = 'r' AND c.relname <> 'flyway_schema_history' AND NOT (c.relrowsecurity AND c.relforcerowsecurity)", String.class)).isEmpty();
        // the runtime role really cannot write a row, even when the artefact is one it could read
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = request(a, b, List.of("c1", "c2"));
        assertThatThrownBy(() -> consentDb.inTx(a.t().id(), () -> consentDb.jdbc().update("UPDATE consent.consent_artefacts SET status = 'REVOKED' WHERE id = ?", c.id()))).isInstanceOf(DataAccessException.class)
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> consentDb.inTx(a.t().id(), () -> consentDb.jdbc().update("DELETE FROM consent.consent_events WHERE artefact_id = ?", c.id()))).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> consentDb.inTx(a.t().id(), () -> consentDb.jdbc().update("INSERT INTO consent.access_log (artefact_id, seq, accessor_tenant_id, created_at, row_hash) VALUES (?, 1, ?, now(), 'x')", c.id(), a.t().id())))
                .rootCause().hasMessageContaining("permission denied");
        assertThat(status(c.id())).isEqualTo("REQUESTED");
        // the internal helpers are not callable by the runtime role
        assertThatThrownBy(() -> consentDb.inTx(a.t().id(), () -> consentDb.jdbc().queryForObject("SELECT consent.lock_artefact(?)", Object.class, c.id()))).rootCause().hasMessageContaining("permission denied");
    }

    // AC2: an illegal transition raises and nothing changes (REQUESTED -> ACTIVE without approvals for a non-BTG artefact)
    @Test
    void ac2_requestedToActiveWithoutApprovalsIsRefused_andNothingChanges() {
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = request(a, b, List.of("c1"));
        long before = events(c.id());
        ApiException e = problem(() -> as(a, () -> service.activate(c.id())));
        assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(e.typeSlug()).isEqualTo("illegal-transition");
        assertThat(status(c.id())).isEqualTo("REQUESTED");
        assertThat(SU.queryForObject("SELECT signature_jws IS NULL FROM consent.consent_artefacts WHERE id = ?", Boolean.class, c.id())).isTrue();
        assertThat(events(c.id())).isEqualTo(before);
        // a doctor cannot approve before the patient did
        assertThat(problem(() -> doctorApproves(b, c.id())).typeSlug()).isEqualTo("illegal-transition");
        assertThat(status(c.id())).isEqualTo("REQUESTED");
    }

    // AC2 (state machine): every action from every state is allowed exactly where the machine says
    @Test
    void ac2_stateMachineTable() {
        Clinic a = clinic(), b = clinic();
        Map<String, Set<String>> allowed = Map.of(
                "REQUESTED", Set.of("patientApprove", "patientDeny", "cancel"),
                "PATIENT_APPROVED", Set.of("doctorApprove", "doctorDeny", "cancel"),
                "DOCTOR_APPROVED", Set.of("activate", "cancel"),
                "ACTIVE", Set.of("revoke", "access"),
                "REVOKED", Set.of(), "DENIED", Set.of(), "CANCELLED", Set.of(), "EXPIRED", Set.of());
        List<String> actions = List.of("patientApprove", "patientDeny", "doctorApprove", "doctorDeny", "cancel", "activate", "revoke", "access", "expireEarly");
        for (String state : allowed.keySet()) {
            for (String action : actions) {
                UUID id = reach(a, b, state);
                String statusBefore = status(id);
                long eventsBefore = events(id);
                boolean ok;
                try {
                    run(a, b, id, action);
                    ok = true;
                } catch (ApiException e) {
                    assertThat(e.typeSlug()).as(state + " + " + action).isEqualTo("illegal-transition");
                    ok = false;
                }
                assertThat(ok).as(state + " + " + action).isEqualTo(allowed.get(state).contains(action));
                if (!ok) {
                    assertThat(status(id)).as(state + " + " + action + " leaves the status").isEqualTo(statusBefore);
                    assertThat(events(id)).as(state + " + " + action + " leaves the ledger").isEqualTo(eventsBefore);
                }
            }
        }
    }

    private UUID reach(Clinic a, Clinic b, String state) {
        ConsentArtefacts.Created c = request(a, b, List.of("c1", "c2"));
        UUID id = c.id();
        switch (state) {
            case "REQUESTED" -> {
            }
            case "PATIENT_APPROVED" -> patientApproves(a, id);
            case "DOCTOR_APPROVED" -> {
                patientApproves(a, id);
                doctorApproves(b, id);
            }
            case "ACTIVE" -> {
                patientApproves(a, id);
                doctorApproves(b, id);
                as(a, () -> service.activate(id));
            }
            case "REVOKED" -> {
                patientApproves(a, id);
                doctorApproves(b, id);
                as(a, () -> service.activate(id));
                as(a, () -> service.revoke(id, "staff", a.staff()));
            }
            case "DENIED" -> as(a, () -> service.deny(id, "PATIENT", UUID.randomUUID(), "WHATSAPP"));
            case "CANCELLED" -> as(a, () -> service.cancel(id, a.staff()));
            case "EXPIRED" -> {
                SU.update("UPDATE consent.consent_artefacts SET created_at = now() - interval '10 days', valid_until = now() - interval '1 day' WHERE id = ?", id);
                as(a, () -> service.expire(id));
            }
            default -> throw new IllegalArgumentException(state);
        }
        return id;
    }

    private void run(Clinic a, Clinic b, UUID id, String action) {
        switch (action) {
            case "patientApprove" -> patientApproves(a, id);
            case "patientDeny" -> as(a, () -> service.deny(id, "PATIENT", UUID.randomUUID(), "WHATSAPP"));
            case "doctorApprove" -> doctorApproves(b, id);
            case "doctorDeny" -> as(b, () -> service.deny(id, "DOCTOR", b.staff(), "APP"));
            case "cancel" -> as(a, () -> service.cancel(id, a.staff()));
            case "activate" -> as(a, () -> service.activate(id));
            case "revoke" -> as(a, () -> service.revoke(id, "staff", a.staff()));
            case "access" -> as(a, () -> service.recordAccess(id, a.staff()));
            case "expireEarly" -> as(a, () -> service.expire(id));
            default -> throw new IllegalArgumentException(action);
        }
    }

    // AC3: on ACTIVE, signature_jws verifies against the region's public key and body_hash = sha256(JCS(body))
    @Test
    void ac3_activationSignsTheJcsBody_andTheSignatureVerifies() throws Exception {
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = active(a, b, List.of("c2", "c1"));
        Map<String, Object> row = SU.queryForMap("SELECT status, body::text AS body, body_hash, signature_jws, signing_kid, public_ref FROM consent.consent_artefacts WHERE id = ?", c.id());
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        Map<String, Object> body = JSON.readValue((String) row.get("body"), Map.class);
        assertThat(row.get("body_hash")).isEqualTo(com.nabd.hms.common.OpaqueTokens.sha256Hex(Jcs.canonical(body))).isEqualTo(c.bodyHash());
        assertThat(body.get("categories")).isEqualTo(List.of("c1", "c2")); // sorted: the same set is the same bytes
        String jws = (String) row.get("signature_jws");
        assertThat(jws).matches("^[A-Za-z0-9_-]+\\.\\.[A-Za-z0-9_-]+$"); // detached: header..signature
        assertThat(signer.verify(jws, body)).isTrue();
        // against the public JWKS alone, the way a relying party would: ES256 over header.b64url(JCS body)
        Map<String, Object> jwks = signer.publicJwks();
        List<Map<String, Object>> keys = (List<Map<String, Object>>) jwks.get("keys");
        assertThat(keys).hasSize(1);
        assertThat(keys.get(0)).doesNotContainKey("d").containsEntry("kid", row.get("signing_kid")).containsEntry("crv", "P-256");
        com.nimbusds.jose.jwk.ECKey pub = com.nimbusds.jose.jwk.ECKey.parse(JSON.writeValueAsString(keys.get(0)));
        String[] p = jws.split("\\.", -1);
        java.security.Signature s = java.security.Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initVerify(pub.toECPublicKey());
        s.update((p[0] + "." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(Jcs.canonical(body).getBytes(java.nio.charset.StandardCharsets.UTF_8))).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        assertThat(s.verify(java.util.Base64.getUrlDecoder().decode(p[2]))).isTrue();
        // any change to the body breaks it
        Map<String, Object> tampered = new LinkedHashMap<>(body);
        tampered.put("categories", List.of("c1", "c2", "c3"));
        assertThat(signer.verify(jws, tampered)).isFalse();
        assertThat(signer.verify(jws.replace("..", ".x."), body)).isFalse();
        // public ref shape and the event row
        assertThat((String) row.get("public_ref")).matches("^C-IN-\\d{4}-\\d{6}$");
        assertThat(SU.queryForObject("SELECT detail->>'kid' FROM consent.consent_events WHERE artefact_id = ? AND event_type = 'ACTIVATED'", String.class, c.id())).isEqualTo(row.get("signing_kid"));
    }

    // AC3 (CHECKs): break-the-glass needs a review date, STORE needs an erase date, ACTIVE needs a signature
    @Test
    void ac3_btgStoreAndActiveChecks() {
        Clinic a = clinic(), b = clinic();
        Instant now = Instant.now();
        String json = Jcs.canonical(Map.of("revision", 1)), h = ConsentSigner.hashOf(Map.of("revision", 1));
        ApiException btg = problem(() -> store.request(a.t().id(), new ConsentStore.NewArtefact("IN", UUID.randomUUID(), a.t().id(), b.t().id(), "p", List.of("c"), now.plus(1, ChronoUnit.DAYS), true, null, "VIEW", null, null, null, json, h, now)));
        assertThat(btg.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(btg.typeSlug()).isEqualTo("consent-constraint");
        ApiException store1 = problem(() -> store.request(a.t().id(), new ConsentStore.NewArtefact("IN", UUID.randomUUID(), a.t().id(), b.t().id(), "p", List.of("c"), now.plus(1, ChronoUnit.DAYS), false, null, "STORE", null, null, null, json, h, now)));
        assertThat(store1.typeSlug()).isEqualTo("consent-constraint");
        ApiException cap = problem(() -> store.request(a.t().id(), new ConsentStore.NewArtefact("IN", UUID.randomUUID(), a.t().id(), b.t().id(), "p", List.of("c"), now.plus(181, ChronoUnit.DAYS), false, null, "VIEW", null, null, null, json, h, now)));
        assertThat(cap.typeSlug()).isEqualTo("consent-constraint");
        // ACTIVE without a signature: the owner (superuser here) tries to force it past the function
        ConsentArtefacts.Created c = request(a, b, List.of("c1"));
        assertThatThrownBy(() -> SU.update("UPDATE consent.consent_artefacts SET status = 'ACTIVE' WHERE id = ?", c.id())).hasMessageContaining("consent_artefacts_active_signed");
        // the service says the same in plain words before it gets that far
        assertThat(problem(() -> as(a, () -> service.request(a.staff(), new ConsentArtefacts.RequestCmd(UUID.randomUUID(), b.t().id(), "p", List.of("c"), now.plus(181, ChronoUnit.DAYS), false, null, null, null, null)))).typeSlug()).isEqualTo("validity-out-of-range");
        assertThat(problem(() -> as(a, () -> service.request(a.staff(), new ConsentArtefacts.RequestCmd(UUID.randomUUID(), b.t().id(), "p", List.of("c"), now.plus(2, ChronoUnit.DAYS), true, null, null, null, null)))).typeSlug()).isEqualTo("review-date-required");
        assertThat(problem(() -> as(a, () -> service.request(a.staff(), new ConsentArtefacts.RequestCmd(UUID.randomUUID(), b.t().id(), "p", List.of("c"), now.plus(2, ChronoUnit.DAYS), false, null, "STORE", null, null)))).typeSlug()).isEqualTo("erase-date-required");
        // a facility in another region is not a provider
        SeededTenant other = otherRegionTenant();
        assertThat(problem(() -> as(a, () -> service.request(a.staff(), new ConsentArtefacts.RequestCmd(UUID.randomUUID(), other.id(), "p", List.of("c"), now.plus(2, ChronoUnit.DAYS), false, null, null, null, null)))).typeSlug()).isEqualTo("cross-region-forbidden");
    }

    private SeededTenant otherRegionTenant() {
        UUID id = UUID.randomUUID();
        String slug = "t" + id.toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate, consent_default_deny, day_start_minute) VALUES (?,?,?,?,'active','UTC','live',false,0)", id, slug, "Test Clinic " + slug, "SA");
        return tenantHandle(id, slug);
    }

    // AC3 (break the glass): the one way from REQUESTED to ACTIVE
    @Test
    void breakTheGlassMayActivateWithoutApprovals() {
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = as(a, () -> service.request(a.staff(), new ConsentArtefacts.RequestCmd(UUID.randomUUID(), b.t().id(), "emergency_access", List.of("c1"),
                Instant.now().plus(1, ChronoUnit.DAYS), true, Instant.now().plus(2, ChronoUnit.DAYS), "VIEW", null, 3)));
        ConsentArtefacts.Activated act = as(a, () -> service.activate(c.id()));
        assertThat(status(c.id())).isEqualTo("ACTIVE");
        assertThat(act.signatureJws()).isNotBlank();
        assertThat(SU.queryForObject("SELECT count(*) FROM consent.consent_approvals WHERE artefact_id = ?", Long.class, c.id())).isZero();
    }

    // AC4: a doctor narrows -> new body hash, the patient's approval stays valid, the patient is notified; widening is 422 widening-forbidden
    @Test
    void ac4_narrowingChangesTheHash_keepsThePatientApproval_andWideningIsRefused() {
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = request(a, b, List.of("c1", "c2", "c3"));
        patientApproves(a, c.id());
        String oldHash = hash(c.id());
        String newHash = as(b, () -> service.narrow(c.id(), b.staff(), List.of("c1", "c2")));
        assertThat(newHash).isNotEqualTo(oldHash).isEqualTo(hash(c.id()));
        assertThat(SU.queryForObject("SELECT categories::text FROM consent.consent_artefacts WHERE id = ?", String.class, c.id())).isEqualTo("{c1,c2}");
        assertThat(status(c.id())).isEqualTo("PATIENT_APPROVED");
        // the patient's approval row is untouched (it covers the larger set), so it still counts at activation
        Map<String, Object> approval = SU.queryForMap("SELECT approved_body_hash, approved_categories::text AS cats FROM consent.consent_approvals WHERE artefact_id = ? AND capacity = 'PATIENT'", c.id());
        assertThat(approval).containsEntry("approved_body_hash", oldHash).containsEntry("cats", "{c1,c2,c3}");
        // notified: the narrowed event is on the outbox of the providing facility, with the new categories only
        assertThat(inTenantTx(b.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'consent.artefact.narrowed.v1' AND envelope->'data'->>'artefactId' = ?",
                Long.class, b.t().id(), c.id().toString()))).isEqualTo(1L);
        assertThat(JSON.readValue(inTenantTx(b.t().id(), () -> jdbc.queryForObject("SELECT (envelope->'data'->'categories')::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'consent.artefact.narrowed.v1'",
                String.class, b.t().id())), List.class)).isEqualTo(List.of("c1", "c2"));
        // the approval of the old hash is refused for the doctor (stale), the new hash goes through and the artefact activates
        assertThat(problem(() -> as(b, () -> service.approve(c.id(), "DOCTOR", b.staff(), "APP", oldHash))).typeSlug()).isEqualTo("stale-body");
        doctorApproves(b, c.id());
        as(a, () -> service.activate(c.id()));
        assertThat(status(c.id())).isEqualTo("ACTIVE");
        // widening: a new category, the old larger set, an empty set, and the same set
        for (List<String> bad : List.of(List.of("c1", "c9"), List.of("c1", "c2", "c3"), List.of("c9"))) {
            ApiException e = problem(() -> as(b, () -> service.narrow(c.id(), b.staff(), bad)));
            assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(e.typeSlug()).isEqualTo("widening-forbidden");
        }
        assertThat(problem(() -> as(b, () -> service.narrow(c.id(), b.staff(), List.of("c2", "c1")))).typeSlug()).isEqualTo("nothing-to-narrow");
        assertThat(problem(() -> as(b, () -> service.narrow(c.id(), b.staff(), List.of()))).typeSlug()).isEqualTo("invalid-categories");
        assertThat(SU.queryForObject("SELECT categories::text FROM consent.consent_artefacts WHERE id = ?", String.class, c.id())).isEqualTo("{c1,c2}");
        // narrowing an ACTIVE artefact re-signs it and the new signature verifies against the new body
        String hash3 = as(b, () -> service.narrow(c.id(), b.staff(), List.of("c1")));
        Map<String, Object> row = SU.queryForMap("SELECT body::text AS body, signature_jws FROM consent.consent_artefacts WHERE id = ?", c.id());
        assertThat(signer.verify((String) row.get("signature_jws"), JSON.readValue((String) row.get("body"), Map.class))).isTrue();
        assertThat(hash(c.id())).isEqualTo(hash3);
        // only the providing facility narrows what it releases
        assertThat(problem(() -> as(a, () -> service.narrow(c.id(), a.staff(), List.of("c1")))).status()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // AC5: 50 parallel events on one artefact leave a chain that verifies, with no fork
    @Test
    void ac5_fiftyParallelEventsKeepOneChain() throws Exception {
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = active(a, b, List.of("c1"));
        long start = events(c.id());
        ExecutorService pool = Executors.newFixedThreadPool(12);
        List<Future<Integer>> fs = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            UUID actor = UUID.randomUUID();
            UUID tenant = i % 2 == 0 ? a.t().id() : b.t().id();
            fs.add(pool.submit(() -> store.recordAccess(tenant, c.id(), actor, Instant.now())));
        }
        for (Future<Integer> f : fs) f.get();
        pool.shutdown();
        assertThat(events(c.id())).isEqualTo(start + 50);
        assertThat(SU.queryForObject("SELECT count(DISTINCT seq) = count(*) AND max(seq) = count(*) FROM consent.consent_events WHERE artefact_id = ?", Boolean.class, c.id())).isTrue();
        assertThat(SU.queryForObject("SELECT count(*) FROM consent.access_log WHERE artefact_id = ?", Long.class, c.id())).isEqualTo(50L);
        assertThat(SU.queryForObject("SELECT access_count FROM consent.consent_artefacts WHERE id = ?", Integer.class, c.id())).isEqualTo(50);
        assertThat(store.verifyChain(a.t().id(), c.id(), "events")).isZero();
        assertThat(store.verifyChain(a.t().id(), c.id(), "access")).isZero();
        // the ledger cannot be edited, and an edit that bypasses the trigger is found
        assertThatThrownBy(() -> SU.update("UPDATE consent.consent_events SET detail = '{}'::jsonb WHERE artefact_id = ? AND seq = 3", c.id())).hasMessageContaining("append-only");
        assertThatThrownBy(() -> SU.update("DELETE FROM consent.access_log WHERE artefact_id = ?", c.id())).hasMessageContaining("append-only");
        SU.execute("ALTER TABLE consent.consent_events DISABLE TRIGGER trg_consent_events_immutable");
        try {
            SU.update("UPDATE consent.consent_events SET detail = '{\"x\":1}'::jsonb WHERE artefact_id = ? AND seq = 7", c.id());
            assertThat(store.verifyChain(a.t().id(), c.id(), "events")).isEqualTo(7L);
        } finally {
            SU.execute("ALTER TABLE consent.consent_events ENABLE TRIGGER trg_consent_events_immutable");
        }
    }

    // max_access_count is a limit: the 3rd access of a 2-access artefact is refused
    @Test
    void accessLimitIsEnforced() {
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = as(a, () -> service.request(a.staff(), new ConsentArtefacts.RequestCmd(UUID.randomUUID(), b.t().id(), "continuity_of_care", List.of("c1"), Instant.now().plus(5, ChronoUnit.DAYS), false, null, "VIEW", null, 2)));
        patientApproves(a, c.id());
        doctorApproves(b, c.id());
        as(a, () -> service.activate(c.id()));
        assertThat(as(a, () -> service.recordAccess(c.id(), a.staff()))).isEqualTo(1);
        assertThat(as(a, () -> service.recordAccess(c.id(), a.staff()))).isEqualTo(2);
        assertThat(problem(() -> as(a, () -> service.recordAccess(c.id(), a.staff()))).typeSlug()).isEqualTo("access-limit-reached");
        // a facility that is not a party cannot record an access on it
        Clinic stranger = clinic();
        assertThat(problem(() -> as(stranger, () -> service.recordAccess(c.id(), stranger.staff()))).status()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // AC6 + read APIs: party only, privacy officer, role filter, FHIR R4 Consent
    @Test
    void ac6_readApisAreForPartiesOnly_andFhirIsAValidR4Consent() {
        Clinic a = clinic(), b = clinic(), stranger = clinic();
        ConsentArtefacts.Created c = active(a, b, List.of("c1", "c2"));
        for (Clinic party : List.of(a, b)) {
            ResponseEntity<Map> r = exchange("/v1/exchange/consents/" + c.id(), HttpMethod.GET, authed(party.token()), Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody()).containsEntry("publicRef", c.publicRef()).containsEntry("status", "ACTIVE").containsEntry("accessCount", 0).containsEntry("categories", List.of("c1", "c2"));
            assertThat(r.getBody()).containsKey("validUntil").doesNotContainKey("personId").doesNotContainKey("body");
            List<Map<String, Object>> approvals = (List<Map<String, Object>>) r.getBody().get("approvals");
            assertThat(approvals).extracting(m -> m.get("capacity")).containsExactlyInAnyOrder("PATIENT", "DOCTOR");
            assertThat(approvals).extracting(m -> m.get("channel")).containsExactlyInAnyOrder("WHATSAPP", "APP");
            assertThat(approvals).allSatisfy(m -> assertThat(m.get("decidedAt")).isNotNull());
        }
        // another facility, and an unknown id, look the same: 404
        assertThat(exchange("/v1/exchange/consents/" + c.id(), HttpMethod.GET, authed(stranger.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/exchange/consents/" + UUID.randomUUID(), HttpMethod.GET, authed(a.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/exchange/fhir/Consent/" + c.id(), HttpMethod.GET, authed(stranger.token()), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // and in the database itself the row policy hides it from the stranger's transaction
        assertThat(consentDb.inTx(stranger.t().id(), () -> consentDb.jdbc().queryForObject("SELECT count(*) FROM consent.consent_artefacts", Long.class))).isZero();
        assertThat(consentDb.inTx(stranger.t().id(), () -> consentDb.jdbc().queryForObject("SELECT count(*) FROM consent.consent_events", Long.class))).isZero();
        assertThat(consentDb.inTx(a.t().id(), () -> consentDb.jdbc().queryForObject("SELECT count(*) FROM consent.consent_events WHERE artefact_id = ?", Long.class, c.id()))).isEqualTo(events(c.id()));
        // a staff member without clinical or compliance access gets 403; the owner-style compliance:view alone is enough
        SeededStaff noAccess = seedStaff(a.t(), seedRole(a.t().id(), "Desk " + UUID.randomUUID(), false, new ModuleGrant("queue", true, false, false, false, false, false, false)), "n" + UUID.randomUUID() + "@a.com", "+9197" + (20_000_000 + (int) (Math.random() * 70_000_000)), false);
        assertThat(exchange("/v1/exchange/consents/" + c.id(), HttpMethod.GET, authed(loginAndGetAccessToken(noAccess)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        SeededStaff officer = seedStaff(a.t(), seedRole(a.t().id(), "Privacy " + UUID.randomUUID(), false, new ModuleGrant("compliance", true, false, false, false, false, false, false)), "o" + UUID.randomUUID() + "@a.com", "+9197" + (20_000_000 + (int) (Math.random() * 70_000_000)), false);
        assertThat(exchange("/v1/exchange/consents/" + c.id(), HttpMethod.GET, authed(loginAndGetAccessToken(officer)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        // FHIR
        ResponseEntity<String> f = exchange("/v1/exchange/fhir/Consent/" + c.id(), HttpMethod.GET, authed(b.token()), String.class);
        assertThat(f.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(f.getHeaders().getContentType().toString()).startsWith("application/fhir+json");
        Map<String, Object> fhir = JSON.readValue(f.getBody(), Map.class);
        assertValidR4Consent(fhir);
        assertThat(fhir).containsEntry("resourceType", "Consent").containsEntry("id", c.id().toString()).containsEntry("status", "active");
        Map<String, Object> ext = new LinkedHashMap<>();
        for (Map<String, Object> e : (List<Map<String, Object>>) fhir.get("extension")) ext.put(((String) e.get("url")).replace("urn:nabd:fhir:consent:", ""), e.entrySet().stream().filter(x -> x.getKey().startsWith("value")).findFirst().get().getValue());
        assertThat(ext).containsEntry("status", "ACTIVE").containsEntry("bodyHash", c.bodyHash()).containsEntry("breakGlass", false).containsEntry("storageMode", "VIEW").containsKey("signatureJws");
        Map<String, Object> provision = (Map<String, Object>) fhir.get("provision");
        assertThat(((List<Map<String, Object>>) provision.get("class")).stream().map(m -> m.get("code")).toList()).containsExactly("c1", "c2");
        assertThat(((Map<String, Object>) provision.get("period")).get("end")).isNotNull();
        assertThat(((List<Object>) fhir.get("verification"))).hasSize(2);
        // lossless enough to verify offline: the JWS in the resource verifies against the hash in the resource
        String jws = (String) ext.get("signatureJws");
        Map<String, Object> body = JSON.readValue(SU.queryForObject("SELECT body::text FROM consent.consent_artefacts WHERE id = ?", String.class, c.id()), Map.class);
        assertThat(signer.verify(jws, body)).isTrue();

        // a REQUESTED artefact is "proposed"; a DENIED one is "rejected"
        ConsentArtefacts.Created pending = request(a, b, List.of("c1"));
        Map<String, Object> proposed = JSON.readValue(exchange("/v1/exchange/fhir/Consent/" + pending.id(), HttpMethod.GET, authed(a.token()), String.class).getBody(), Map.class);
        assertValidR4Consent(proposed);
        assertThat(proposed).containsEntry("status", "proposed");
        as(a, () -> service.deny(pending.id(), "PATIENT", UUID.randomUUID(), "WHATSAPP"));
        Map<String, Object> rejected = JSON.readValue(exchange("/v1/exchange/fhir/Consent/" + pending.id(), HttpMethod.GET, authed(a.token()), String.class).getBody(), Map.class);
        assertValidR4Consent(rejected);
        assertThat(rejected).containsEntry("status", "rejected");
    }

    // List by role with a cursor; a facility only lists its own
    @Test
    void listFiltersByRole_pagesWithACursor_andHidesOtherFacilities() {
        Clinic a = clinic(), b = clinic(), stranger = clinic();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) ids.add(request(a, b, List.of("c1")).id());
        patientApproves(a, ids.get(0));
        ResponseEntity<Map> asRequester = exchange("/v1/exchange/consents?role=requester&limit=2", HttpMethod.GET, authed(a.token()), Map.class);
        assertThat(asRequester.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> page1 = (List<Map<String, Object>>) asRequester.getBody().get("items");
        assertThat(page1).hasSize(2).allSatisfy(m -> assertThat(m).containsEntry("role", "requester"));
        String cursor = (String) asRequester.getBody().get("nextCursor");
        assertThat(cursor).isNotBlank();
        Map<String, Object> next = exchange("/v1/exchange/consents?role=requester&limit=2&cursor=" + cursor, HttpMethod.GET, authed(a.token()), Map.class).getBody();
        List<Map<String, Object>> page2 = (List<Map<String, Object>>) next.get("items");
        assertThat(page2).hasSize(1);
        assertThat(next.get("nextCursor")).isNull();
        List<Object> seen = new ArrayList<>(page1.stream().map(m -> m.get("id")).toList());
        seen.add(page2.get(0).get("id"));
        assertThat(seen).containsExactlyInAnyOrderElementsOf(ids.stream().map(UUID::toString).toList());
        // provider side sees the same artefacts as provider; the requester has none as provider
        List<Map<String, Object>> asProvider = (List<Map<String, Object>>) exchange("/v1/exchange/consents?role=provider", HttpMethod.GET, authed(b.token()), Map.class).getBody().get("items");
        assertThat(asProvider).hasSize(3).allSatisfy(m -> assertThat(m).containsEntry("role", "provider"));
        assertThat((List) exchange("/v1/exchange/consents?role=provider", HttpMethod.GET, authed(a.token()), Map.class).getBody().get("items")).isEmpty();
        // status filter; approver filter (the doctor who approved)
        assertThat((List) exchange("/v1/exchange/consents?status=PATIENT_APPROVED", HttpMethod.GET, authed(a.token()), Map.class).getBody().get("items")).hasSize(1);
        doctorApproves(b, ids.get(0));
        List<Map<String, Object>> approver = (List<Map<String, Object>>) exchange("/v1/exchange/consents?role=approver", HttpMethod.GET, authed(b.token()), Map.class).getBody().get("items");
        assertThat(approver).extracting(m -> m.get("id")).containsExactly(ids.get(0).toString());
        // the stranger lists nothing and a bad filter is a 400 problem, not a 500
        assertThat((List) exchange("/v1/exchange/consents", HttpMethod.GET, authed(stranger.token()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/exchange/consents?role=nope", HttpMethod.GET, authed(a.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/exchange/consents?cursor=%25%25", HttpMethod.GET, authed(a.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // The three events are published with the shapes of api/events (checked by DomainEventContractApiTest for the schemas themselves)
    @Test
    void lifecyclePublishesRequestedActivatedAndNarrowedEvents() {
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = request(a, b, List.of("c1", "c2"));
        patientApproves(a, c.id());
        as(b, () -> service.narrow(c.id(), b.staff(), List.of("c1")));
        doctorApproves(b, c.id());
        as(a, () -> service.activate(c.id()));
        for (String type : List.of("requested", "activated")) {
            assertThat(inTenantTx(a.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = ? AND envelope->'data'->>'artefactId' = ?",
                    Long.class, a.t().id(), "consent.artefact." + type + ".v1", c.id().toString()))).as(type).isEqualTo(1L);
        }
        Map<String, Object> req = inTenantTx(a.t().id(), () -> jdbc.queryForMap("SELECT envelope->'data' AS d FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'consent.artefact.requested.v1' AND envelope->'data'->>'artefactId' = ?", a.t().id(), c.id().toString()));
        Map<String, Object> d = JSON.readValue(req.get("d").toString(), Map.class);
        assertThat(d).containsEntry("region", "IN").containsEntry("publicRef", c.publicRef()).containsEntry("requestingTenantId", a.t().id().toString()).containsEntry("providingTenantId", b.t().id().toString()).containsKey("personId");
        // every state change was audited in the tenant plane, with ids and no category
        assertThat(inTenantTx(a.t().id(), () -> jdbc.queryForList("SELECT action FROM audit_log WHERE tenant_id = ? AND entity_id = ? ORDER BY id", String.class, a.t().id(), c.id())))
                .contains("consent.artefact.requested", "consent.artefact.approved", "consent.artefact.activated");
    }

    // The chain of every artefact verifies after a whole life, and its events are in order
    @Test
    void wholeLifeLeavesAnIntactOrderedLedger() {
        Clinic a = clinic(), b = clinic();
        ConsentArtefacts.Created c = active(a, b, List.of("c1", "c2"));
        as(a, () -> service.recordAccess(c.id(), a.staff()));
        as(a, () -> service.revoke(c.id(), "patient", UUID.randomUUID()));
        assertThat(SU.queryForList("SELECT event_type FROM consent.consent_events WHERE artefact_id = ? ORDER BY seq", String.class, c.id()))
                .containsExactly("REQUESTED", "APPROVED", "APPROVED", "ACTIVATED", "ACCESSED", "REVOKED");
        assertThat(store.verifyChain(b.t().id(), c.id(), "events")).isZero();
        assertThat(status(c.id())).isEqualTo("REVOKED");
        assertThat(problem(() -> as(a, () -> service.activate(c.id()))).typeSlug()).isEqualTo("illegal-transition");
        assertThat(SU.queryForObject("SELECT closed_at IS NOT NULL FROM consent.consent_artefacts WHERE id = ?", Boolean.class, c.id())).isTrue();
    }

    /** Structural check of FHIR R4 Consent: cardinalities and bindings of the elements this mapping fills (no HL7 validator is a dependency here). */
    private static void assertValidR4Consent(Map<String, Object> c) {
        assertThat(c.get("resourceType")).isEqualTo("Consent");
        assertThat((String) c.get("id")).matches("^[A-Za-z0-9\\-.]{1,64}$");
        assertThat((String) c.get("status")).isIn("draft", "proposed", "active", "rejected", "inactive", "entered-in-error"); // 1..1, required binding
        Map<String, Object> scope = (Map<String, Object>) c.get("scope"); // 1..1, extensible
        assertThat((List<Map<String, Object>>) scope.get("coding")).isNotEmpty().allSatisfy(cd -> assertThat(cd).containsKeys("system", "code"));
        List<Map<String, Object>> category = (List<Map<String, Object>>) c.get("category"); // 1..*
        assertThat(category).isNotEmpty().allSatisfy(cc -> assertThat((List) cc.get("coding")).isNotEmpty());
        assertThat((String) c.get("dateTime")).matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})$");
        for (Map<String, Object> id : (List<Map<String, Object>>) c.get("identifier")) assertThat(id).containsKeys("system", "value");
        for (Map<String, Object> o : (List<Map<String, Object>>) c.get("organization")) assertThat(o).containsKey("identifier");
        Map<String, Object> pr = (Map<String, Object>) c.get("provision");
        assertThat((String) pr.get("type")).isIn("deny", "permit");
        Map<String, Object> period = (Map<String, Object>) pr.get("period");
        assertThat(Instant.parse((String) period.get("start"))).isBeforeOrEqualTo(Instant.parse((String) period.get("end")));
        for (Map<String, Object> actor : (List<Map<String, Object>>) pr.get("actor")) { // role 1..1, reference 1..1
            assertThat((List) ((Map<String, Object>) actor.get("role")).get("coding")).isNotEmpty();
            assertThat(actor.get("reference")).isNotNull();
        }
        for (Map<String, Object> cl : (List<Map<String, Object>>) pr.get("class")) assertThat(cl).containsKeys("system", "code");
        if (c.containsKey("verification")) {
            for (Map<String, Object> v : (List<Map<String, Object>>) c.get("verification")) assertThat(v.get("verified")).isInstanceOf(Boolean.class); // 1..1
        }
        for (Map<String, Object> e : (List<Map<String, Object>>) c.get("extension")) {
            assertThat((String) e.get("url")).isNotBlank();
            assertThat(e.keySet().stream().filter(k -> k.startsWith("value"))).hasSize(1);
        }
        assertThat(c).doesNotContainKeys("patient"); // a Person id never reaches a clinic
    }
}
