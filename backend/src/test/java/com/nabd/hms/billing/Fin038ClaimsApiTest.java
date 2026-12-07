package com.nabd.hms.billing;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.insurance.api.ApprovedPreauthSource;
import com.nabd.hms.insurance.api.ClaimSubmissionGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FIN-038: cashless claim submission, status tracking and settlement posting, against a fake claims partner (the contract of the real
 * adapter is the ClaimSubmissionGateway port; the partner sandbox is an external step). Lives in the billing test package for the
 * checkout fixtures. Seeded clinics are in the Indian market (INR), zone UTC; every payer here is the clinic's own.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Fin038ClaimsApiTest extends S10QaBillingSupport {

    /** Test doubles: the claims partner and the FIN-037 pre-auth port. State is static because the beans are shared by the cached context. */
    @TestConfiguration
    static class Fakes {
        static volatile String market = "IN";
        static volatile String submitMode = "ok"; // ok | refuse | down
        static final List<ClaimSubmissionGateway.Submission> SUBMITTED = new CopyOnWriteArrayList<>();
        static final List<String> REPLIES = new CopyOnWriteArrayList<>();
        static volatile ClaimSubmissionGateway.StatusUpdate nextStatus;

        @Bean
        ClaimSubmissionGateway fakeClaimsPartner() {
            return new ClaimSubmissionGateway() {
                public String jurisdiction() { return market; }
                public String payerIdentifierKey() { return "irdai"; }
                public Submitted submit(Submission s) {
                    if ("down".equals(submitMode)) throw new IllegalStateException("partner down");
                    if ("refuse".equals(submitMode)) throw new Refused("Missing discharge summary");
                    SUBMITTED.add(s);
                    return new Submitted("EXT-" + s.claimId().toString().substring(0, 8));
                }
                public void respond(String externalRef, String message) { REPLIES.add(externalRef + ":" + message); }
                public Optional<StatusUpdate> status(String externalRef) { return Optional.ofNullable(nextStatus); }
            };
        }
    }

    @Autowired
    private ClinicClock clock;

    @BeforeEach
    void reset() {
        Fakes.submitMode = "ok";
        Fakes.nextStatus = null;
        Fakes.SUBMITTED.clear();
        Fakes.REPLIES.clear();
    }

    private Env clinic() {
        SeededTenant t = seedTenant();
        Fakes.market = clock.region(t.id());
        UUID role = seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("queue"), fullGrant("setup"),
                fullGrant("clinical"), fullGrant("billing"), fullGrant("reports"), fullGrant("pharmacy"), fullGrant("packages"), fullGrant("nursing"),
                fullGrant("departments"), fullGrant("insurance"));
        SeededStaff owner = seedStaff(t, role, "f38" + t.id() + "@a.com", phone(), false);
        Env e = new Env(t, owner, loginAndGetAccessToken(owner));
        catalogue(t, "SVC", "Service", 500, null, 0);
        return e;
    }

    private ResponseEntity<Map> post(String token, String path, Object body) {
        return exchange(path, HttpMethod.POST, withKey(token, UUID.randomUUID().toString(), body), Map.class);
    }

    private ResponseEntity<Map> postKey(String token, String path, Object body, String key) {
        return exchange(path, HttpMethod.POST, withKey(token, key, body), Map.class);
    }

    private ResponseEntity<Map> get(String token, String path) {
        return exchange(path, HttpMethod.GET, authed(token), Map.class);
    }

    private static long lng(Object o) {
        return ((Number) o).longValue();
    }

    private static String code(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("code"));
    }

    /** An insured, billed visit: 2 x SVC = 1000, patient 20 percent, so the payer share is 800.00 = 80000 minor. Returns {invoiceId, payerId, patientId}. */
    private String[] insuredInvoice(Env e, int qty) {
        String patient = patient(e.token());
        ResponseEntity<Map> p = post(e.token(), "/v1/insurance/payers", Map.of("name", "TPA " + UUID.randomUUID(), "kind", "tpa", "identifiers", Map.of("irdai", "IRD-" + qty)));
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.CREATED);
        String payer = (String) p.getBody().get("id");
        ResponseEntity<Map> pl = post(e.token(), "/v1/insurance/payers/" + payer + "/plans", Map.of("name", "Plan", "copayPercent", 20));
        ResponseEntity<Map> pol = post(e.token(), "/v1/insurance/patients/" + patient + "/policies", Map.of("payerId", payer, "planId", pl.getBody().get("id"),
                "memberId", "M" + UUID.randomUUID().toString().substring(0, 8), "policyNumber", "POL-1", "validFrom", LocalDate.now(ZoneOffset.UTC).minusDays(30).toString(),
                "validTo", LocalDate.now(ZoneOffset.UTC).plusDays(30).toString(), "relationship", "self"));
        assertThat(pol.getStatusCode()).as("%s", pol.getBody()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> q = post(e.token(), "/v1/queue/check-in", Map.of("patientId", patient, "doctorId", e.owner().id().toString()));
        String visit = (String) q.getBody().get("id");
        move(e, visit, "waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending");
        ResponseEntity<Map> c = exchange("/v1/insurance/visits/" + visit + "/coverage", HttpMethod.PUT,
                authedJsonBody(e.token(), Map.of("mode", "insured", "policyId", pol.getBody().get("id"))), Map.class);
        assertThat(c.getStatusCode()).as("%s", c.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> inv = checkout(e.token(), visit, List.of(line("SVC", qty)));
        assertThat(inv.getStatusCode()).as("%s", inv.getBody()).isEqualTo(HttpStatus.CREATED);
        return new String[]{(String) inv.getBody().get("id"), payer, patient};
    }

    /** An approved pre-auth row for the invoice's patient and insurer, read back through the real PreauthService (FIN-037). */
    private UUID approvedPreauth(Env e, String[] inv, String ref, long approvedMinor, String currency) {
        return inTenantTx(e.tenant().id(), () -> {
            UUID policy = jdbc.queryForObject("SELECT id FROM patient_policies WHERE patient_id = ?::uuid ORDER BY created_at DESC LIMIT 1", UUID.class, inv[2]);
            return jdbc.queryForObject("INSERT INTO preauth_requests (tenant_id, patient_id, policy_id, payer_id, partner, external_ref, status, requested_minor, approved_minor, currency, created_by) "
                    + "VALUES (?,?::uuid,?,?::uuid,'test',?,'approved',?,?,?,?) RETURNING id", UUID.class, e.tenant().id(), inv[2], policy, inv[1], ref, approvedMinor, approvedMinor, currency, e.owner().id());
        });
    }

    private ResponseEntity<Map> submit(Env e, String invoice, Object... extra) {
        Map<String, Object> b = new HashMap<>(Map.of("invoiceId", invoice));
        for (int i = 0; i < extra.length; i += 2) b.put((String) extra[i], extra[i + 1]);
        return post(e.token(), "/v1/insurance/claims", b);
    }

    private String claimId(ResponseEntity<Map> r) {
        return (String) ((Map) r.getBody().get("claim")).get("claimId");
    }

    private static Map<String, Object> claim(ResponseEntity<Map> r) {
        return (Map<String, Object>) r.getBody().get("claim");
    }

    private ResponseEntity<Map> settle(Env e, String claim, String ref, long paid, Object... deductions) {
        List<Map<String, Object>> d = new ArrayList<>();
        for (int i = 0; i < deductions.length; i += 3) d.add(Map.of("amountMinor", deductions[i], "reasonCode", deductions[i + 1], "reason", deductions[i + 2]));
        return post(e.token(), "/v1/insurance/claims/" + claim + "/settlements", Map.of("settlementRef", ref, "paidMinor", paid, "deductions", d));
    }

    private Map<String, Object> row(Env e, String sql, Object... args) {
        return inTenantTx(e.tenant().id(), () -> jdbc.queryForMap(sql, args));
    }

    // ---- AC1: an approved pre-auth and a final bill: the payer share and documents are sent, the claim is 'submitted' with an external reference ----
    @Test
    void ac1_submitSendsThePayerShareWithTheApprovedPreauth_andTheClaimIsSubmittedWithAnExternalRef() {
        Env e = clinic();
        String[] inv = insuredInvoice(e, 2);
        UUID preauth = approvedPreauth(e, inv, "PA-EXT-7", 90000, "INR");

        ResponseEntity<Map> r = submit(e, inv[0], "preauthId", preauth.toString());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(claim(r).get("status")).isEqualTo("submitted");
        assertThat((String) claim(r).get("externalRef")).startsWith("EXT-");
        assertThat(lng(claim(r).get("claimedMinor"))).isEqualTo(80000);
        assertThat(claim(r).get("preauthId")).isEqualTo(preauth.toString());
        assertThat(Fakes.SUBMITTED).hasSize(1);
        assertThat(Fakes.SUBMITTED.get(0).preauthExternalRef()).isEqualTo("PA-EXT-7");
        assertThat(Fakes.SUBMITTED.get(0).claimedMinor()).isEqualTo(80000);
        assertThat(Fakes.SUBMITTED.get(0).payerIdentifier()).isEqualTo("IRD-2");
        assertThat(Fakes.SUBMITTED.get(0).lines()).extracting(ClaimSubmissionGateway.Line::code).containsExactly("SVC");
        assertThat((List<?>) r.getBody().get("lines")).hasSize(1);

        // one claim per bill and insurer
        ResponseEntity<Map> again = submit(e, inv[0]);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(again)).isEqualTo("CLAIM_EXISTS");
        assertThat(Fakes.SUBMITTED).hasSize(1);
        // a pre-auth that is not approved, or another insurer's, is refused
        ResponseEntity<Map> unknown = submit(e, insuredInvoice(e, 1)[0], "preauthId", UUID.randomUUID().toString());
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(code(unknown)).isEqualTo("PREAUTH_NOT_APPROVED");
        ResponseEntity<Map> other = submit(e, insuredInvoice(e, 1)[0], "preauthId", preauth.toString());
        assertThat(code(other)).isEqualTo("PREAUTH_PAYER_MISMATCH");
        // the real PreauthService answers: another patient's, or another currency's, approved pre-auth is refused even from the same insurer
        String[] target = insuredInvoice(e, 1);
        String[] otherPatient = insuredInvoice(e, 1);
        UUID otherPatientPreauth = approvedPreauth(e, otherPatient, "PA-EXT-8", 90000, "INR");
        assertThat(code(submit(e, target[0], "preauthId", otherPatientPreauth.toString()))).isEqualTo("PREAUTH_PAYER_MISMATCH");
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE preauth_requests SET payer_id = ?::uuid WHERE id = ?", target[1], otherPatientPreauth)); // same insurer now: only the patient differs
        assertThat(code(submit(e, target[0], "preauthId", otherPatientPreauth.toString()))).isEqualTo("PREAUTH_PATIENT_MISMATCH");
        UUID otherCurrency = approvedPreauth(e, target, "PA-EXT-9", 90000, "SAR");
        assertThat(code(submit(e, target[0], "preauthId", otherCurrency.toString()))).isEqualTo("PREAUTH_PATIENT_MISMATCH");
        UUID pending = approvedPreauth(e, target, "PA-EXT-10", 90000, "INR");
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE preauth_requests SET status = 'submitted' WHERE id = ?", pending));
        assertThat(code(submit(e, target[0], "preauthId", pending.toString()))).isEqualTo("PREAUTH_NOT_APPROVED");
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'insurance.claim_submitted' AND entity_id = ?", e.tenant().id(), UUID.fromString(claimId(r)))).isEqualTo(1);
        assertThat(count(e, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'insurance.claim.submitted.v1' AND aggregate_id = ?", e.tenant().id(), UUID.fromString(claimId(r)))).isEqualTo(1);
        // an unknown document is refused
        assertThat(code(submit(e, insuredInvoice(e, 1)[0], "documentIds", List.of(UUID.randomUUID().toString())))).isEqualTo("DOCUMENT_UNKNOWN");
    }

    @Test
    void ac1_aSelfPayBillHasNothingToClaim_andANonexistentOneIs404() {
        Env e = clinic();
        String visit = atCheckout(e);
        ResponseEntity<Map> inv = checkout(e.token(), visit, List.of(line("SVC", 1)));
        ResponseEntity<Map> r = submit(e, (String) inv.getBody().get("id"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(code(r)).isEqualTo("PAYER_SHARE_ZERO");
        assertThat(submit(e, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void submit_aPartnerThatRefusesLeavesScrubFailed_aDownPartnerLeavesADraft_andARepeatReusesTheSameClaim() {
        Env e = clinic();
        String[] inv = insuredInvoice(e, 2);
        Fakes.submitMode = "refuse";
        ResponseEntity<Map> bad = submit(e, inv[0]);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(claim(bad).get("status")).isEqualTo("scrub_failed");
        assertThat(claim(bad).get("failureReason")).isEqualTo("Missing discharge summary");
        Fakes.submitMode = "down";
        ResponseEntity<Map> down = submit(e, inv[0]);
        assertThat(down.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(code(down)).isEqualTo("CLAIM_PARTNER_UNAVAILABLE");
        Fakes.submitMode = "ok";
        ResponseEntity<Map> ok = submit(e, inv[0]);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(claim(ok).get("status")).isEqualTo("submitted");
        assertThat(claimId(ok)).isEqualTo(claimId(bad));
        assertThat(count(e, "SELECT count(*) FROM claims WHERE tenant_id = ? AND invoice_id = ?", e.tenant().id(), UUID.fromString(inv[0]))).isEqualTo(1);
    }

    // ---- AC2: a settlement posts an insurance payment and queues the deduction with its reasons; replays post nothing ----
    @Test
    void ac2_settlementPostsTheInsurancePayment_andQueuesTheDeductionWithReasons() {
        Env e = clinic();
        String[] inv = insuredInvoice(e, 2); // payer share 800.00
        String claim = claimId(submit(e, inv[0]));
        ResponseEntity<Map> s = settle(e, claim, "RA-1", 75000, 5000, "CO_PAY_CAP", "Room rent above the plan limit");
        assertThat(s.getStatusCode()).as("%s", s.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(claim(s).get("status")).isEqualTo("settled");
        assertThat(lng(claim(s).get("paidMinor"))).isEqualTo(75000);
        assertThat(lng(claim(s).get("deductedMinor"))).isEqualTo(5000);
        List<Map<String, Object>> ded = (List<Map<String, Object>>) s.getBody().get("deductions");
        assertThat(ded).hasSize(1);
        assertThat(ded.get(0)).containsEntry("reasonCode", "CO_PAY_CAP").containsEntry("decision", "pending");
        assertThat(lng(ded.get(0).get("amountMinor"))).isEqualTo(5000);
        Map<String, Object> pp = row(e, "SELECT count(*) AS n, min(method) AS method, sum(amount) AS amount, min(reference) AS ref FROM invoice_payer_payments WHERE invoice_id = ?", UUID.fromString(inv[0]));
        assertThat(lng(pp.get("n"))).isEqualTo(1);
        assertThat(pp.get("method")).isEqualTo("insurance");
        assertThat(pp.get("amount").toString()).isEqualTo("750.00");
        assertThat(pp.get("ref")).isEqualTo("RA-1");
        // the 50.00 waits for a decision: never the patient's balance
        Map<String, Object> ins = (Map<String, Object>) getInvoice(e.token(), inv[0]).getBody().get("insurance");
        assertThat(num(ins.get("payerPaid"))).isEqualTo(750.0);
        assertThat(num(ins.get("pendingDecision"))).isEqualTo(50.0);
        assertThat(count(e, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'insurance.claim.settled.v1' AND aggregate_id = ?", e.tenant().id(), UUID.fromString(claim))).isEqualTo(1);
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'insurance.claim_settlement_posted' AND entity_id = ?", e.tenant().id(), UUID.fromString(claim))).isEqualTo(1);
    }

    @Test
    void ac2_zeroDoubleSettlement_aRedeliveredRemittanceChangesNothing_andOverClaimingIsRefused() {
        Env e = clinic();
        String[] inv = insuredInvoice(e, 2);
        String claim = claimId(submit(e, inv[0]));
        assertThat(settle(e, claim, "RA-1", 30000).getStatusCode()).isEqualTo(HttpStatus.OK);
        // the same reference (with a fresh Idempotency-Key, as a partner redelivery would arrive): replayed, nothing posted
        ResponseEntity<Map> replay = settle(e, claim, "RA-1", 30000);
        assertThat(replay.getBody().get("replayed")).isEqualTo(true);
        assertThat(lng(claim(replay).get("paidMinor"))).isEqualTo(30000);
        // the same reference with other figures is a conflict, not a second payment
        ResponseEntity<Map> clash = settle(e, claim, "RA-1", 40000);
        assertThat(clash.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(clash)).isEqualTo("SETTLEMENT_REF_CONFLICT");
        // more than is left of the claim: 300 paid, 500 left
        ResponseEntity<Map> over = settle(e, claim, "RA-2", 50001);
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(code(over)).isEqualTo("SETTLEMENT_EXCEEDS_CLAIM");
        assertThat(code(settle(e, claim, "RA-3", 0))).isEqualTo("SETTLEMENT_EMPTY");
        assertThat(settle(e, claim, "RA-4", 50000).getBody().get("claim")).extracting("status").isEqualTo("settled");
        // a settled claim takes nothing more
        assertThat(code(settle(e, claim, "RA-5", 1))).isEqualTo("CLAIM_NOT_OPEN");
        Map<String, Object> pp = row(e, "SELECT count(*) AS n, sum(amount) AS amount FROM invoice_payer_payments WHERE invoice_id = ?", UUID.fromString(inv[0]));
        assertThat(lng(pp.get("n"))).isEqualTo(2);
        assertThat(pp.get("amount").toString()).isEqualTo("800.00");
        assertThat(count(e, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'insurance.claim.settled.v1' AND aggregate_id = ?", e.tenant().id(), UUID.fromString(claim))).isEqualTo(1);
    }

    @Test
    void ac2_twoSimultaneousRemittancesWithTheSameReferencePostOnce() throws Exception {
        Env e = clinic();
        String[] inv = insuredInvoice(e, 2);
        String claim = claimId(submit(e, inv[0]));
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<Map>>> results = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Callable<ResponseEntity<Map>> c = () -> {
                go.await();
                return settle(e, claim, "RA-RACE", 80000);
            };
            results.add(pool.submit(c));
        }
        go.countDown();
        int ok = 0;
        for (Future<ResponseEntity<Map>> f : results) {
            ResponseEntity<Map> r = f.get();
            assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
            ok++;
        }
        pool.shutdown();
        assertThat(ok).isEqualTo(4);
        Map<String, Object> pp = row(e, "SELECT count(*) AS n, sum(amount) AS amount FROM invoice_payer_payments WHERE invoice_id = ?", UUID.fromString(inv[0]));
        assertThat(lng(pp.get("n"))).isEqualTo(1);
        assertThat(pp.get("amount").toString()).isEqualTo("800.00");
        assertThat(count(e, "SELECT count(*) FROM claim_settlements WHERE tenant_id = ? AND claim_id = ?", e.tenant().id(), UUID.fromString(claim))).isEqualTo(1);
    }

    @Test
    void rejection_queuesTheWholeUnpaidRest_isIdempotentPerNotice_andClosesTheClaim() {
        Env e = clinic();
        String[] inv = insuredInvoice(e, 2);
        String claim = claimId(submit(e, inv[0]));
        assertThat(settle(e, claim, "RA-1", 20000).getStatusCode()).isEqualTo(HttpStatus.OK); // partially_paid
        Map<String, Object> b = Map.of("noticeRef", "REJ-1", "reasonCode", "NOT_COVERED", "reason", "Procedure excluded by the policy");
        ResponseEntity<Map> r = post(e.token(), "/v1/insurance/claims/" + claim + "/rejection", b);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(claim(r).get("status")).isEqualTo("rejected");
        List<Map<String, Object>> ded = (List<Map<String, Object>>) r.getBody().get("deductions");
        assertThat(ded).hasSize(1);
        assertThat(lng(ded.get(0).get("amountMinor"))).isEqualTo(60000);
        assertThat(post(e.token(), "/v1/insurance/claims/" + claim + "/rejection", b).getBody().get("replayed")).isEqualTo(true);
        assertThat((List<?>) ((Map) get(e.token(), "/v1/insurance/claims/" + claim).getBody()).get("deductions")).hasSize(1);
        assertThat(code(settle(e, claim, "RA-2", 100))).isEqualTo("CLAIM_NOT_OPEN");
        assertThat(code(post(e.token(), "/v1/insurance/claims/" + claim + "/rejection", Map.of("noticeRef", "REJ-2", "reasonCode", "X")))).isEqualTo("CLAIM_NOT_OPEN");
        assertThat(count(e, "SELECT count(*) FROM invoice_payer_payments WHERE invoice_id = ?", UUID.fromString(inv[0]))).isEqualTo(1);
    }

    // ---- AC3: the receivables report reconciles to the invoices' payer share ----
    @Test
    void ac3_receivablesByPayerAndAge_reconcileToTheInvoicesPayerShareLessWhatTheyPaid() {
        Env e = clinic();
        String[] a = insuredInvoice(e, 2); // 800.00
        String[] b = insuredInvoice(e, 4); // 1600.00, another payer
        String ca = claimId(submit(e, a[0]));
        String cb = claimId(submit(e, b[0]));
        settle(e, ca, "RA-1", 30000);
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE claims SET submitted_at = ? WHERE id = ?", Timestamp.from(Instant.now().minus(45, ChronoUnit.DAYS)), UUID.fromString(cb)));

        ResponseEntity<Map> r = get(e.token(), "/v1/insurance/receivables");
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> items = (List<Map<String, Object>>) r.getBody().get("items");
        assertThat(items).hasSize(2);
        Map<String, Object> pa = items.stream().filter(i -> a[1].equals(i.get("payerId"))).findFirst().orElseThrow();
        Map<String, Object> pb = items.stream().filter(i -> b[1].equals(i.get("payerId"))).findFirst().orElseThrow();
        Map<String, Object> ba = (Map<String, Object>) pa.get("buckets"), bb = (Map<String, Object>) pb.get("buckets");
        assertThat(lng(ba.get("days0to30Minor"))).isEqualTo(50000); // 800 - 300 paid
        assertThat(lng(ba.get("totalMinor"))).isEqualTo(50000);
        assertThat(lng(bb.get("days31to60Minor"))).isEqualTo(160000);
        assertThat(lng(bb.get("totalMinor"))).isEqualTo(160000);
        // reconciles to the invoices: payer share less payer paid
        for (String[] x : List.of(a, b)) {
            Map<String, Object> i = row(e, "SELECT (payer_share_minor - (SELECT COALESCE(SUM(p.amount), 0) FROM invoice_payer_payments p WHERE p.invoice_id = invoices.id) * 100)::bigint AS owed FROM invoices WHERE id = ?", UUID.fromString(x[0]));
            Map<String, Object> bk = (Map<String, Object>) items.stream().filter(it -> x[1].equals(it.get("payerId"))).findFirst().orElseThrow().get("buckets");
            assertThat(lng(bk.get("totalMinor"))).isEqualTo(lng(i.get("owed")));
        }
        // an asOf before the submission sees nothing; a later one ages the claims
        assertThat((List<?>) get(e.token(), "/v1/insurance/receivables?asOf=" + LocalDate.now(ZoneOffset.UTC).minusDays(90)).getBody().get("items")).isEmpty();
        Map<String, Object> later = ((List<Map<String, Object>>) get(e.token(), "/v1/insurance/receivables?asOf=" + LocalDate.now(ZoneOffset.UTC).plusDays(40)).getBody().get("items")).stream()
                .filter(i -> a[1].equals(i.get("payerId"))).findFirst().orElseThrow();
        assertThat(lng(((Map) later.get("buckets")).get("days31to60Minor"))).isEqualTo(50000);
    }

    // ---- AC4: an insurer's query is answered on the claim's timeline ----
    @Test
    void ac4_aQueryIsSyncedFromThePartner_andTheDeskAnswersOnTheSameTimeline() {
        Env e = clinic();
        String[] inv = insuredInvoice(e, 2);
        String claim = claimId(submit(e, inv[0]));
        assertThat(code(post(e.token(), "/v1/insurance/claims/" + claim + "/query-reply", Map.of("message", "Attached")))).isEqualTo("CLAIM_NOT_QUERIED");

        Fakes.nextStatus = new ClaimSubmissionGateway.StatusUpdate("EV-1", "queried", null, "Please send the discharge summary");
        ResponseEntity<Map> s = post(e.token(), "/v1/insurance/claims/" + claim + "/sync", Map.of());
        assertThat(s.getStatusCode()).as("%s", s.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(claim(s).get("status")).isEqualTo("queried");
        // the same partner event again changes nothing
        assertThat(claim(post(e.token(), "/v1/insurance/claims/" + claim + "/sync", Map.of())).get("status")).isEqualTo("queried");

        ResponseEntity<Map> r = post(e.token(), "/v1/insurance/claims/" + claim + "/query-reply", Map.of("message", "Discharge summary attached"));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(claim(r).get("status")).isEqualTo("under_review");
        assertThat(Fakes.REPLIES).hasSize(1);
        assertThat(Fakes.REPLIES.get(0)).endsWith(":Discharge summary attached");
        List<Map<String, Object>> events = (List<Map<String, Object>>) r.getBody().get("events");
        assertThat(events).extracting(x -> x.get("kind")).containsExactly("submitted", "query", "reply");

        Fakes.nextStatus = new ClaimSubmissionGateway.StatusUpdate("EV-2", "approved", 75000L, null);
        ResponseEntity<Map> ap = post(e.token(), "/v1/insurance/claims/" + claim + "/sync", Map.of());
        assertThat(claim(ap).get("status")).isEqualTo("approved");
        assertThat(lng(claim(ap).get("approvedMinor"))).isEqualTo(75000);
        // an approved claim does not fall back to an older partner status
        Fakes.nextStatus = new ClaimSubmissionGateway.StatusUpdate("EV-3", "under_review", null, null);
        assertThat(claim(post(e.token(), "/v1/insurance/claims/" + claim + "/sync", Map.of())).get("status")).isEqualTo("approved");
    }

    @Test
    void board_listsByStatusAndPayerWithACursor_andPermissionsAndTenantsAreEnforced() {
        Env e = clinic();
        String[] i1 = insuredInvoice(e, 2), i2 = insuredInvoice(e, 3), i3 = insuredInvoice(e, 4);
        String c1 = claimId(submit(e, i1[0])), c2 = claimId(submit(e, i2[0]));
        claimId(submit(e, i3[0]));
        settle(e, c1, "RA-1", 80000);
        ResponseEntity<Map> all = get(e.token(), "/v1/insurance/claims?limit=2");
        assertThat((List<?>) all.getBody().get("items")).hasSize(2);
        assertThat(all.getBody().get("nextCursor")).isNotNull();
        ResponseEntity<Map> page2 = get(e.token(), "/v1/insurance/claims?limit=2&cursor=" + all.getBody().get("nextCursor"));
        assertThat((List<?>) page2.getBody().get("items")).hasSize(1);
        assertThat(page2.getBody().get("nextCursor")).isNull();
        assertThat((List<?>) get(e.token(), "/v1/insurance/claims?status=settled").getBody().get("items")).hasSize(1);
        assertThat((List<?>) get(e.token(), "/v1/insurance/claims?payerId=" + i2[1]).getBody().get("items")).hasSize(1);
        assertThat(get(e.token(), "/v1/insurance/claims?cursor=garbage").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // view-only: reads, cannot submit or post; no reports module: no receivables
        UUID role = seedRole(e.tenant().id(), "Viewer " + UUID.randomUUID(), false, new ModuleGrant("insurance", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(e.tenant(), role, "v" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(get(viewer, "/v1/insurance/claims/" + c2).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(viewer, "/v1/insurance/claims", Map.of("invoiceId", i1[0])).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(settle(new Env(e.tenant(), e.owner(), viewer), c2, "X", 1).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get(viewer, "/v1/insurance/receivables").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // another clinic sees none of it
        Env other = clinic();
        assertThat(get(other.token(), "/v1/insurance/claims/" + c1).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List<?>) get(other.token(), "/v1/insurance/claims").getBody().get("items")).isEmpty();
        assertThat(settle(other, c2, "RA-9", 100).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(submit(other, i1[0]).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
