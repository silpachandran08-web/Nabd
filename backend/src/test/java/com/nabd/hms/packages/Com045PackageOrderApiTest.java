package com.nabd.hms.packages;

import com.nabd.hms.billing.FakePaymentGateway;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-045: browse flagged packages, buy by payment link, instance + GST invoice + card only on the paid webhook, once. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Com045PackageOrderApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    @Autowired PatientRefs refs;
    @Autowired OutboxDispatcher dispatcher;
    @Autowired PackageOrderExpiryJob expiryJob;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Clinic(SeededTenant t, String staff, String edge, UUID patient, String ref, byte[] secret) {
    }

    private static String phone() {
        return "+9197" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }

    private Clinic clinic() {
        return clinic(true);
    }

    private Clinic clinic(boolean gateway) {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        String staff = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "c45" + u + "@a.com", phone(), false));
        for (String[] tpl : List.of(new String[]{"package_card", "Hello {{1}}, your package card: {{2}} Thank you."},
                new String[]{"secure_link", "Hello {{1}}, your document: {{2}} Thank you."})) {
            inTenantTx(t.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                    + "VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', ?, 2, 'approved')", t.id(), tpl[0], "m_" + UUID.randomUUID().toString().replace("-", ""), tpl[1]));
        }
        UUID p = inTenantTx(t.id(), () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01'::date,'female') RETURNING id",
                UUID.class, t.id(), "Asha Rao", phone()));
        inTenantTx(t.id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", t.id(), p));
        String ref = inTenantTx(t.id(), () -> refs.refFor(p));
        return new Clinic(t, staff, InternalTestTokens.mint(encoder, "patient-access-edge", t.id()), p, ref, gateway ? FakePaymentGateway.connect(t.id()) : null);
    }

    /** A package of two items (list 3000), tax-inclusive 18%, price 2360, on sale. */
    private String pkg(Clinic c, String name, boolean taxInclusive, boolean flag) {
        ResponseEntity<Map> r = exchange("/v1/packages", HttpMethod.POST, authedJsonBody(c.staff(), Map.of(
                "name", name, "packageType", "session", "price", 2360.00, "taxInclusive", taxInclusive, "validityDays", 90,
                "validityStarts", "purchase_date", "graceDays", 7,
                "items", List.of(Map.of("itemType", "service_session", "name", "Facial", "quantity", 2, "unitListPrice", 1500.00, "taxRatePercent", 18)))), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("id");
        assertThat(exchange("/v1/packages/" + id + "/activate", HttpMethod.POST, authed(c.staff()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        if (flag) {
            assertThat(flag(c, id, true).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        }
        return id;
    }

    private ResponseEntity<Map> flag(Clinic c, String packageId, boolean on) {
        return exchange("/v1/packages/" + packageId + "/sell-on-whatsapp", HttpMethod.POST, authedJsonBody(c.staff(), Map.of("enabled", on)), Map.class);
    }

    private ResponseEntity<Map> catalogue(Clinic c) {
        return exchange("/internal/v1/tenants/" + c.t().id() + "/whatsapp-packages?patientRef=" + c.ref(), HttpMethod.GET, authed(c.edge()), Map.class);
    }

    private ResponseEntity<Map> buy(Clinic c, String packageId, String key) {
        return buyAs(c.edge(), c, packageId, key);
    }

    private ResponseEntity<Map> buyAs(String token, Clinic c, String packageId, String key) {
        return exchange("/internal/v1/package-orders", HttpMethod.POST, authedJsonBodyWithHeader(token, "Idempotency-Key", key,
                Map.of("tenantId", c.t().id().toString(), "patientRef", c.ref(), "packageId", packageId)), Map.class);
    }

    private String intentOf(String orderId) {
        return su.queryForObject("SELECT payment_intent_id::text FROM package_orders WHERE id = ?::uuid", String.class, orderId);
    }

    private ResponseEntity<Map> webhook(Clinic c, String eventId, String intentId, long minor) {
        String body = FakePaymentGateway.event(eventId, "payment.captured", "order_" + intentId.replace("-", ""), minor);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Razorpay-Signature", FakePaymentGateway.sign(c.secret(), body));
        return exchange("/v1/billing/gateway-webhooks/fake/" + c.t().id(), HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private long count(String sql, Object... args) {
        return su.queryForObject(sql, Long.class, args);
    }

    // ---- criterion 1: only the flagged packages are listed, with price and saving ----

    @Test
    void onlyTheFlaggedPackagesAreListedWithPriceAndSavingAndTheFlagNeedsATaxInclusivePackage() {
        Clinic c = clinic();
        String a = pkg(c, "Alpha", true, true);
        pkg(c, "Beta", true, false); // on sale, not flagged
        String g = pkg(c, "Gamma", true, true);
        ResponseEntity<Map> r = catalogue(c);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> list = (List<Map>) r.getBody().get("packages");
        assertThat(list).extracting(m -> m.get("name")).containsExactly("Alpha", "Gamma");
        assertThat(list.get(0).get("priceMinor")).isEqualTo(236000);
        assertThat(list.get(0).get("savingMinor")).isEqualTo(64000); // 3000 sum of parts - 2360
        assertThat(list.get(0).get("currency")).isEqualTo("INR");
        assertThat(r.getBody().get("lastOrderExpired")).isEqualTo(false);
        // un-flag removes it; a tax-exclusive package cannot be flagged
        assertThat(flag(c, g, false).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat((List<Map>) catalogue(c).getBody().get("packages")).hasSize(1);
        String excl = pkg(c, "Delta", false, false);
        ResponseEntity<Map> bad = flag(c, excl, true);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(bad.getBody().get("code")).isEqualTo("NOT_SELLABLE_ON_WHATSAPP");
        assertThat(a).isNotBlank();
    }

    // ---- criterion 2: Buy returns a link and creates no instance ----

    @Test
    void buyReturnsAPaymentLinkAndNoPackageInstanceExistsYet() {
        Clinic c = clinic();
        String id = pkg(c, "Alpha", true, true);
        String unflagged = pkg(c, "Beta", true, false);
        ResponseEntity<Map> r = buy(c, id, UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat((String) r.getBody().get("paymentLinkUrl")).startsWith("http");
        assertThat(r.getBody().get("expiresAt")).isNotNull();
        String orderId = (String) r.getBody().get("orderId");
        assertThat(su.queryForMap("SELECT status, amount_minor, package_instance_id FROM package_orders WHERE id = ?::uuid", orderId))
                .containsEntry("status", "pending").containsEntry("amount_minor", 236000L).containsEntry("package_instance_id", null);
        assertThat(count("SELECT count(*) FROM package_instances WHERE tenant_id = ?", c.t().id())).isZero();
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t().id())).isZero();
        assertThat(su.queryForObject("SELECT purpose FROM payment_intents WHERE id = ?::uuid", String.class, intentOf(orderId))).isEqualTo("package");
        // the same Idempotency-Key replays; a second tap with a new key gets the same open order, not a second link
        String key = UUID.randomUUID().toString();
        String first = (String) buy(c, id, key).getBody().get("orderId");
        assertThat(buy(c, id, key).getBody().get("orderId")).isEqualTo(first);
        assertThat(first).isEqualTo(orderId);
        assertThat(count("SELECT count(*) FROM package_orders WHERE tenant_id = ?", c.t().id())).isEqualTo(1);
        // not flagged: 422 and no order
        ResponseEntity<Map> no = buy(c, unflagged, UUID.randomUUID().toString());
        assertThat(no.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(no.getBody().get("code")).isEqualTo("NOT_SELLABLE_ON_WHATSAPP");
    }

    // ---- criterion 3: paid webhook makes the instance, the GST invoice and the card + invoice links, within a minute ----

    @Test
    void thePaidWebhookCreatesTheInstanceTheGstInvoiceAndSendsTheCardAndInvoiceLinks() {
        Clinic c = clinic();
        String id = pkg(c, "Alpha", true, true);
        String orderId = (String) buy(c, id, UUID.randomUUID().toString()).getBody().get("orderId");
        String intent = intentOf(orderId);
        Instant t0 = Instant.now();
        assertThat(webhook(c, "evt-45a", intent, 236000).getStatusCode()).isEqualTo(HttpStatus.OK);

        Map order = su.queryForMap("SELECT status, package_instance_id, paid_at FROM package_orders WHERE id = ?::uuid", orderId);
        assertThat(order.get("status")).isEqualTo("paid");
        String instance = order.get("package_instance_id").toString();
        Map inst = su.queryForMap("SELECT status, invoice_id, sold_by FROM package_instances WHERE id = ?::uuid", instance);
        assertThat(inst.get("status")).isEqualTo("active");
        String invoice = inst.get("invoice_id").toString();
        Map inv = su.queryForMap("SELECT status, total, tax, patient_id FROM invoices WHERE id = ?::uuid", invoice);
        assertThat(inv.get("status")).isEqualTo("paid");
        assertThat(((Number) inv.get("tax")).doubleValue()).isGreaterThan(0); // GST is on the invoice
        assertThat(((Number) inv.get("total")).doubleValue()).isEqualTo(2360.00); // tax-inclusive: the link price is the invoice total
        Map pay = su.queryForMap("SELECT method, gateway, payment_intent_id FROM invoice_payments WHERE invoice_id = ?::uuid", invoice);
        assertThat(pay.get("method")).isEqualTo("upi");
        assertThat(pay.get("gateway")).isEqualTo("fake");
        assertThat(pay.get("payment_intent_id").toString()).isEqualTo(intent);
        assertThat(su.queryForObject("SELECT status FROM payment_intents WHERE id = ?::uuid", String.class, intent)).isEqualTo("paid");
        // billing.package.sold.v1 carries channel whatsapp
        assertThat(su.queryForList("SELECT envelope->'data'->>'channel' FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'billing.package.sold.v1'", String.class, c.t().id()))
                .containsExactly("whatsapp");
        // the outbox sends the card (package_card) and the invoice link (secure_link) in the same thread
        drain(() -> count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'package_card'", c.t().id()) == 1
                && count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'secure_link'", c.t().id()) == 1);
        assertThat(Duration.between(t0, Instant.now()).toSeconds()).as("within a minute").isLessThan(60);
        assertThat(count("SELECT count(*) FROM secure_links WHERE tenant_id = ? AND document_type = 'package_card'", c.t().id())).isEqualTo(1);
        assertThat(su.queryForObject("SELECT invoice_link_sent_at IS NOT NULL FROM package_orders WHERE id = ?::uuid", Boolean.class, orderId)).isTrue();
        // the dispatcher running again sends nothing more
        dispatcher.poll();
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose IN ('package_card', 'secure_link')", c.t().id())).isEqualTo(2);
    }

    private void drain(Supplier<Boolean> until) {
        for (int i = 0; i < 8 && !until.get(); i++) dispatcher.poll();
        assertThat(until.get()).as("outbox drained to the expected state").isTrue();
    }

    // ---- criterion 5: duplicate webhook -> exactly one instance ----

    @Test
    void aDuplicatePaymentWebhookCreatesExactlyOneInstanceInvoiceAndPayment() {
        Clinic c = clinic();
        String id = pkg(c, "Alpha", true, true);
        String orderId = (String) buy(c, id, UUID.randomUUID().toString()).getBody().get("orderId");
        String intent = intentOf(orderId);
        for (int i = 0; i < 3; i++) {
            assertThat(webhook(c, "evt-dup", intent, 236000).getStatusCode()).isEqualTo(HttpStatus.OK); // same event id
        }
        assertThat(webhook(c, "evt-dup-2", intent, 236000).getStatusCode()).isEqualTo(HttpStatus.OK); // another event for the same payment
        assertThat(count("SELECT count(*) FROM package_instances WHERE tenant_id = ?", c.t().id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t().id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM invoice_payments WHERE tenant_id = ?", c.t().id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'billing.package.sold.v1'", c.t().id())).isEqualTo(1);
    }

    // ---- criterion 4: an unpaid link expires, nothing is created, the chat offers Talk to clinic ----

    @Test
    void anUnpaidLinkExpiresCreatesNothingAndTheCatalogueSaysSo() {
        Clinic c = clinic();
        String id = pkg(c, "Alpha", true, true);
        String orderId = (String) buy(c, id, UUID.randomUUID().toString()).getBody().get("orderId");
        su.update("UPDATE package_orders SET expires_at = ? WHERE id = ?::uuid", Timestamp.from(Instant.now().minusSeconds(60)), orderId);
        assertThat(expiryJob.runOnce()).isGreaterThanOrEqualTo(1);
        assertThat(su.queryForObject("SELECT status FROM package_orders WHERE id = ?::uuid", String.class, orderId)).isEqualTo("expired");
        assertThat(count("SELECT count(*) FROM package_instances WHERE tenant_id = ?", c.t().id())).isZero();
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t().id())).isZero();
        assertThat(catalogue(c).getBody().get("lastOrderExpired")).isEqualTo(true);
        // buying again after expiry makes a new order with a fresh link
        ResponseEntity<Map> again = buy(c, id, UUID.randomUUID().toString());
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getBody().get("orderId")).isNotEqualTo(orderId);
    }

    // ---- refusals ----

    @Test
    void anActivePackageRefusesASecondPurchaseAndAnotherClinicsEdgeTokenIsRefused() {
        Clinic c = clinic();
        Clinic other = clinic();
        String id = pkg(c, "Alpha", true, true);
        String orderId = (String) buy(c, id, UUID.randomUUID().toString()).getBody().get("orderId");
        webhook(c, "evt-act", intentOf(orderId), 236000);
        ResponseEntity<Map> second = buy(c, id, UUID.randomUUID().toString());
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("code")).isEqualTo("PACKAGE_ALREADY_ACTIVE");
        // the other clinic's service token cannot act for this clinic (body tenant and path tenant)
        assertThat(buyAs(other.edge(), c, id, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/internal/v1/tenants/" + c.t().id() + "/whatsapp-packages?patientRef=" + c.ref(), HttpMethod.GET, authed(other.edge()), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // RLS: the other clinic sees none of this clinic's orders
        assertThat(inTenantTx(other.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM package_orders", Long.class))).isZero();
        // a staff token is not a service identity
        assertThat(exchange("/internal/v1/package-orders", HttpMethod.POST, authedJsonBody(c.staff(), Map.of("tenantId", c.t().id().toString(),
                "patientRef", c.ref(), "packageId", id)), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void withNoGatewayConnectedBuyIs409AndLeavesNoOrder() {
        Clinic c = clinic(false);
        String id = pkg(c, "Alpha", true, true);
        ResponseEntity<Map> r = buy(c, id, UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("GATEWAY_NOT_CONNECTED");
        assertThat(count("SELECT count(*) FROM package_orders WHERE tenant_id = ?", c.t().id())).isZero();
    }
}
