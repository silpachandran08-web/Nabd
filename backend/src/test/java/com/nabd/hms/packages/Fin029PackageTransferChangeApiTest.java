package com.nabd.hms.packages;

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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-029 end to end: OTP-confirmed transfer to a family member (once), and upgrade / downgrade with a credit note, a new invoice and a refund request. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Fin029PackageTransferChangeApiTest extends ApiTestBase {

    @TestConfiguration
    static class OtpCaptor {
        @Bean
        @Primary
        Captor captor() {
            return new Captor();
        }
    }

    static class Captor implements WhatsAppOtpSender {
        final Map<String, String> last = new ConcurrentHashMap<>();

        @Override
        public void send(String mobilePhone, String code) {
            last.put(mobilePhone, code);
        }
    }

    @Autowired
    Captor captor;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());
    private static final AtomicInteger N = new AtomicInteger((int) (System.nanoTime() % 3_000_000));

    private record Env(SeededTenant tenant, String token) {
    }

    private String phone() {
        return "+91974" + String.format("%07d", 1_000_000 + N.getAndIncrement());
    }

    private Env env() {
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        return new Env(t, loginAndGetAccessToken(seedStaff(t, role, "f29" + UUID.randomUUID() + "@a.com", phone(), false)));
    }

    private String pkg(Env e, String name, double price, int sessions, double list) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("name", name, "packageType", "session", "speciality", "Dental",
                "description", "d", "price", price, "taxInclusive", false, "validityDays", 180, "validityStarts", "purchase_date", "graceDays", 7));
        body.put("items", List.of(Map.of("itemType", "service_session", "name", "Session", "quantity", sessions, "unitListPrice", list, "taxRatePercent", 0.0)));
        ResponseEntity<Map> p = exchange("/v1/packages", HttpMethod.POST, authedJsonBody(e.token(), body), Map.class);
        assertThat(p.getStatusCode()).as(String.valueOf(p.getBody())).isEqualTo(HttpStatus.CREATED);
        String id = (String) p.getBody().get("id");
        assertThat(exchange("/v1/packages/" + id + "/activate", HttpMethod.POST, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return id;
    }

    private Map patient(Env e, String phone) {
        return exchange("/v1/patients", HttpMethod.POST, authedJsonBody(e.token(), Map.of("name", "Fam " + UUID.randomUUID().toString().substring(0, 8),
                "phone", phone, "dob", "19" + (60 + N.get() % 39) + "-0" + (1 + N.get() % 9) + "-1" + (N.getAndIncrement() % 9), "gender", "female")), Map.class).getBody();
    }

    private Map sell(Env e, String patientId, String packageId) {
        ResponseEntity<Map> r = exchange("/v1/packages/sell", HttpMethod.POST,
                authedJsonBody(e.token(), Map.of("patientId", patientId, "packageId", packageId, "paymentMethod", "cash")), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return r.getBody();
    }

    private void redeem(Env e, Map instance, int times) {
        String item = (String) ((List<Map>) instance.get("items")).get(0).get("id");
        for (int i = 0; i < times; i++) {
            assertThat(exchange("/v1/packages/instances/items/" + item + "/redeem", HttpMethod.POST, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    private Map get(Env e, Object id) {
        return exchange("/v1/packages/instances/" + id, HttpMethod.GET, authed(e.token()), Map.class).getBody();
    }

    private ResponseEntity<Map> requestTransfer(Env e, Object instance, Object recipient) {
        return exchange("/v1/packages/instances/" + instance + "/transfers", HttpMethod.POST,
                authedJsonBody(e.token(), Map.of("recipientPatientId", recipient)), Map.class);
    }

    private ResponseEntity<Map> confirm(Env e, Object transfer, String otp) {
        return exchange("/v1/packages/transfers/" + transfer + "/confirm", HttpMethod.POST, authedJsonBody(e.token(), Map.of("otp", otp)), Map.class);
    }

    private static int remaining(Map instance) {
        return ((List<Map>) instance.get("items")).stream().mapToInt(i -> (Integer) i.get("quantityTotal") - (Integer) i.get("quantityConsumed")).sum();
    }

    private long paid(Object invoiceId) {
        return su.queryForObject("SELECT COALESCE(SUM(amount * 100), 0)::bigint FROM invoice_payments WHERE invoice_id = ?::uuid", Long.class, invoiceId.toString());
    }

    @Test
    void threeOfSixSessionsMoveToTheDaughterOnce() {
        Env e = env();
        String mother = phone();
        Map holder = patient(e, mother);
        Map daughter = patient(e, phone());
        su.update("UPDATE patients SET guardian_id = ?::uuid WHERE id = ?::uuid", holder.get("id"), daughter.get("id"));
        Map sold = sell(e, (String) holder.get("id"), pkg(e, "Smile 6", 12000, 6, 2000));
        redeem(e, sold, 3);

        ResponseEntity<Map> asked = requestTransfer(e, sold.get("id"), daughter.get("id"));
        assertThat(asked.getStatusCode()).as(String.valueOf(asked.getBody())).isEqualTo(HttpStatus.CREATED);
        String code = captor.last.get(mother);
        assertThat(code).matches("[0-9]{6}");
        assertThat(asked.getBody().toString()).doesNotContain(code); // the code is never in the response
        assertThat((String) asked.getBody().get("otpSentTo")).startsWith("******").doesNotContain(mother.substring(0, 6));

        ResponseEntity<Map> wrong = confirm(e, asked.getBody().get("transferId"), code.equals("000000") ? "111111" : "000000");
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(wrong.getBody().get("code")).isEqualTo("OTP_INVALID");
        assertThat(get(e, sold.get("id")).get("patientId")).isEqualTo(holder.get("id")); // nothing moved yet

        ResponseEntity<Map> done = confirm(e, asked.getBody().get("transferId"), code);
        assertThat(done.getStatusCode()).as(String.valueOf(done.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(done.getBody().get("newHolderPatientId")).isEqualTo(daughter.get("id"));
        Map moved = get(e, sold.get("id"));
        assertThat(moved.get("patientId")).isEqualTo(daughter.get("id"));
        assertThat(remaining(moved)).isEqualTo(3);
        assertThat(moved.get("validityEnd")).isEqualTo(sold.get("validityEnd"));
        assertThat(((List<Map>) moved.get("events")).stream().map(m -> m.get("eventType"))).contains("transferred");
        List<Map> theirs = exchange("/v1/packages/instances?patientId=" + daughter.get("id"), HttpMethod.GET, authed(e.token()), List.class).getBody();
        assertThat(theirs).extracting(m -> m.get("id")).contains(sold.get("id"));

        assertThat(confirm(e, asked.getBody().get("transferId"), code).getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // the code is single use
        ResponseEntity<Map> again = requestTransfer(e, sold.get("id"), holder.get("id"));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody().get("code")).isEqualTo("TRANSFER_LIMIT");
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ?::uuid AND action IN ('packages.transfer_requested','packages.transfer_confirmed')",
                Long.class, e.tenant().id().toString())).isEqualTo(2L);
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ?::uuid AND event_type = 'billing.package_instance.transferred.v1'",
                Long.class, e.tenant().id().toString())).isEqualTo(1L);
    }

    @Test
    void aRecipientWhoIsNotFamilyIsRefusedAndNothingIsSent() {
        Env e = env();
        String mother = phone();
        Map holder = patient(e, mother);
        Map stranger = patient(e, phone());
        Map sold = sell(e, (String) holder.get("id"), pkg(e, "Smile 6", 12000, 6, 2000));
        ResponseEntity<Map> r = requestTransfer(e, sold.get("id"), stranger.get("id"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(r.getBody().get("code")).isEqualTo("NOT_FAMILY_LINKED");
        assertThat(captor.last).doesNotContainKey(mother);
    }

    @Test
    void anExpiredOrExhaustedCodeIs410AndAnotherClinicSeesNothing() {
        Env e = env();
        String mother = phone();
        Map holder = patient(e, mother);
        Map daughter = patient(e, phone());
        su.update("UPDATE patients SET guardian_id = ?::uuid WHERE id = ?::uuid", holder.get("id"), daughter.get("id"));
        Map sold = sell(e, (String) holder.get("id"), pkg(e, "Smile 6", 12000, 6, 2000));

        Map first = requestTransfer(e, sold.get("id"), daughter.get("id")).getBody();
        String code = captor.last.get(mother);
        su.update("UPDATE package_transfers SET otp_expires_at = now() - interval '1 minute' WHERE id = ?::uuid", first.get("transferId"));
        ResponseEntity<Map> late = confirm(e, first.get("transferId"), code);
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(late.getBody().get("code")).isEqualTo("OTP_EXPIRED");

        Map second = requestTransfer(e, sold.get("id"), daughter.get("id")).getBody();
        String code2 = captor.last.get(mother);
        String bad = code2.equals("123456") ? "654321" : "123456";
        for (int i = 0; i < 5; i++) {
            assertThat(confirm(e, second.get("transferId"), bad).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(confirm(e, second.get("transferId"), code2).getStatusCode()).isEqualTo(HttpStatus.GONE); // five wrong tries kill the code

        Env other = env();
        assertThat(requestTransfer(other, sold.get("id"), daughter.get("id")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(confirm(other, second.get("transferId"), code2).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void upgradeCreditsTheUnusedSessionsAndReplacesTheOldInstance() {
        Env e = env();
        Map holder = patient(e, phone());
        String six = pkg(e, "Smile 6", 12000, 6, 2000);
        String ten = pkg(e, "Smile 10", 18000, 10, 1800);
        Map sold = sell(e, (String) holder.get("id"), six);
        redeem(e, sold, 2);

        ResponseEntity<Map> prev = exchange("/v1/packages/instances/" + sold.get("id") + "/change-preview?targetPackageId=" + ten, HttpMethod.GET, authed(e.token()), Map.class);
        assertThat(((Number) prev.getBody().get("creditMinor")).longValue()).isEqualTo(800_000L);
        assertThat(((Number) prev.getBody().get("payableMinor")).longValue()).isEqualTo(1_000_000L);

        ResponseEntity<Map> r = exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST, authedJsonBody(e.token(), Map.of("targetPackageId", ten)), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(((Number) r.getBody().get("creditMinor")).longValue()).isEqualTo(800_000L);
        assertThat(((Number) r.getBody().get("payableMinor")).longValue()).isEqualTo(1_000_000L);
        assertThat(r.getBody().get("refundMinor")).isNull();
        assertThat(r.getBody().get("creditNoteId")).isNotNull();
        String newId = (String) r.getBody().get("newInstanceId");
        assertThat(su.queryForObject("SELECT total_minor FROM credit_notes WHERE id = ?::uuid", Long.class, r.getBody().get("creditNoteId").toString())).isEqualTo(800_000L);
        assertThat(paid(r.getBody().get("newInvoiceId"))).isEqualTo(800_000L); // the credit; the 10,000 is still due
        assertThat(su.queryForObject("SELECT total FROM invoices WHERE id = ?::uuid", BigDecimal.class, r.getBody().get("newInvoiceId").toString())).isEqualByComparingTo("18000");

        Map old = get(e, sold.get("id"));
        assertThat(old.get("status")).isEqualTo("replaced");
        assertThat(old.get("replacedByInstanceId")).isEqualTo(newId);
        assertThat(((List<Map>) old.get("events")).stream().map(m -> m.get("eventType"))).contains("sold", "session_redeemed", "replaced");
        Map fresh = get(e, newId);
        assertThat(fresh.get("status")).isEqualTo("active");
        assertThat(remaining(fresh)).isEqualTo(10);
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ?::uuid AND event_type = 'billing.package_instance.replaced.v1'",
                Long.class, e.tenant().id().toString())).isEqualTo(1L);

        ResponseEntity<Map> second = exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST, authedJsonBody(e.token(), Map.of("targetPackageId", ten)), Map.class);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("code")).isEqualTo("INSTANCE_NOT_ACTIVE");
        assertThat(requestTransfer(e, sold.get("id"), holder.get("id")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // a replaced package cannot move either
    }

    @Test
    void upgradeWithAPaymentMethodCollectsTheBalance() {
        Env e = env();
        Map holder = patient(e, phone());
        String six = pkg(e, "Smile 6", 12000, 6, 2000);
        String ten = pkg(e, "Smile 10", 18000, 10, 1800);
        Map sold = sell(e, (String) holder.get("id"), six);
        redeem(e, sold, 2);
        ResponseEntity<Map> r = exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST,
                authedJsonBody(e.token(), Map.of("targetPackageId", ten, "paymentMethod", "upi")), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(paid(r.getBody().get("newInvoiceId"))).isEqualTo(1_800_000L);
    }

    @Test
    void downgradeRefundsTheDifferenceThroughTheRefundFlow() {
        Env e = env();
        Map holder = patient(e, phone());
        String ten = pkg(e, "Smile 10", 18000, 10, 1800);
        String six = pkg(e, "Smile 6", 12000, 6, 2000);
        Map sold = sell(e, (String) holder.get("id"), ten);

        ResponseEntity<Map> r = exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST, authedJsonBody(e.token(), Map.of("targetPackageId", six)), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(((Number) r.getBody().get("creditMinor")).longValue()).isEqualTo(1_800_000L);
        assertThat(((Number) r.getBody().get("refundMinor")).longValue()).isEqualTo(600_000L);
        assertThat(r.getBody().get("payableMinor")).isNull();
        assertThat(su.queryForObject("SELECT total_minor FROM credit_notes WHERE id = ?::uuid", Long.class, r.getBody().get("creditNoteId").toString())).isEqualTo(1_200_000L);
        assertThat(paid(r.getBody().get("newInvoiceId"))).isEqualTo(1_200_000L); // fully settled by the credit
        Map req = su.queryForMap("SELECT amount_minor, status, reason_code FROM refund_requests WHERE id = ?::uuid", r.getBody().get("refundRequestId").toString());
        assertThat(((Number) req.get("amount_minor")).longValue()).isEqualTo(600_000L);
        assertThat(req.get("status")).isEqualTo("pending"); // paid out on approval (maker-checker), no fee line anywhere
        assertThat(req.get("reason_code")).isEqualTo("package_downgrade");
        assertThat(get(e, sold.get("id")).get("status")).isEqualTo("replaced");
    }

    @Test
    void changingToTheSamePackageIs422() {
        Env e = env();
        Map holder = patient(e, phone());
        String six = pkg(e, "Smile 6", 12000, 6, 2000);
        Map sold = sell(e, (String) holder.get("id"), six);
        assertThat(exchange("/v1/packages/instances/" + sold.get("id") + "/change", HttpMethod.POST, authedJsonBody(e.token(), Map.of("targetPackageId", six)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }
}
