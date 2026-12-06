package com.nabd.hms.billing;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-031: membership plans, family enrolment, per-member usage, automatic MEMBER discount and the wording-review gate. */
class Fin031MembershipApiTest extends S10QaBillingSupport {

    private Map<String, Object> planBody(int consults, int maxMembers) {
        Map<String, Object> b = new HashMap<>();
        b.put("name", "Family annual");
        b.put("period", "annual");
        b.put("priceMinor", 500000);
        b.put("entitlements", List.of(Map.of("code", "CONSULT", "head", "CONS", "total", consults)));
        b.put("memberDiscounts", List.of(Map.of("head", "Product", "percent", 10)));
        b.put("maxMembers", maxMembers);
        return b;
    }

    private ResponseEntity<Map> post(String token, String path, Object body) {
        return exchange(path, HttpMethod.POST, withKey(token, UUID.randomUUID().toString(), body), Map.class);
    }

    private String plan(Env e, int consults, int maxMembers, boolean onSale) {
        ResponseEntity<Map> r = post(e.token(), "/v1/memberships/plans", planBody(consults, maxMembers));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("id");
        assertThat(r.getBody().get("status")).isEqualTo("draft");
        if (onSale) {
            ResponseEntity<Map> s = post(e.token(), "/v1/memberships/plans/" + id + "/on-sale", Map.of("wordingReviewRef", "COUNSEL-2026-14"));
            assertThat(s.getStatusCode()).as(String.valueOf(s.getBody())).isEqualTo(HttpStatus.OK);
            assertThat(s.getBody().get("status")).isEqualTo("on_sale");
        }
        return id;
    }

    private String dependant(Env e, String guardian) {
        String child = patient(e.token());
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE patients SET guardian_id = ?::uuid WHERE tenant_id = ? AND id = ?::uuid", guardian, e.tenant().id(), child));
        return child;
    }

    private ResponseEntity<Map> enrol(Env e, String plan, String holder, List<String> members) {
        return post(e.token(), "/v1/memberships/enrolments", Map.of("planId", plan, "holderPatientId", holder, "memberPatientIds", members));
    }

    private String enrolled(Env e, String plan, String holder, List<String> members) {
        ResponseEntity<Map> r = enrol(e, plan, holder, members);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody().get("invoiceId")).isNotNull();
        return (String) r.getBody().get("id");
    }

    private String visitOf(Env e, String patientId) {
        String id = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(e.token(), Map.of(
                "patientId", patientId, "doctorId", e.owner().id().toString())), Map.class).getBody().get("id");
        move(e, id, "waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending");
        return id;
    }

    private Map<String, Object> usage(Env e, String enrolment) {
        ResponseEntity<Map> r = exchange("/v1/memberships/enrolments/" + enrolment + "/usage", HttpMethod.GET, authed(e.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (Map<String, Object>) ((List<?>) r.getBody().get("entitlements")).get(0);
    }

    @Test
    void planCannotBeSoldWithoutCounselWordingReview() {
        Env e = env();
        String plan = plan(e, 8, 3, false);
        String holder = patient(e.token());
        ResponseEntity<Map> draft = enrol(e, plan, holder, List.of());
        assertThat(draft.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(draft.getBody().get("code")).isEqualTo("PLAN_NOT_ON_SALE");
        ResponseEntity<Map> blank = post(e.token(), "/v1/memberships/plans/" + plan + "/on-sale", Map.of("wordingReviewRef", " "));
        assertThat(blank.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(blank.getBody().get("code")).isEqualTo("WORDING_REVIEW_REQUIRED");
        assertThat(count(e, "SELECT count(*) FROM membership_plans WHERE status = 'on_sale'")).isZero();
        Map<String, Object> bad = planBody(8, 3);
        bad.put("entitlements", List.of(Map.of("code", "A", "head", "CONS", "total", 0)));
        ResponseEntity<Map> r = post(e.token(), "/v1/memberships/plans", bad);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(r.getBody().get("code")).isEqualTo("INVALID_ENTITLEMENT");
    }

    @Test
    void onlyLinkedFamilyAndWithinMaxMembers() {
        Env e = env();
        String holder = patient(e.token());
        String child = dependant(e, holder);
        String stranger = patient(e.token());
        String plan = plan(e, 8, 2, true);
        ResponseEntity<Map> bad = enrol(e, plan, holder, List.of(stranger));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(bad.getBody().get("code")).isEqualTo("NOT_FAMILY_LINKED");
        String child2 = dependant(e, holder);
        ResponseEntity<Map> many = enrol(e, plan, holder, List.of(child, child2));
        assertThat(many.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(many.getBody().get("code")).isEqualTo("MAX_MEMBERS");
        assertThat(count(e, "SELECT count(*) FROM membership_enrolments")).isZero();
        enrolled(e, plan, holder, List.of(child));
        assertThat(count(e, "SELECT count(*) FROM membership_members")).isEqualTo(2);
    }

    @Test
    void consultUsageIsSharedAndCountedPerMember() {
        Env e = env();
        String holder = patient(e.token());
        String b = dependant(e, holder);
        String c = dependant(e, holder);
        String enrolment = enrolled(e, plan(e, 8, 3, true), holder, List.of(b, c));
        ResponseEntity<Map> r = checkout(e.token(), visitOf(e, b), List.of(line("CONS", 1)));
        assertThat(r.getStatusCode().is2xxSuccessful()).as(String.valueOf(r.getBody())).isTrue();
        assertThat(num(r.getBody().get("total"))).isEqualTo(0.0); // included in the plan
        assertThat(num(r.getBody().get("discount"))).isEqualTo(400.0);
        Map<String, Object> u = usage(e, enrolment);
        assertThat(u.get("used")).isEqualTo(1);
        assertThat(u.get("total")).isEqualTo(8);
        List<Map<String, Object>> by = (List<Map<String, Object>>) u.get("byMember");
        assertThat(by).filteredOn(m -> b.equals(m.get("patientId"))).extracting(m -> m.get("used")).containsExactly(1);
        assertThat(by).filteredOn(m -> c.equals(m.get("patientId"))).extracting(m -> m.get("used")).containsExactly(0);
        // a second family member draws from the same pool
        checkout(e.token(), visitOf(e, c), List.of(line("CONS", 1)));
        assertThat(usage(e, enrolment).get("used")).isEqualTo(2);
        // a patient outside the family gets no included consult
        ResponseEntity<Map> out = checkout(e.token(), visitOf(e, patient(e.token())), List.of(line("CONS", 1)));
        assertThat(num(out.getBody().get("discount"))).isZero();
        assertThat(usage(e, enrolment).get("used")).isEqualTo(2);
    }

    @Test
    void memberDiscountIsAutomaticWithReasonMemberAndNeedsNoRightOrApproval() {
        Env e = env();
        catalogue(e.tenant(), "PROD1", "Product", 100, null, 0);
        String holder = patient(e.token());
        enrolled(e, plan(e, 8, 3, true), holder, List.of());
        String desk = tokenFor(e, "deskNoDiscount", true, true, false, false, true); // no discount right
        ResponseEntity<Map> r = checkout(desk, visitOf(e, holder), List.of(line("PROD1", 2)));
        assertThat(r.getStatusCode().is2xxSuccessful()).as(String.valueOf(r.getBody())).isTrue();
        assertThat(num(r.getBody().get("discount"))).isEqualTo(20.0);
        assertThat(num(r.getBody().get("total"))).isEqualTo(180.0);
        String invoice = (String) r.getBody().get("id");
        assertThat(count(e, "SELECT count(*) FROM invoice_discounts WHERE invoice_id = ?::uuid AND reason_code = 'member' AND approval_id IS NULL", invoice)).isEqualTo(1);
        // without the plan the same desk still cannot discount
        ResponseEntity<Map> plain = checkout(desk, visitOf(e, patient(e.token())), List.of(line("PROD1", 1)), "discount", 5);
        assertThat(plain.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void exhaustedEntitlementIsBilledNormallyWithNoticeAndVoidGivesTheUnitBack() {
        Env e = env();
        String holder = patient(e.token());
        String enrolment = enrolled(e, plan(e, 1, 3, true), holder, List.of());
        ResponseEntity<Map> first = checkout(e.token(), visitOf(e, holder), List.of(line("CONS", 1)));
        assertThat(num(first.getBody().get("total"))).isZero();
        assertThat(first.getHeaders().getFirst("X-Membership-Notice")).isNull();
        ResponseEntity<Map> second = checkout(e.token(), visitOf(e, holder), List.of(line("CONS", 1)));
        assertThat(num(second.getBody().get("total"))).isEqualTo(150.0); // same patient, follow-up tier: billed at the normal price
        assertThat(second.getHeaders().getFirst("X-Membership-Notice")).isEqualTo("ENTITLEMENT_EXHAUSTED");
        assertThat(usage(e, enrolment).get("exhausted")).isEqualTo(true);
        ResponseEntity<Map> v = exchange("/v1/billing/invoices/" + first.getBody().get("id") + "/void", HttpMethod.POST,
                authedJsonBody(e.token(), Map.of("reason", "wrong patient")), Map.class);
        assertThat(v.getStatusCode()).as(String.valueOf(v.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(usage(e, enrolment).get("used")).isEqualTo(0);
    }

    @Test
    void anotherClinicCannotSeeTheEnrolment() {
        Env a = env();
        Env b = env();
        String holder = patient(a.token());
        String enrolment = enrolled(a, plan(a, 8, 3, true), holder, List.of());
        assertThat(exchange("/v1/memberships/enrolments/" + enrolment + "/usage", HttpMethod.GET, authed(b.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
