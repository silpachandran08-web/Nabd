package com.nabd.hms.billing;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CheckoutApiTest extends ApiTestBase {

    // CLN-005: signing needs a registered clinician. Every staff member these tests seed is one, so they keep testing what
    // they were written for; the licence refusals themselves are covered in ClinicalLicenceApiTest.
    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private String registerPatient(String token, String name, String phone) {
        ResponseEntity<Map> resp = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "phone", phone, "dob", "1990-01-01", "gender", "male")), Map.class);
        return (String) resp.getBody().get("id");
    }

    private String checkIn(String token, String patientId, UUID doctorId) {
        ResponseEntity<Map> resp = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doctorId.toString())), Map.class);
        return (String) resp.getBody().get("id");
    }

    private void moveTo(String token, String queueEntryId, String... statuses) {
        for (String s : statuses) {
            exchange("/v1/queue/" + queueEntryId + "/status", HttpMethod.PATCH,
                    authedJsonBody(token, Map.of("status", s)), Map.class);
        }
    }

    /** Checks in a patient and walks the queue all the way to checkout_pending, ready to bill. */
    private String checkoutPendingEntry(String token, UUID doctorId, String patientName, String phone) {
        String patientId = registerPatient(token, patientName, phone);
        String queueEntryId = checkIn(token, patientId, doctorId);
        moveTo(token, queueEntryId, "waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending");
        return queueEntryId;
    }

    @Test
    void checkoutComputesTotalsMatchingLineItemsAndCompletesTheVisit() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep1@a.com", "+919700000001", false);
        String token = loginAndGetAccessToken(staff);
        String queueEntryId = checkoutPendingEntry(token, staff.id(), "C1", "+919999930001");

        // 2 x 500.00 @ 18% tax = 1000 subtotal, 180 tax, no discount -> total 1180 (whole rupee already)
        ResponseEntity<Map> resp = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "CONSULT", "chargeName", "Consultation",
                        "category", "Consultation", "quantity", 2, "unitPrice", 500.00, "taxRatePercent", 18.00)),
                "discount", 0)), Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(((Number) resp.getBody().get("subtotal")).doubleValue()).isEqualTo(1000.00);
        assertThat(((Number) resp.getBody().get("tax")).doubleValue()).isEqualTo(180.00);
        assertThat(((Number) resp.getBody().get("total")).doubleValue()).isEqualTo(1180.00);
        assertThat(((Number) resp.getBody().get("roundOff")).doubleValue()).isEqualTo(0.0);
        assertThat(resp.getBody().get("status")).isEqualTo("unpaid");
        assertThat(resp.getBody().get("invoiceNumber")).asString().startsWith("INV-");

        ResponseEntity<Map> queue = exchange("/v1/queue/" + queueEntryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "completed")), Map.class);
        // ACC-002: PATCH may never complete a visit (403), and checkout already did
        assertThat(queue.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(queueStatus(tenant.id(), queueEntryId)).isEqualTo("completed");
    }

    @Test
    void checkoutAppliesRoundOffToTheNearestWholeCurrencyUnit() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep2@a.com", "+919700000002", false);
        String token = loginAndGetAccessToken(staff);
        String queueEntryId = checkoutPendingEntry(token, staff.id(), "C2", "+919999930002");

        // 333.33 subtotal, 0% tax, no discount -> raw total 333.33, rounds to 333, round-off -0.33
        ResponseEntity<Map> resp = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X", "category", "Service",
                        "quantity", 1, "unitPrice", 333.33, "taxRatePercent", 0)),
                "discount", 0)), Map.class);

        assertThat(((Number) resp.getBody().get("total")).doubleValue()).isEqualTo(333.00);
        assertThat(((Number) resp.getBody().get("roundOff")).doubleValue()).isEqualTo(-0.33);
    }

    @Test
    void checkoutBeforeCheckoutPendingIsRejected() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep3@a.com", "+919700000003", false);
        String token = loginAndGetAccessToken(staff);
        String patientId = registerPatient(token, "C3", "+919999930003");
        String queueEntryId = checkIn(token, patientId, staff.id()); // still "checked_in", not checkout_pending

        ResponseEntity<Map> resp = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X", "category", "Service",
                        "quantity", 1, "unitPrice", 100, "taxRatePercent", 0)))), Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getBody().get("type")).asString().contains("not-checkout-pending");
    }

    @Test
    void checkingOutAgainAfterCompletionIsRejected() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep4@a.com", "+919700000004", false);
        String token = loginAndGetAccessToken(staff);
        String queueEntryId = checkoutPendingEntry(token, staff.id(), "C4", "+919999930004");
        Map<String, Object> body = Map.of("lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X",
                "category", "Service", "quantity", 1, "unitPrice", 100, "taxRatePercent", 0)));

        exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, body), Map.class);
        // checkout already moved the queue entry to 'completed' — a status this department's flow
        // has no billing checkpoint after, so a second attempt is rejected outright. (NB-355: an
        // existing invoice no longer 409s on its own — a department with more than one billing
        // checkpoint is expected to bill the SAME invoice again at a later one — but 'completed'
        // itself is never a valid checkpoint to bill from.)
        ResponseEntity<Map> second = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, body), Map.class);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(second.getBody().get("type")).asString().contains("not-checkout-pending");
    }

    private Map<String, Object> defaultDepartment(String token) {
        ResponseEntity<List> listResp = exchange("/v1/departments", HttpMethod.GET, authed(token), List.class);
        List<Map<String, Object>> departments = listResp.getBody();
        return departments.stream().filter(d -> Boolean.TRUE.equals(d.get("isDefault"))).findFirst().orElseThrow();
    }

    /** checkout() auto-advances the queue on success — this reads the actual persisted status
     * directly rather than inferring it from a subsequent PATCH's legality. */
    private String queueStatus(UUID tenantId, String queueEntryId) {
        return inTenantTx(tenantId, () -> jdbc.queryForObject(
                "SELECT status FROM queue_entries WHERE id = ?", String.class, UUID.fromString(queueEntryId)));
    }

    /** NB-355: a department whose flow bills at more than one checkpoint keeps extending the SAME
     * invoice rather than 409ing — the mechanism an interim consultation-fee stop relies on. */
    @Test
    void aSecondBillingCheckpointAppendsToTheExistingInvoiceAndRecomputesTotals() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep6@a.com", "+919700000006", false);
        String token = loginAndGetAccessToken(staff);

        String departmentId = (String) defaultDepartment(token).get("id");
        exchange("/v1/departments/" + departmentId + "/workflow", HttpMethod.POST, authedJsonBody(token, Map.of(
                "templateCode", "clinic_walkin_with_billing", "toggles", Map.of("vitals_enabled", false))), Map.class);

        String patientId = registerPatient(token, "C6", "+919999930006");
        String queueEntryId = checkIn(token, patientId, staff.id());
        moveTo(token, queueEntryId, "waiting", "billing_pending");

        ResponseEntity<Map> first = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "CONSULT", "chargeName", "Consultation",
                        "category", "Consultation", "quantity", 1, "unitPrice", 200.00, "taxRatePercent", 0.00)),
                "discount", 0)), Map.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String invoiceId = (String) first.getBody().get("id");
        assertThat(((Number) first.getBody().get("total")).doubleValue()).isEqualTo(200.00);
        assertThat(queueStatus(tenant.id(), queueEntryId)).isEqualTo("in_consult"); // auto-advanced, billing was not the last step

        moveTo(token, queueEntryId, "checkout_pending");

        ResponseEntity<Map> second = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "MED", "chargeName", "Medicine",
                        "category", "Pharmacy", "quantity", 1, "unitPrice", 50.00, "taxRatePercent", 0.00)),
                "discount", 0)), Map.class);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getBody().get("id")).isEqualTo(invoiceId);
        assertThat(((Number) second.getBody().get("total")).doubleValue()).isEqualTo(250.00);
        List<Map<String, Object>> lineItems = (List<Map<String, Object>>) second.getBody().get("lineItems");
        assertThat(lineItems).hasSize(2);
    }

    /** NB-355: "checkout with 0 payment" — the terminal checkpoint can close a visit with nothing
     * further to bill, as long as an invoice already exists from an earlier checkpoint. */
    @Test
    void terminalCheckoutWithNoNewLineItemsClosesTheVisitWithoutChangingTheTotal() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep7@a.com", "+919700000007", false);
        String token = loginAndGetAccessToken(staff);

        String departmentId = (String) defaultDepartment(token).get("id");
        exchange("/v1/departments/" + departmentId + "/workflow", HttpMethod.POST, authedJsonBody(token, Map.of(
                "templateCode", "clinic_walkin_with_billing", "toggles", Map.of("vitals_enabled", false))), Map.class);

        String patientId = registerPatient(token, "C7", "+919999930007");
        String queueEntryId = checkIn(token, patientId, staff.id());
        moveTo(token, queueEntryId, "waiting", "billing_pending");

        exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "CONSULT", "chargeName", "Consultation",
                        "category", "Consultation", "quantity", 1, "unitPrice", 200.00, "taxRatePercent", 0.00)),
                "discount", 0)), Map.class);
        moveTo(token, queueEntryId, "checkout_pending");

        ResponseEntity<Map> finalCheckout = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(), "discount", 0)), Map.class);
        assertThat(finalCheckout.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(((Number) finalCheckout.getBody().get("total")).doubleValue()).isEqualTo(200.00);
        assertThat(queueStatus(tenant.id(), queueEntryId)).isEqualTo("completed");
    }

    /** NB-355: the billing_pending precondition genuinely reflects THIS department's configured
     * sequence, not just "one of two hardcoded strings" — a queue entry that somehow ended up at
     * billing_pending without that department having a billing step configured is rejected. */
    @Test
    void checkoutAtBillingPendingIsRejectedWhenTheDepartmentHasNoBillingStepConfigured() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep8@a.com", "+919700000008", false);
        String token = loginAndGetAccessToken(staff);
        String patientId = registerPatient(token, "C8", "+919999930008");
        String queueEntryId = checkIn(token, patientId, staff.id());
        // The default department has no billing step configured — the normal PATCH path would
        // never legally reach billing_pending here, so force it directly to exercise the guard.
        inTenantTx(tenant.id(), () -> jdbc.update("UPDATE queue_entries SET status = 'billing_pending' WHERE id = ?",
                UUID.fromString(queueEntryId)));

        ResponseEntity<Map> resp = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X", "category", "Service",
                        "quantity", 1, "unitPrice", 100, "taxRatePercent", 0)))), Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getBody().get("type")).asString().contains("not-checkout-pending");
    }

    @Test
    void discountLargerThanSubtotalIsRejected() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep5@a.com", "+919700000005", false);
        String token = loginAndGetAccessToken(staff);
        String queueEntryId = checkoutPendingEntry(token, staff.id(), "C5", "+919999930005");

        ResponseEntity<Map> resp = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X", "category", "Service",
                        "quantity", 1, "unitPrice", 100, "taxRatePercent", 0)),
                "discounts", List.of(Map.of("kind", "amount", "value", 500, "reasonCode", "goodwill")))), Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(resp.getBody().get("type")).asString().contains("discount-exceeds-subtotal");
    }

    @Test
    void paymentsAccumulateToPartialThenPaid() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep6@a.com", "+919700000006", false);
        String token = loginAndGetAccessToken(staff);
        String queueEntryId = checkoutPendingEntry(token, staff.id(), "C6", "+919999930006");
        ResponseEntity<Map> invoice = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X", "category", "Service",
                        "quantity", 1, "unitPrice", 1000, "taxRatePercent", 0)))), Map.class);
        String invoiceId = (String) invoice.getBody().get("id");

        ResponseEntity<Map> partial = exchange("/v1/billing/invoices/" + invoiceId + "/payments", HttpMethod.POST,
                authedJsonBody(token, Map.of("method", "cash", "amount", 400)), Map.class);
        assertThat(partial.getBody().get("status")).isEqualTo("partial");
        assertThat(((Number) partial.getBody().get("balanceDue")).doubleValue()).isEqualTo(600.00);

        ResponseEntity<Map> paidUp = exchange("/v1/billing/invoices/" + invoiceId + "/payments", HttpMethod.POST,
                authedJsonBody(token, Map.of("method", "upi", "amount", 600)), Map.class);
        assertThat(paidUp.getBody().get("status")).isEqualTo("paid");

        ResponseEntity<Map> blocked = exchange("/v1/billing/invoices/" + invoiceId + "/payments", HttpMethod.POST,
                authedJsonBody(token, Map.of("method", "cash", "amount", 1)), Map.class);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT); // FIN-001: was 400 invoice-already-paid
    }

    @Test
    void followUpEligibleWhenSameDoctorHasARecentCompletedVisit() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep7@a.com", "+919700000007", false);
        String token = loginAndGetAccessToken(staff);
        String patientId = registerPatient(token, "C7", "+919999930007");

        String firstEntry = checkIn(token, patientId, staff.id());
        moveTo(token, firstEntry, "waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending");
        exchange("/v1/billing/checkout/" + firstEntry, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X", "category", "Service",
                        "quantity", 1, "unitPrice", 100, "taxRatePercent", 0)))), Map.class);

        String secondEntry = checkIn(token, patientId, staff.id());
        ResponseEntity<Map> context = exchange("/v1/billing/checkout/" + secondEntry, HttpMethod.GET, authed(token), Map.class);

        assertThat(context.getBody().get("followUpEligible")).isEqualTo(true);
    }

    @Test
    void otcCheckoutCreatesInvoiceWithNoPatientOrQueueEntry() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep9@a.com", "+919700000009", false);
        String token = loginAndGetAccessToken(staff);
        // PHA-010: counter sales need a non-external pharmacy mode (default is external)
        exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "Test setup")), Map.class);

        ResponseEntity<Map> charges = exchange("/v1/billing/otc-charges", HttpMethod.GET, authed(token), Map.class);
        assertThat(charges.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(charges.getBody().get("currency")).isEqualTo("INR");

        // NB-186: a counter sale — no patient record, no queue token, just an invoice.
        // H-04: the counter bills price-list items only (free text is refused), so X is in the catalogue.
        inTenantTx(tenant.id(), () -> jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount) VALUES (?, 'X', 'X', 'Service', 100)", tenant.id()));
        ResponseEntity<Map> resp = exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("chargeCode", "X", "chargeName", "X", "category", "Service",
                        "quantity", 1, "unitPrice", 100.00, "taxRatePercent", 0)),
                "discount", 0)), Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("queueEntryId")).isNull();
        assertThat(resp.getBody().get("patientId")).isNull();
        assertThat(resp.getBody().get("doctorId")).isNull();
        assertThat(resp.getBody().get("patientName")).isEqualTo("Walk-in customer");
        assertThat(((Number) resp.getBody().get("total")).doubleValue()).isEqualTo(100.00);
        assertThat(resp.getBody().get("invoiceNumber")).asString().startsWith("INV-");

        String invoiceId = (String) resp.getBody().get("id");
        ResponseEntity<Map> fetched = exchange("/v1/billing/invoices/" + invoiceId, HttpMethod.GET, authed(token), Map.class);
        assertThat(fetched.getBody().get("patientId")).isNull();
    }

    @Test
    void otcCheckoutOfAPharmacyItemDecrementsStock() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep10@a.com", "+919700000010", false);
        String token = loginAndGetAccessToken(staff);
        exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "Test setup")), Map.class);
        ResponseEntity<Map> item = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Paracetamol 500mg", "isRx", false, "hsnCode", "3004", "price", 20.00,
                "taxRatePercent", 12.00, "stockQty", 10)), Map.class);
        String code = (String) item.getBody().get("code");

        exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("chargeCode", code, "chargeName", "Paracetamol 500mg", "category", "Pharmacy",
                        "quantity", 3, "unitPrice", 20.00, "taxRatePercent", 12.00)))), Map.class);

        ResponseEntity<List> afterSale = exchange("/v1/pharmacy/items", HttpMethod.GET, authed(token), List.class);
        assertThat(((Map<?, ?>) afterSale.getBody().get(0)).get("stockQty")).isEqualTo(7);
    }

    @Test
    void checkoutContextSurfacesTheSignedPrescriptionSoBillingCanSeeWhatToDispense() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "recep11@a.com", "+919700000011", false);
        String token = loginAndGetAccessToken(staff);
        String patientId = registerPatient(token, "PRx", "+919999941011");
        String queueEntryId = checkIn(token, patientId, staff.id());
        exchange("/v1/clinical/prescriptions/" + queueEntryId, HttpMethod.PATCH, authedJsonBody(token, Map.of(
                "items", List.of(Map.of("drugName", "Amoxicillin", "dosage", "500mg", "frequency", "TDS")))), Map.class);
        exchange("/v1/clinical/prescriptions/" + queueEntryId + "/sign", HttpMethod.POST, authed(token), Map.class);
        moveTo(token, queueEntryId, "waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending");

        ResponseEntity<Map> ctx = exchange("/v1/billing/checkout/" + queueEntryId, HttpMethod.GET, authed(token), Map.class);

        List<Map> prescribed = (List<Map>) ctx.getBody().get("prescribedItems");
        assertThat(prescribed).hasSize(1);
        assertThat(prescribed.get(0).get("drugName")).isEqualTo("Amoxicillin");
    }

    @Test
    void roleWithoutBillingGrantIsForbidden() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedRole(tenant.id(), "QueueOnly", false, fullGrant("queue"), fullGrant("patients"));
        SeededStaff staff = seedStaff(tenant, roleId, "norole1@a.com", "+919700000008", false);
        String token = loginAndGetAccessToken(staff);

        ResponseEntity<Map> resp = exchange("/v1/billing/checkout/" + UUID.randomUUID(), HttpMethod.GET, authed(token), Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
