package com.nabd.hms.billing;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.insurance.api.PreauthGateway;
import com.nabd.hms.insurance.internal.PreauthWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FIN-037: cashless pre-authorisation and enhancement through the claims partner, against a fake partner (nothing leaves the JVM). The
 * pre-auth worker is off in tests; each test runs it itself. The clinic's market, currency and decision-time target come from the
 * regions table: the assertions read them from there.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Fin037PreauthApiTest extends S10QaBillingSupport {

    static final byte[] SECRET = "fin037-test-secret".getBytes(StandardCharsets.UTF_8);
    private static final ObjectMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    /** Fake partner: webhook body {eventId, ref, outcome, amount, currency, query}; refs are EXT-<first 8 of our id>. */
    static class FakePartner implements PreauthGateway {
        final AtomicBoolean down = new AtomicBoolean();
        final List<Submission> submissions = new CopyOnWriteArrayList<>();
        final List<String> responses = new CopyOnWriteArrayList<>();
        final AtomicReference<Decision> status = new AtomicReference<>();

        @Override public String scheme() { return "nhcx"; }
        @Override public String partner() { return "nhcx"; }
        @Override public String jurisdiction() { return ""; }
        @Override public String payerIdentifierKey() { return "irdai"; }
        @Override public Optional<byte[]> webhookSecret() { return Optional.of(SECRET); }

        @Override public Submitted submit(Submission s) {
            if (down.get()) throw new IllegalStateException("partner down");
            submissions.add(s);
            return new Submitted("EXT-" + s.requestId());
        }

        @Override public void respond(String externalRef, String communication) {
            if (down.get()) throw new IllegalStateException("partner down");
            responses.add(externalRef + "|" + communication);
        }

        @Override public Optional<Decision> status(String externalRef) {
            return Optional.ofNullable(status.get());
        }

        @Override public Decision parse(byte[] body) {
            JsonNode n = JSON.readTree(body);
            return new Decision(n.path("eventId").asString(), n.path("ref").asString(), Outcome.valueOf(n.path("outcome").asString().toUpperCase()),
                    n.has("amount") ? new BigDecimal(n.get("amount").asString()) : null, n.has("currency") ? n.get("currency").asString() : null,
                    n.has("query") ? n.get("query").asString() : null);
        }
    }

    static final FakePartner PARTNER = new FakePartner();

    @TestConfiguration
    static class Fake {
        @Bean @Order(Ordered.HIGHEST_PRECEDENCE) PreauthGateway fakePreauthPartner() { return PARTNER; }
    }

    @Autowired PreauthWorker worker;

    @AfterEach
    void reset() {
        PARTNER.down.set(false);
        PARTNER.status.set(null);
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Env clinic() {
        SeededTenant t = seedTenant();
        UUID role = seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("queue"), fullGrant("setup"), fullGrant("clinical"),
                fullGrant("billing"), fullGrant("reports"), fullGrant("insurance"));
        SeededStaff owner = seedStaff(t, role, "f37" + t.id() + "@a.com", phone(), false);
        return new Env(t, owner, loginAndGetAccessToken(owner));
    }

    private ResponseEntity<Map> post(String token, String path, Object body) {
        return exchange(path, HttpMethod.POST, withKey(token, UUID.randomUUID().toString(), body), Map.class);
    }

    private ResponseEntity<Map> get(String token, String path) {
        return exchange(path, HttpMethod.GET, authed(token), Map.class);
    }

    private String payer(Env e, String kind, Map<String, String> identifiers) {
        ResponseEntity<Map> r = post(e.token(), "/v1/insurance/payers", Map.of("name", "Payer " + UUID.randomUUID(), "kind", kind, "identifiers", identifiers));
        assertThat(r.getStatusCode()).as("payer %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String policyOn(Env e, String patientId, String payerId) {
        ResponseEntity<Map> plan = post(e.token(), "/v1/insurance/payers/" + payerId + "/plans", Map.of("name", "Plan", "copayPercent", 10));
        assertThat(plan.getStatusCode()).as("plan %s", plan.getBody()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> r = post(e.token(), "/v1/insurance/patients/" + patientId + "/policies", Map.of("payerId", payerId, "planId", plan.getBody().get("id"),
                "memberId", "M" + UUID.randomUUID().toString().substring(0, 8), "policyNumber", "P-1", "validFrom", today().minusDays(30).toString(),
                "validTo", today().plusDays(30).toString(), "relationship", "self"));
        assertThat(r.getStatusCode()).as("policy %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private record Setup(Env e, String patient, String visit, String policy, String payer) {
    }

    private Setup setup(String kind, Map<String, String> identifiers) {
        Env e = clinic();
        String patient = patient(e.token());
        ResponseEntity<Map> v = post(e.token(), "/v1/queue/check-in", Map.of("patientId", patient, "doctorId", e.owner().id().toString()));
        assertThat(v.getStatusCode()).as("check-in %s", v.getBody()).isEqualTo(HttpStatus.CREATED);
        String payer = payer(e, kind, identifiers);
        return new Setup(e, patient, (String) v.getBody().get("id"), policyOn(e, patient, payer), payer);
    }

    private Setup insured() {
        return setup("insurer", Map.of("irdai", "IRDAI-0042"));
    }

    private Map<String, Object> request(Setup s, Object amount) {
        Map<String, Object> b = new HashMap<>();
        b.put("visitId", s.visit());
        b.put("policyId", s.policy());
        b.put("diagnosisCodes", List.of("K35.80"));
        b.put("procedures", List.of(Map.of("description", "Appendicectomy")));
        b.put("estimatedAmount", amount);
        b.put("documentIds", List.of(UUID.randomUUID().toString()));
        return b;
    }

    private ResponseEntity<Map> create(Setup s, Object amount) {
        return post(s.e().token(), "/v1/insurance/preauths", request(s, amount));
    }

    private String created(Setup s, Object amount) {
        ResponseEntity<Map> r = create(s, amount);
        assertThat(r.getStatusCode()).as("create %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("preauthId");
    }

    private Map detail(Setup s, String id) {
        ResponseEntity<Map> r = get(s.e().token(), "/v1/insurance/preauths/" + id);
        assertThat(r.getStatusCode()).as("detail %s", r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private Map pre(Setup s, String id) {
        return (Map) detail(s, id).get("preauth");
    }

    private static String ref(String id) {
        return "EXT-" + id;
    }

    private static String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private ResponseEntity<Map> hook(String partner, String body, String signature) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (signature != null) h.set("X-Webhook-Signature", signature);
        return exchange("/v1/insurance/webhooks/" + partner, HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private ResponseEntity<Map> signed(String event, String ref, String outcome, Object amount, String currency, String query) {
        StringBuilder b = new StringBuilder("{\"eventId\":\"" + event + "\",\"ref\":\"" + ref + "\",\"outcome\":\"" + outcome + "\"");
        if (amount != null) b.append(",\"amount\":\"").append(amount).append("\"");
        if (currency != null) b.append(",\"currency\":\"").append(currency).append("\"");
        if (query != null) b.append(",\"query\":\"").append(query).append("\"");
        String body = b.append("}").toString();
        return hook("nhcx", body, sign(body));
    }

    private String regionCurrency(Env e) {
        return su().queryForObject("SELECT trim(r.currency) FROM regions r JOIN tenants t ON t.region_code = r.code WHERE t.id = ?", String.class, e.tenant().id());
    }

    private int decidedEvents(Env e) {
        return su().queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'insurance.preauth.decided.v1'", Integer.class, e.tenant().id());
    }

    private void makeDue(Env e, String id) {
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE preauth_requests SET next_attempt_at = now() - interval '1 second' WHERE id = ?::uuid", id));
    }

    private static long lng(Object o) {
        return ((Number) o).longValue();
    }

    // ---- AC1: submitted with a partner reference; currency and SLA from the regions table ----
    @Test
    void ac1_aPreauthWithEstimateAndDocumentsIsSentAndShowsSubmittedWithThePartnersReference() {
        Setup s = insured();
        String id = created(s, 45000);
        Map draft = pre(s, id);
        assertThat(draft).containsEntry("status", "draft").containsEntry("requestedMinor", 4_500_000);
        assertThat(draft.get("externalRef")).isNull();
        assertThat(draft.get("currency")).isEqualTo(regionCurrency(s.e())); // never typed: the region's currency
        int slaMinutes = su().queryForObject("SELECT preauth_sla_minutes FROM regions r JOIN tenants t ON t.region_code = r.code WHERE t.id = ?", Integer.class, s.e().tenant().id());
        assertThat(Duration.between(Instant.parse((String) draft.get("createdAt")), Instant.parse((String) draft.get("slaDueAt")))).isEqualTo(Duration.ofMinutes(slaMinutes));
        assertThat(draft).containsEntry("slaBreached", false);

        int before = PARTNER.submissions.size();
        assertThat(worker.runOnce()).isGreaterThanOrEqualTo(1);
        Map sent = pre(s, id);
        assertThat(sent).containsEntry("status", "submitted").containsEntry("externalRef", ref(id));
        PreauthGateway.Submission sub = PARTNER.submissions.get(before);
        assertThat(sub.requestId()).isEqualTo(id);
        assertThat(sub.parentRef()).isNull();
        JsonNode claim = JSON.readTree(sub.claim());
        assertThat(claim.path("resourceType").asString()).isEqualTo("Claim");
        assertThat(claim.path("use").asString()).isEqualTo("preauthorization");
        assertThat(claim.path("total").path("currency").asString()).isEqualTo(regionCurrency(s.e()));
        assertThat(claim.path("total").path("value").decimalValue()).isEqualByComparingTo("45000");
        assertThat(claim.path("diagnosis").path(0).path("diagnosisCodeableConcept").path("coding").path(0).path("code").asString()).isEqualTo("K35.80");
        assertThat(claim.path("insurer").path("identifier").path("value").asString()).isEqualTo("IRDAI-0042");
        assertThat(claim.path("supportingInfo").size()).isEqualTo(1);
        // the audit trail names ids and amounts, never the member id
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'insurance.preauth_created'", Integer.class, s.e().tenant().id())).isEqualTo(1);
    }

    // ---- AC2 + AC3 + AC4: query loop, partial approval, enhancement chain ----
    @Test
    void ac2_ac3_ac4_queryLoop_partialApprovalUpdatesPatientShare_andAnEnhancementChainsToTheOriginal() {
        Setup s = insured();
        String id = created(s, 45000);
        worker.runOnce();
        String ref = ref(id);

        // an enhancement before approval is refused
        ResponseEntity<Map> early = post(s.e().token(), "/v1/insurance/preauths/" + id + "/enhancements", Map.of("additionalAmount", 15000, "reason", "Longer stay"));
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(early.getBody().get("code")).isEqualTo("PREAUTH_NOT_APPROVED");
        // nothing to answer yet
        ResponseEntity<Map> none = post(s.e().token(), "/v1/insurance/preauths/" + id + "/query-responses", Map.of("text", "x"));
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(none.getBody().get("code")).isEqualTo("NO_OPEN_QUERY");

        // the insurer asks: the desk sees the question and the SLA timer
        assertThat(signed("ev-q1", ref, "queried", null, null, "Please send the CT report").getStatusCode()).isEqualTo(HttpStatus.OK);
        Map queried = pre(s, id);
        assertThat(queried).containsEntry("status", "queried").containsEntry("queryText", "Please send the CT report");
        assertThat(queried.get("slaDueAt")).isNotNull();
        // the desk answers with a document: queued, then resubmitted to the partner
        UUID doc = UUID.randomUUID();
        ResponseEntity<Map> answer = post(s.e().token(), "/v1/insurance/preauths/" + id + "/query-responses", Map.of("text", "CT report attached", "documentIds", List.of(doc.toString())));
        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(pre(s, id)).containsEntry("status", "draft");
        int responses = PARTNER.responses.size();
        worker.runOnce();
        assertThat(PARTNER.responses).hasSize(responses + 1);
        assertThat(PARTNER.responses.get(responses)).startsWith(ref + "|").contains("CT report attached").contains(doc.toString());
        assertThat(pre(s, id)).containsEntry("status", "submitted");

        // approval of 30,000 against 45,000
        assertThat(signed("ev-a1", ref, "approved", "30000", regionCurrency(s.e()), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map approved = pre(s, id);
        assertThat(approved).containsEntry("status", "partially_approved").containsEntry("approvedMinor", 3_000_000).containsEntry("patientShareEstimateMinor", 1_500_000);
        assertThat(decidedEvents(s.e())).isEqualTo(1);
        // the same partner event again changes nothing and publishes nothing
        assertThat(signed("ev-a1", ref, "approved", "30000", regionCurrency(s.e()), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(decidedEvents(s.e())).isEqualTo(1);
        List<Map> evs = (List<Map>) detail(s, id).get("events");
        assertThat(evs.stream().filter(x -> "partially_approved".equals(x.get("kind"))).count()).isEqualTo(1);
        // a late, different outcome for a decided request is kept as ignored, never applied
        signed("ev-late", ref, "rejected", null, null, null);
        assertThat(pre(s, id)).containsEntry("status", "partially_approved");

        // enhancement for 3 more days: linked to the original, cumulative approved shown
        ResponseEntity<Map> enh = post(s.e().token(), "/v1/insurance/preauths/" + id + "/enhancements", Map.of("additionalAmount", 15000, "reason", "Three more days", "documentIds", List.of(UUID.randomUUID().toString())));
        assertThat(enh.getStatusCode()).as("%s", enh.getBody()).isEqualTo(HttpStatus.CREATED);
        String eid = (String) enh.getBody().get("enhancementId");
        assertThat(post(s.e().token(), "/v1/insurance/preauths/" + id + "/enhancements", Map.of("additionalAmount", 1, "reason", "again")).getBody().get("code")).isEqualTo("OPEN_PREAUTH_EXISTS");
        int subs = PARTNER.submissions.size();
        worker.runOnce();
        assertThat(PARTNER.submissions.get(subs).parentRef()).isEqualTo(ref);
        assertThat(JSON.readTree(PARTNER.submissions.get(subs).claim()).path("related").path(0).path("claim").path("identifier").path("value").asString()).isEqualTo(ref);
        assertThat(signed("ev-e1", ref(eid), "approved", "15000", regionCurrency(s.e()), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map d = detail(s, id);
        assertThat(lng(d.get("cumulativeApprovedMinor"))).isEqualTo(4_500_000);
        assertThat(lng(d.get("cumulativeRequestedMinor"))).isEqualTo(6_000_000);
        assertThat(lng(d.get("patientShareEstimateMinor"))).isEqualTo(1_500_000);
        List<Map> enhancements = (List<Map>) d.get("enhancements");
        assertThat(enhancements).hasSize(1);
        assertThat(enhancements.get(0)).containsEntry("parentId", id).containsEntry("status", "approved");
        assertThat(decidedEvents(s.e())).isEqualTo(2);
    }

    // ---- AC5: a government scheme shows its package list and flags what is outside it before submission ----
    @Test
    void ac5_aGovernmentSchemePayerFlagsLinesOutsideThePackageBeforeSubmission() {
        Setup s = setup("government_scheme", Map.of("irdai", "SCHEME-1"));
        ResponseEntity<Map> pkg = post(s.e().token(), "/v1/insurance/payers/" + s.payer() + "/packages", Map.of("code", "PKG-APP", "name", "Appendicectomy package", "rate", 12000));
        assertThat(pkg.getStatusCode()).as("%s", pkg.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(lng(pkg.getBody().get("rateMinor"))).isEqualTo(1_200_000);
        assertThat(post(s.e().token(), "/v1/insurance/payers/" + s.payer() + "/packages", Map.of("code", "pkg-app", "name", "Again", "rate", 1)).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(((List) get(s.e().token(), "/v1/insurance/payers/" + s.payer() + "/packages").getBody().get("items"))).hasSize(1);

        List<Map<String, String>> procs = List.of(Map.of("code", "PKG-APP", "description", "Appendicectomy"), Map.of("code", "ZZ-OTHER", "description", "Cosmetic work"));
        ResponseEntity<Map> check = post(s.e().token(), "/v1/insurance/preauths/package-check", Map.of("policyId", s.policy(), "procedures", procs));
        assertThat(check.getBody()).containsEntry("governmentScheme", true);
        assertThat((List) check.getBody().get("outsidePackage")).containsExactly("ZZ-OTHER");
        List<Map> views = (List<Map>) check.getBody().get("procedures");
        assertThat(views.get(0)).containsEntry("inPackage", true).containsEntry("packageName", "Appendicectomy package");
        assertThat(views.get(1)).containsEntry("inPackage", false);

        Map<String, Object> body = request(s, 20000);
        body.put("procedures", procs);
        ResponseEntity<Map> r = post(s.e().token(), "/v1/insurance/preauths", body);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat((List) r.getBody().get("outsidePackage")).containsExactly("ZZ-OTHER");
        // a procedure without its package code cannot be sent to a scheme
        Setup t = setup("government_scheme", Map.of("irdai", "SCHEME-2"));
        assertThat(create(t, 100).getBody().get("code")).isEqualTo("PROCEDURE_CODE_REQUIRED");
        // package lists belong to government schemes only
        assertThat(post(s.e().token(), "/v1/insurance/payers/" + payer(s.e(), "insurer", Map.of()) + "/packages", Map.of("code", "X", "name", "X", "rate", 1)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    // ---- AC6: partner downtime queues the request and never blocks the desk ----
    @Test
    void ac6_partnerDowntimeQueuesTheRequest_retriesWithBackoff_andTheDeskStaysUsable() {
        Setup s = insured();
        PARTNER.down.set(true);
        String id = created(s, 45000); // accepted at once, whatever the partner does
        worker.runOnce();
        Map q = pre(s, id);
        assertThat(q).containsEntry("status", "draft").containsEntry("attempts", 1);
        assertThat(q.get("lastError")).isNotNull();
        Instant next = inTenantTx(s.e().tenant().id(), () -> jdbc.queryForObject("SELECT next_attempt_at FROM preauth_requests WHERE id = ?::uuid", java.sql.Timestamp.class, id)).toInstant();
        assertThat(next).isAfter(Instant.now()); // backed off, not hammered
        int calls = PARTNER.submissions.size();
        worker.runOnce();
        assertThat(PARTNER.submissions).hasSize(calls);
        assertThat(get(s.e().token(), "/v1/insurance/preauths?status=draft").getStatusCode()).isEqualTo(HttpStatus.OK); // the desk keeps working
        assertThat(get(s.e().token(), "/v1/insurance/visits/" + s.visit() + "/coverage").getStatusCode()).isEqualTo(HttpStatus.OK);

        PARTNER.down.set(false);
        makeDue(s.e(), id);
        worker.runOnce();
        assertThat(pre(s, id)).containsEntry("status", "submitted").containsEntry("externalRef", ref(id));
        assertThat(pre(s, id).get("lastError")).isNull();
    }

    @Test
    void aSubmittedRequestWhoseWebhookWasLostIsFoundByThePoll() {
        Setup s = insured();
        String id = created(s, 45000);
        worker.runOnce();
        PARTNER.status.set(new PreauthGateway.Decision("poll-1", ref(id), PreauthGateway.Outcome.APPROVED, new BigDecimal("45000"), regionCurrency(s.e()), null));
        inTenantTx(s.e().tenant().id(), () -> jdbc.update("UPDATE preauth_requests SET next_poll_at = now() - interval '1 second' WHERE id = ?::uuid", id));
        worker.runOnce();
        assertThat(pre(s, id)).containsEntry("status", "approved").containsEntry("approvedMinor", 4_500_000).containsEntry("patientShareEstimateMinor", 0);
        assertThat(decidedEvents(s.e())).isEqualTo(1);
    }

    @Test
    void rejectionIsStored_andABadAmountOrCurrencyIsKeptAsIgnoredNotApplied() {
        Setup s = insured();
        String id = created(s, 45000);
        worker.runOnce();
        assertThat(signed("ev-x1", ref(id), "approved", null, null, null).getStatusCode()).isEqualTo(HttpStatus.OK); // approved without an amount
        assertThat(signed("ev-x2", ref(id), "approved", "30000", "XXX", null).getStatusCode()).isEqualTo(HttpStatus.OK); // another currency
        assertThat(signed("ev-x3", ref(id), "approved", "30000.005", regionCurrency(s.e()), null).getStatusCode()).isEqualTo(HttpStatus.OK); // finer than the currency
        assertThat(pre(s, id)).containsEntry("status", "submitted");
        assertThat(((List<Map>) detail(s, id).get("events")).stream().filter(x -> "ignored".equals(x.get("kind"))).count()).isEqualTo(3);
        assertThat(signed("ev-r", ref(id), "rejected", null, null, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pre(s, id)).containsEntry("status", "rejected").containsEntry("approvedMinor", 0).containsEntry("patientShareEstimateMinor", 4_500_000);
        assertThat(decidedEvents(s.e())).isEqualTo(1);
    }

    @Test
    void validation_missingDocs_openPreauthExists_payerNotOnboarded_policyOfAnotherPatient_amountFinerThanTheCurrency() {
        Setup s = insured();
        Map<String, Object> noDocs = request(s, 1000);
        noDocs.put("documentIds", List.of());
        assertThat(post(s.e().token(), "/v1/insurance/preauths", noDocs).getBody().get("code")).isEqualTo("MISSING_REQUIRED_DOCS");
        assertThat(create(s, "100.005").getBody().get("code")).isEqualTo("INVALID_AMOUNT");
        String id = created(s, 1000);
        ResponseEntity<Map> dup = create(s, 2000);
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dup.getBody().get("code")).isEqualTo("OPEN_PREAUTH_EXISTS");
        // a request that never reached the partner can be withdrawn; then a new one is allowed
        assertThat(exchange("/v1/insurance/preauths/" + id + "/cancel", HttpMethod.POST, authedJsonBody(s.e().token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(pre(s, id)).containsEntry("status", "cancelled");
        String again = created(s, 2000);
        worker.runOnce();
        ResponseEntity<Map> late = exchange("/v1/insurance/preauths/" + again + "/cancel", HttpMethod.POST, authedJsonBody(s.e().token(), Map.of()), Map.class);
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(late.getBody().get("code")).isEqualTo("PREAUTH_NOT_CANCELLABLE");

        Setup bare = setup("insurer", Map.of());
        assertThat(create(bare, 1000).getBody().get("code")).isEqualTo("PAYER_NOT_ONBOARDED");
        Setup other = insured();
        Map<String, Object> wrong = request(s, 1000);
        wrong.put("policyId", other.policy()); // a policy of another clinic's patient
        ResponseEntity<Map> w = post(s.e().token(), "/v1/insurance/preauths", wrong);
        assertThat(w.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(w.getBody().get("code")).isEqualTo("POLICY_UNKNOWN");
    }

    @Test
    void theWebhookNeedsTheHmacOfTheRawBody_andAnUnknownReferenceChangesNothing() {
        Setup s = insured();
        String id = created(s, 45000);
        worker.runOnce();
        String body = "{\"eventId\":\"ev-bad\",\"ref\":\"" + ref(id) + "\",\"outcome\":\"rejected\"}";
        assertThat(hook("nhcx", body, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(hook("nhcx", body, "00" + sign(body).substring(2)).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        ResponseEntity<Map> bad = hook("nhcx", body, "nope");
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(bad.getBody().get("code")).isEqualTo("BAD_SIGNATURE");
        assertThat(hook("other-partner", body, sign(body)).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(pre(s, id)).containsEntry("status", "submitted");
        assertThat(signed("ev-unknown", "EXT-doesnotexist", "rejected", null, null, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        String notADecision = "{\"hello\":1}";
        assertThat(hook("nhcx", notADecision, sign(notADecision)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pre(s, id)).containsEntry("status", "submitted");
    }

    @Test
    void tenantsNeverSeeEachOthersPreauths_andOnlyInsuranceEditCanChangeOne() {
        Setup a = insured();
        Setup b = insured();
        String id = created(a, 45000);
        assertThat(get(b.e().token(), "/v1/insurance/preauths/" + id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List) get(b.e().token(), "/v1/insurance/preauths").getBody().get("items")).isEmpty();
        assertThat(post(b.e().token(), "/v1/insurance/preauths/" + id + "/enhancements", Map.of("additionalAmount", 1, "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // the partner reference of A's request, signed validly, cannot move B's data: the lookup resolves A only
        worker.runOnce();
        signed("ev-cross", ref(id), "rejected", null, null, null);
        assertThat(pre(a, id)).containsEntry("status", "rejected");
        assertThat((List) get(b.e().token(), "/v1/insurance/preauths").getBody().get("items")).isEmpty();

        UUID role = seedRole(a.e().tenant().id(), "Viewer " + UUID.randomUUID(), false, new ModuleGrant("insurance", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(a.e().tenant(), role, "v" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(get(viewer, "/v1/insurance/preauths").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(viewer, "/v1/insurance/preauths/" + id).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(viewer, "/v1/insurance/preauths", request(a, 100)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(viewer, "/v1/insurance/preauths/" + id + "/enhancements", Map.of("additionalAmount", 1, "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(viewer, "/v1/insurance/preauths/" + id + "/query-responses", Map.of("text", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // the same row filtered by status
        assertThat((List) get(a.e().token(), "/v1/insurance/preauths?status=rejected").getBody().get("items")).hasSize(1);
        assertThat(get(a.e().token(), "/v1/insurance/preauths?status=bogus").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
