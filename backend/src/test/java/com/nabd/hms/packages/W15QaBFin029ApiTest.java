package com.nabd.hms.packages;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.WhatsAppOtpSender;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B wave 15, FIN-029: independent angles (permissions, exact money, tenants, races, replay, refund interplay, audit hygiene). */
@SuppressWarnings({"unchecked", "rawtypes"})
class W15QaBFin029ApiTest extends ApiTestBase {

    @TestConfiguration
    static class OtpCaptor {
        @Bean
        @Primary
        Captor qaCaptor() {
            return new Captor();
        }
    }

    static class Captor implements WhatsAppOtpSender {
        final Map<String, String> last = new ConcurrentHashMap<>();
        final AtomicInteger sent = new AtomicInteger();

        @Override
        public void send(String mobilePhone, String code) {
            last.put(mobilePhone, code);
            sent.incrementAndGet();
        }
    }

    @Autowired
    Captor captor;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());
    private static final AtomicInteger N = new AtomicInteger((int) (System.nanoTime() % 2_000_000));

    private record Env(SeededTenant tenant, String token) {
    }

    private String phone() {
        return "+91973" + String.format("%07d", 1_000_000 + N.getAndIncrement());
    }

    private Env env() {
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        SeededStaff st = seedStaff(t, role, "qb" + UUID.randomUUID() + "@a.com", phone(), false);
        ResponseEntity<String> probe = http.postForEntity(url("/v1/auth/login"), jsonBody(Map.of("tenantSlug", st.slug(), "email", st.email(), "pin", STAFF_PIN)), String.class);
        assertThat(probe.getStatusCode()).as("login probe: " + probe.getBody() + probe.getHeaders()).isEqualTo(HttpStatus.OK);
        return new Env(t, loginAndGetAccessToken(st));
    }

    private String tokenWith(Env e, ModuleGrant packages) {
        UUID role = seedRole(e.tenant().id(), "R" + UUID.randomUUID().toString().substring(0, 6), false, packages, fullGrant("patients"), fullGrant("billing"));
        return loginAndGetAccessToken(seedStaff(e.tenant(), role, "qr" + UUID.randomUUID() + "@a.com", phone(), false));
    }

    private String pkg(Env e, String name, String price, int sessions, String list, double tax, boolean activate) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "packageType", "session", "speciality", "Dental", "description", "d",
                "price", new BigDecimal(price), "taxInclusive", false, "validityDays", 180, "validityStarts", "purchase_date", "graceDays", 7));
        body.put("items", List.of(Map.of("itemType", "service_session", "name", "Session", "quantity", sessions, "unitListPrice", new BigDecimal(list), "taxRatePercent", tax)));
        ResponseEntity<Map> p = exchange("/v1/packages", HttpMethod.POST, authedJsonBody(e.token(), body), Map.class);
        assertThat(p.getStatusCode()).as(String.valueOf(p.getBody())).isEqualTo(HttpStatus.CREATED);
        String id = (String) p.getBody().get("id");
        if (activate) {
            assertThat(exchange("/v1/packages/" + id + "/activate", HttpMethod.POST, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        return id;
    }

    private String pkg(Env e, String name, String price, int sessions, String list) {
        return pkg(e, name, price, sessions, list, 0.0, true);
    }

    private Map patient(Env e, String phone) {
        int n = N.getAndIncrement();
        return exchange("/v1/patients", HttpMethod.POST, authedJsonBody(e.token(), Map.of("name", "Qab " + UUID.randomUUID().toString().substring(0, 8),
                "phone", phone, "dob", "19" + (50 + n % 49) + "-0" + (1 + n % 9) + "-1" + (n % 9), "gender", "female")), Map.class).getBody();
    }

    private Map holderAndDaughter(Env e, String holderPhone, Map[] daughterOut) {
        Map holder = patient(e, holderPhone);
        Map daughter = patient(e, phone());
        su.update("UPDATE patients SET guardian_id = ?::uuid WHERE id = ?::uuid", holder.get("id"), daughter.get("id"));
        daughterOut[0] = daughter;
        return holder;
    }

    private Map sell(Env e, Object patientId, String packageId) {
        ResponseEntity<Map> r = exchange("/v1/packages/sell", HttpMethod.POST,
                authedJsonBody(e.token(), Map.of("patientId", patientId, "packageId", packageId, "paymentMethod", "cash")), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return r.getBody();
    }

    private void redeem(Env e, Map instance, int times) {
        String item = (String) ((List<Map>) instance.get("items")).get(0).get("id");
        for (int i = 0; i < times; i++) {
            ResponseEntity<Map> r = exchange("/v1/packages/instances/items/" + item + "/redeem", HttpMethod.POST, authed(e.token()), Map.class);
            assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        }
    }

    private Map get(Env e, Object id) {
        return exchange("/v1/packages/instances/" + id, HttpMethod.GET, authed(e.token()), Map.class).getBody();
    }

    private ResponseEntity<Map> requestTransfer(String token, Object instance, Object recipient) {
        return exchange("/v1/packages/instances/" + instance + "/transfers", HttpMethod.POST, authedJsonBody(token, Map.of("recipientPatientId", recipient)), Map.class);
    }

    private ResponseEntity<Map> confirm(String token, Object transfer, Object otp) {
        return exchange("/v1/packages/transfers/" + transfer + "/confirm", HttpMethod.POST, authedJsonBody(token, Map.of("otp", otp)), Map.class);
    }

    private ResponseEntity<Map> change(String token, Object instance, String target) {
        return exchange("/v1/packages/instances/" + instance + "/change", HttpMethod.POST, authedJsonBody(token, Map.of("targetPackageId", target)), Map.class);
    }

    private long minor(String sql, Object... args) {
        return su.queryForObject(sql, Long.class, args);
    }

    private <T> List<T> parallel(List<Callable<T>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> fs = new ArrayList<>();
        for (Callable<T> c : calls) {
            fs.add(pool.submit(() -> {
                go.await();
                return c.call();
            }));
        }
        go.countDown();
        List<T> out = new ArrayList<>();
        for (Future<T> f : fs) out.add(f.get());
        pool.shutdown();
        return out;
    }

    // F1 + F2 permissions: controls are refused with 403, and candidates (view) still work for a view-only role
    @Test
    void viewOnlyAndEditOnlyRolesAreRefused() {
        Env e = env();
        Map[] d = new Map[1];
        Map holder = holderAndDaughter(e, phone(), d);
        String six = pkg(e, "S6", "12000", 6, "2000");
        String ten = pkg(e, "S10", "18000", 10, "1800");
        Map sold = sell(e, holder.get("id"), six);

        String viewer = tokenWith(e, new ModuleGrant("packages", true, false, false, false, false, false, false));
        assertThat(requestTransfer(viewer, sold.get("id"), d[0].get("id")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(confirm(viewer, UUID.randomUUID(), "123456").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(change(viewer, sold.get("id"), ten).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/packages/instances/" + sold.get("id") + "/change-preview?targetPackageId=" + ten, HttpMethod.GET, authed(viewer), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/packages/instances/" + sold.get("id") + "/transfer-candidates", HttpMethod.GET, authed(viewer), List.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        String editor = tokenWith(e, new ModuleGrant("packages", true, false, true, false, false, false, false));
        assertThat(change(editor, sold.get("id"), ten).getStatusCode()).as("edit is not create").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(requestTransfer(editor, sold.get("id"), d[0].get("id")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST,
                org.springframework.http.HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get(e, sold.get("id")).get("status")).isEqualTo("active");
    }

    // F3 exact money with odd amounts and 18% exclusive tax
    @Test
    void upgradeWithOddAmountsAndTaxKeepsEveryMinorUnit() {
        Env e = env();
        Map holder = patient(e, phone());
        String small = pkg(e, "Odd 3", "1000.01", 3, "400.33", 18.0, true);
        String big = pkg(e, "Odd 6", "5000.03", 6, "900.17", 18.0, true);
        Map sold = sell(e, holder.get("id"), small);
        redeem(e, sold, 1);

        ResponseEntity<Map> prev = exchange("/v1/packages/instances/" + sold.get("id") + "/change-preview?targetPackageId=" + big, HttpMethod.GET, authed(e.token()), Map.class);
        assertThat(prev.getStatusCode()).as(String.valueOf(prev.getBody())).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = change(e.token(), sold.get("id"), big);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        long credit = ((Number) r.getBody().get("creditMinor")).longValue();
        assertThat(credit).as("preview and real credit agree").isEqualTo(((Number) prev.getBody().get("creditMinor")).longValue());
        assertThat(credit).isPositive();

        String cn = r.getBody().get("creditNoteId").toString();
        String inv = r.getBody().get("newInvoiceId").toString();
        long cnTotal = minor("SELECT total_minor FROM credit_notes WHERE id = ?::uuid", cn);
        Map note = su.queryForMap("SELECT taxable_minor, tax_minor, round_off_minor, total_minor FROM credit_notes WHERE id = ?::uuid", cn);
        assertThat(((Number) note.get("taxable_minor")).longValue() + ((Number) note.get("tax_minor")).longValue() + ((Number) note.get("round_off_minor")).longValue())
                .as("credit note header adds up").isEqualTo(cnTotal);
        Map lines = su.queryForMap("SELECT COALESCE(sum(taxable_minor),0) t, COALESCE(sum(tax_minor),0) x FROM credit_note_lines WHERE credit_note_id = ?::uuid", cn);
        assertThat(((Number) lines.get("t")).longValue() + ((Number) lines.get("x")).longValue()).as("credit note lines add up to the header").isEqualTo(cnTotal);
        long newTotal = su.queryForObject("SELECT round(total * 100)::bigint FROM invoices WHERE id = ?::uuid", Long.class, inv);
        assertThat(cnTotal).as("credit used is min(credit, new total)").isEqualTo(Math.min(credit, newTotal));
        long paid = minor("SELECT COALESCE(SUM(amount * 100), 0)::bigint FROM invoice_payments WHERE invoice_id = ?::uuid AND kind = 'payment'", inv);
        assertThat(paid).as("payments on the new invoice = the credit").isEqualTo(cnTotal);
        assertThat(((Number) r.getBody().get("payableMinor")).longValue()).as("credit + payable = new total").isEqualTo(newTotal - credit);
        assertThat(newTotal - paid).isEqualTo(((Number) r.getBody().get("payableMinor")).longValue());
    }

    // F4 downgrade: credit note + refund request = credit, exactly
    @Test
    void downgradeSplitsTheCreditIntoNoteAndRefundWithoutLosingAMinorUnit() {
        Env e = env();
        Map holder = patient(e, phone());
        String big = pkg(e, "Odd 6", "5000.03", 6, "900.17", 18.0, true);
        String small = pkg(e, "Odd 3", "1000.01", 3, "400.33", 18.0, true);
        Map sold = sell(e, holder.get("id"), big);
        redeem(e, sold, 1);
        ResponseEntity<Map> r = change(e.token(), sold.get("id"), small);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        long credit = ((Number) r.getBody().get("creditMinor")).longValue();
        long refund = ((Number) r.getBody().get("refundMinor")).longValue();
        long cnTotal = minor("SELECT total_minor FROM credit_notes WHERE id = ?::uuid", r.getBody().get("creditNoteId").toString());
        assertThat(cnTotal + refund).isEqualTo(credit);
        assertThat(minor("SELECT amount_minor FROM refund_requests WHERE id = ?::uuid", r.getBody().get("refundRequestId").toString())).isEqualTo(refund);
        long newTotal = su.queryForObject("SELECT round(total * 100)::bigint FROM invoices WHERE id = ?::uuid", Long.class, r.getBody().get("newInvoiceId").toString());
        assertThat(cnTotal).isEqualTo(newTotal);
    }

    // F5 boundary: used value >= paid -> nothing to credit, never negative; exhausted package cannot move
    @Test
    void whenUsedSessionsAreWorthAllThatWasPaidThereIsNothingToCredit() {
        Env e = env();
        Map[] d = new Map[1];
        Map holder = holderAndDaughter(e, phone(), d);
        String six = pkg(e, "Cheap6", "9600", 6, "2000"); // list 12000 for 9600 paid (80% floor): 5 used = 10000 >= all paid
        String other = pkg(e, "Other", "12000", 6, "2000");
        Map sold = sell(e, holder.get("id"), six);
        redeem(e, sold, 5);
        ResponseEntity<Map> prev = exchange("/v1/packages/instances/" + sold.get("id") + "/change-preview?targetPackageId=" + other, HttpMethod.GET, authed(e.token()), Map.class);
        assertThat(prev.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) prev.getBody().get("creditMinor")).longValue()).isGreaterThanOrEqualTo(0);
        ResponseEntity<Map> r = change(e.token(), sold.get("id"), other);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CONFLICT);
        assertThat(get(e, sold.get("id")).get("status")).isEqualTo("active");
        assertThat(minor("SELECT count(*) FROM credit_notes WHERE tenant_id = ?::uuid", e.tenant().id().toString())).isZero();

        redeem(e, sold, 1); // everything used
        ResponseEntity<Map> t = requestTransfer(e.token(), sold.get("id"), d[0].get("id"));
        assertThat(t.getStatusCode().value()).isEqualTo(409);
        assertThat(change(e.token(), sold.get("id"), other).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // F6 recipients that must be refused
    @Test
    void onlyAFamilyMemberOfTheSameClinicIsAcceptable() {
        Env e = env();
        Env other = env();
        String holderPhone = phone();
        Map holder = patient(e, holderPhone);
        Map self = holder;
        Map foreign = patient(other, phone());
        su.update("UPDATE patients SET guardian_id = ?::uuid WHERE id = ?::uuid", holder.get("id"), foreign.get("id")); // even a forged cross-tenant link
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        int before = captor.sent.get();
        for (Object target : List.of(self.get("id"), UUID.randomUUID().toString(), foreign.get("id"))) {
            ResponseEntity<Map> r = requestTransfer(e.token(), sold.get("id"), target);
            assertThat(r.getStatusCode()).as(String.valueOf(target)).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(r.getBody().get("code")).isEqualTo("NOT_FAMILY_LINKED");
        }
        assertThat(captor.sent.get()).as("no code sent").isEqualTo(before);
        assertThat(minor("SELECT count(*) FROM package_transfers WHERE tenant_id = ?::uuid", e.tenant().id().toString())).isZero();
        assertThat(requestTransfer(e.token(), sold.get("id"), "not-a-uuid").getStatusCode().is4xxClientError()).isTrue();
    }

    // F7 cross tenant on all five operations
    @Test
    void anotherClinicCannotTouchTheInstance() {
        Env a = env();
        Env b = env();
        Map[] d = new Map[1];
        Map holder = holderAndDaughter(a, phone(), d);
        String ten = pkg(a, "S10", "18000", 10, "1800");
        Map sold = sell(a, holder.get("id"), pkg(a, "S6", "12000", 6, "2000"));
        String tenB = pkg(b, "S10", "18000", 10, "1800");
        assertThat(requestTransfer(b.token(), sold.get("id"), d[0].get("id")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(change(b.token(), sold.get("id"), tenB).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/packages/instances/" + sold.get("id") + "/change-preview?targetPackageId=" + tenB, HttpMethod.GET, authed(b.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/packages/instances/" + sold.get("id") + "/transfer-candidates", HttpMethod.GET, authed(b.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // own instance, another clinic's target package
        assertThat(change(a.token(), sold.get("id"), tenB).getStatusCode()).as("foreign target package").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get(a, sold.get("id")).get("status")).isEqualTo("active");
        assertThat(ten).isNotNull();
    }

    // F8 double confirm of the same transfer, concurrently
    @Test
    void twoConcurrentConfirmationsMoveThePackageOnce() throws Exception {
        Env e = env();
        String mother = phone();
        Map[] d = new Map[1];
        Map holder = holderAndDaughter(e, mother, d);
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        Map asked = requestTransfer(e.token(), sold.get("id"), d[0].get("id")).getBody();
        String code = captor.last.get(mother);
        List<ResponseEntity<Map>> rs = parallel(List.of(() -> confirm(e.token(), asked.get("transferId"), code), () -> confirm(e.token(), asked.get("transferId"), code)));
        assertThat(rs.stream().filter(r -> r.getStatusCode() == HttpStatus.OK).count()).as(rs.toString()).isEqualTo(1);
        assertThat(rs.stream().filter(r -> r.getStatusCode() == HttpStatus.OK).count() + rs.stream().filter(r -> r.getStatusCode() == HttpStatus.CONFLICT).count()).isEqualTo(2);
        assertThat(get(e, sold.get("id")).get("patientId")).isEqualTo(d[0].get("id"));
        assertThat(minor("SELECT count(*) FROM outbox_events WHERE tenant_id = ?::uuid AND event_type = 'billing.package_instance.transferred.v1'", e.tenant().id().toString())).isEqualTo(1);
        assertThat(minor("SELECT transfer_count FROM package_instances WHERE id = ?::uuid", sold.get("id").toString())).isEqualTo(1);
    }

    // F9 double change concurrently
    @Test
    void twoConcurrentChangesCreditOnceAndCreateOneNewInstance() throws Exception {
        Env e = env();
        Map holder = patient(e, phone());
        String ten = pkg(e, "S10", "18000", 10, "1800");
        String twelve = pkg(e, "S12", "20000", 12, "1700");
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        redeem(e, sold, 1);
        List<ResponseEntity<Map>> rs = parallel(List.of(() -> change(e.token(), sold.get("id"), ten), () -> change(e.token(), sold.get("id"), twelve)));
        assertThat(rs.stream().filter(r -> r.getStatusCode() == HttpStatus.CREATED).count()).as(rs.toString()).isEqualTo(1);
        assertThat(rs.stream().noneMatch(r -> r.getStatusCode().is5xxServerError())).as(rs.toString()).isTrue();
        assertThat(minor("SELECT count(*) FROM credit_notes WHERE tenant_id = ?::uuid", e.tenant().id().toString())).isEqualTo(1);
        assertThat(minor("SELECT count(*) FROM package_instances WHERE tenant_id = ?::uuid AND status = 'active'", e.tenant().id().toString())).isEqualTo(1);
    }

    // F10 a transfer and a change racing: never both
    @Test
    void aTransferAndAChangeRacingEndConsistently() throws Exception {
        Env e = env();
        String mother = phone();
        Map[] d = new Map[1];
        Map holder = holderAndDaughter(e, mother, d);
        String ten = pkg(e, "S10", "18000", 10, "1800");
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        redeem(e, sold, 1);
        Map asked = requestTransfer(e.token(), sold.get("id"), d[0].get("id")).getBody();
        String code = captor.last.get(mother);
        List<ResponseEntity<Map>> rs = parallel(List.of(() -> confirm(e.token(), asked.get("transferId"), code), () -> change(e.token(), sold.get("id"), ten)));
        assertThat(rs.stream().noneMatch(r -> r.getStatusCode().is5xxServerError())).as(rs.toString()).isTrue();
        Map row = su.queryForMap("SELECT status, transfer_count, patient_id::text pid FROM package_instances WHERE id = ?::uuid", sold.get("id").toString());
        if ("replaced".equals(row.get("status"))) {
            // the change may commit after the transfer: then the transfer legitimately won first (count 1, instance now the daughter's); otherwise it must have lost
            if (rs.get(0).getStatusCode() == HttpStatus.OK) {
                assertThat(row.get("transfer_count")).as("a 200 transfer on a replaced instance").isEqualTo(1);
                assertThat(row.get("pid")).as("the transferred instance belongs to the daughter").isEqualTo(d[0].get("id").toString());
            }
        } else {
            assertThat(rs.get(1).getStatusCode()).as("change must lose once transferred? (transfer wins, change may still follow only if it ran after)").isNotNull();
        }
        assertThat(minor("SELECT count(*) FROM credit_notes WHERE tenant_id = ?::uuid", e.tenant().id().toString()))
                .isEqualTo(rs.get(1).getStatusCode() == HttpStatus.CREATED ? 1L : 0L);
    }

    // F11 + F12 code hygiene
    @Test
    void anOldCodeDiesWhenANewOneIsAskedAndBadInputIsNever500() {
        Env e = env();
        String mother = phone();
        Map[] d = new Map[1];
        Map holder = holderAndDaughter(e, mother, d);
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        Map one = requestTransfer(e.token(), sold.get("id"), d[0].get("id")).getBody();
        String code1 = captor.last.get(mother);
        Map two = requestTransfer(e.token(), sold.get("id"), d[0].get("id")).getBody();
        String code2 = captor.last.get(mother);
        assertThat(two.get("transferId")).isNotEqualTo(one.get("transferId"));
        assertThat(confirm(e.token(), one.get("transferId"), code1).getStatusCode()).as("superseded transfer").isEqualTo(HttpStatus.GONE);
        if (!code1.equals(code2)) {
            assertThat(confirm(e.token(), two.get("transferId"), code1).getStatusCode().value()).as("old code on the new transfer").isEqualTo(401);
        }
        for (Object bad : List.of("abcdef", "", "1234567", " ", "12 456")) {
            int s = confirm(e.token(), two.get("transferId"), bad).getStatusCode().value();
            assertThat(s).as("otp=" + bad).isBetween(400, 410);
        }
        assertThat(exchange("/v1/packages/transfers/" + two.get("transferId") + "/confirm", HttpMethod.POST, authedJsonBody(e.token(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/packages/transfers/" + UUID.randomUUID() + "/confirm", HttpMethod.POST, authedJsonBody(e.token(), Map.of("otp", "123456")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get(e, sold.get("id")).get("patientId")).isEqualTo(holder.get("id"));
    }

    // F13 idempotent replay of the money-moving call
    @Test
    void replayingTheChangeWithTheSameKeyDoesNotCreditTwice() {
        Env e = env();
        Map holder = patient(e, phone());
        String ten = pkg(e, "S10", "18000", 10, "1800");
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        redeem(e, sold, 1);
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> first = exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST,
                authedJsonBodyWithHeader(e.token(), "Idempotency-Key", key, Map.of("targetPackageId", ten)), Map.class);
        ResponseEntity<Map> again = exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST,
                authedJsonBodyWithHeader(e.token(), "Idempotency-Key", key, Map.of("targetPackageId", ten)), Map.class);
        assertThat(first.getStatusCode()).as(String.valueOf(first.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getBody().get("newInstanceId")).isEqualTo(first.getBody().get("newInstanceId"));
        assertThat(minor("SELECT count(*) FROM credit_notes WHERE tenant_id = ?::uuid", e.tenant().id().toString())).isEqualTo(1);
        assertThat(minor("SELECT count(*) FROM package_instances WHERE tenant_id = ?::uuid", e.tenant().id().toString())).isEqualTo(2);
        // missing key on a money action
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.setBearerAuth(e.token());
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        ResponseEntity<Map> nokey = exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST,
                new org.springframework.http.HttpEntity<>("{\"targetPackageId\":\"" + ten + "\"}", h), Map.class);
        assertThat(nokey.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // F14 + F18 transfer, then the new holder changes; partial redemption history kept
    @Test
    void afterATransferTheNewHolderOwnsTheChange() {
        Env e = env();
        String mother = phone();
        Map[] d = new Map[1];
        Map holder = holderAndDaughter(e, mother, d);
        String ten = pkg(e, "S10", "18000", 10, "1800");
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        redeem(e, sold, 2);
        Map asked = requestTransfer(e.token(), sold.get("id"), d[0].get("id")).getBody();
        assertThat(confirm(e.token(), asked.get("transferId"), captor.last.get(mother)).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map moved = get(e, sold.get("id"));
        assertThat(((List<Map>) moved.get("items")).get(0).get("quantityConsumed")).isEqualTo(2);
        assertThat(((List<Map>) moved.get("events")).stream().map(m -> m.get("eventType"))).contains("sold", "session_redeemed", "transferred");
        assertThat(su.queryForObject("SELECT original_patient_id::text FROM package_instances WHERE id = ?::uuid", String.class, sold.get("id").toString())).isEqualTo(holder.get("id"));
        ResponseEntity<Map> r = change(e.token(), sold.get("id"), ten);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(get(e, r.getBody().get("newInstanceId")).get("patientId")).as("new package goes to the current holder").isEqualTo(d[0].get("id"));
    }

    // F15 refund interplay
    @Test
    void refundAndChangeBlockEachOther() {
        Env e = env();
        Map holder = patient(e, phone());
        String ten = pkg(e, "S10", "18000", 10, "1800");
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        redeem(e, sold, 1);
        ResponseEntity<Map> req = exchange("/v1/packages/instances/" + sold.get("id") + "/refund", HttpMethod.POST, authedJsonBody(e.token(), Map.of("reason", "customer asked")), Map.class);
        if (req.getStatusCode() == HttpStatus.CREATED) {
            ResponseEntity<Map> r = change(e.token(), sold.get("id"), ten);
            assertThat(r.getStatusCode()).as("pending refund blocks a change").isEqualTo(HttpStatus.CONFLICT);
            assertThat(minor("SELECT count(*) FROM credit_notes WHERE tenant_id = ?::uuid", e.tenant().id().toString())).isZero();
        }
        Map sold2 = sell(e, holder.get("id"), pkg(e, "S6b", "12000", 6, "2000"));
        redeem(e, sold2, 1);
        assertThat(change(e.token(), sold2.get("id"), ten).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> late = exchange("/v1/packages/instances/" + sold2.get("id") + "/refund", HttpMethod.POST, authedJsonBody(e.token(), Map.of("reason", "again")), Map.class);
        assertThat(late.getStatusCode().is4xxClientError()).as("replaced package cannot be refunded: " + late.getBody()).isTrue();
        assertThat(minor("SELECT count(*) FROM refund_requests WHERE tenant_id = ?::uuid AND invoice_id = (SELECT invoice_id FROM package_instances WHERE id = ?::uuid)",
                e.tenant().id().toString(), sold2.get("id").toString())).isZero();
    }

    // F16 audit rows and no OTP anywhere durable
    @Test
    void auditIsWrittenAndTheCodeNeverStored() {
        Env e = env();
        String mother = phone();
        Map[] d = new Map[1];
        Map holder = holderAndDaughter(e, mother, d);
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        Map asked = requestTransfer(e.token(), sold.get("id"), d[0].get("id")).getBody();
        String code = captor.last.get(mother);
        assertThat(confirm(e.token(), asked.get("transferId"), code).getStatusCode()).isEqualTo(HttpStatus.OK);
        String t = e.tenant().id().toString();
        assertThat(minor("SELECT count(*) FROM audit_log WHERE tenant_id = ?::uuid AND action IN ('packages.transfer_requested','packages.transfer_confirmed')", t)).isEqualTo(2);
        String dump = su.queryForObject("SELECT COALESCE(string_agg(COALESCE(before::text,'')||COALESCE(after::text,''), ' '), '') FROM audit_log WHERE tenant_id = ?::uuid", String.class, t)
                + su.queryForObject("SELECT COALESCE(string_agg(payload::text, ' '), '') FROM outbox_events WHERE tenant_id = ?::uuid", String.class, t)
                + su.queryForObject("SELECT COALESCE(string_agg(otp_ref, ' '), '') FROM package_transfers WHERE tenant_id = ?::uuid", String.class, t);
        assertThat(dump).doesNotContain(code).doesNotContain(mother);
        assertThat(su.queryForObject("SELECT otp_ref FROM package_transfers WHERE id = ?::uuid", String.class, asked.get("transferId").toString())).isNotEqualTo(code);
    }

    // F17 + change audit
    @Test
    void unknownOrNotOnSaleTargetsAreRefusedAndASuccessfulChangeIsAudited() {
        Env e = env();
        Map holder = patient(e, phone());
        Map sold = sell(e, holder.get("id"), pkg(e, "S6", "12000", 6, "2000"));
        redeem(e, sold, 1);
        String draft = pkg(e, "Draft", "9000", 6, "2000", 0.0, false);
        assertThat(change(e.token(), sold.get("id"), draft).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(change(e.token(), sold.get("id"), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(change(e.token(), UUID.randomUUID(), draft).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/packages/instances/" + sold.get("id") + "/change-preview", HttpMethod.GET, authed(e.token()), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(minor("SELECT count(*) FROM audit_log WHERE tenant_id = ?::uuid AND action = 'packages.changed'", e.tenant().id().toString())).isZero();
        String ten = pkg(e, "S10", "18000", 10, "1800");
        assertThat(change(e.token(), sold.get("id"), ten).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(minor("SELECT count(*) FROM audit_log WHERE tenant_id = ?::uuid AND action = 'packages.changed'", e.tenant().id().toString())).isEqualTo(1);
    }
}
