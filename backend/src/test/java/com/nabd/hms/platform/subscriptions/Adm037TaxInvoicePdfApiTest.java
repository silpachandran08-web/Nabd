package com.nabd.hms.platform.subscriptions;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-037 AC4: the owner downloads a GST tax invoice PDF for a Nabd invoice; another clinic gets 404; the list carries pdfUrl. */
@TestPropertySource(properties = {"app.platform-invoice.supplier-name=Nabd Health Pvt Ltd", "app.platform-invoice.supplier-gstin=29ABCDE1234F1Z5",
        "app.platform-invoice.sac=998313", "app.platform-invoice.gst-rate-percent=18"})
@SuppressWarnings({"unchecked", "rawtypes"})
class Adm037TaxInvoicePdfApiTest extends ApiTestBase {

    private record Clinic(SeededTenant t, String owner) {
    }

    private Clinic clinic() {
        String op = platformLoginAndGetAccessToken(seedOperator("sa-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
        String code = "pdf-" + UUID.randomUUID().toString().substring(0, 8);
        assertThat(exchange("/v1/platform/plans", HttpMethod.POST, authedJsonBody(op, Map.of("code", code, "name", "Clinic", "monthlyPriceCents", 100000,
                "currency", "INR", "active", true, "modules", List.of("billing"), "limits", Map.of("seats", 10, "branches", 2))), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        SeededTenant t = seedTenant();
        String owner = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "owner-" + t.slug() + "@pdf.test", "+9195" + (10000000 + (int) (Math.random() * 8999999)), false));
        UUID planId = jdbc.queryForObject("SELECT id FROM master.plans WHERE code = ?", UUID.class, code);
        assertThat(exchange("/v1/platform/billing/subscriptions/" + t.id(), HttpMethod.POST, authedJsonBody(op, Map.of("planId", planId.toString(), "mrrCents", 100000,
                "renewalDate", LocalDate.now().plusDays(10).toString())), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        inTenantTx(t.id(), () -> jdbc.update("INSERT INTO master.platform_invoices (tenant_id, number, kind, period_start, period_end, amount_minor, currency) VALUES (?, ?, 'proration', ?, ?, 118000, 'INR')",
                t.id(), "NABD-T" + UUID.randomUUID().toString().substring(0, 8), LocalDate.now(), LocalDate.now().plusDays(10)));
        return new Clinic(t, owner);
    }

    private String invoiceId(Clinic c) {
        ResponseEntity<Map> r = exchange("/v1/setup/subscription/invoices", HttpMethod.GET, authed(c.owner()), Map.class);
        Map<String, Object> item = ((List<Map<String, Object>>) r.getBody().get("items")).get(0);
        assertThat((String) item.get("pdfUrl")).isEqualTo("/v1/setup/subscription/invoices/" + item.get("id") + "/pdf");
        return (String) item.get("id");
    }

    @Test
    void ownerDownloadsATaxInvoicePdf_andAnotherClinicCannot() {
        Clinic a = clinic(), b = clinic();
        String id = invoiceId(a);
        ResponseEntity<byte[]> pdf = exchange("/v1/setup/subscription/invoices/" + id + "/pdf", HttpMethod.GET, authed(a.owner()), byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pdf.getHeaders().getContentType().toString()).isEqualTo("application/pdf");
        String text = new String(pdf.getBody(), StandardCharsets.ISO_8859_1);
        assertThat(text).startsWith("%PDF").contains("29ABCDE1234F1Z5", "Taxable value: INR 1000.00", "IGST @ 18%: INR 180.00");
        assertThat(exchange("/v1/setup/subscription/invoices/" + id + "/pdf", HttpMethod.GET, authed(b.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void anInvoiceNotInRupeesGets422() {
        Clinic c = clinic();
        String id = invoiceId(c);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE master.platform_invoices SET currency = 'SAR' WHERE tenant_id = ?", c.t().id()));
        assertThat(exchange("/v1/setup/subscription/invoices/" + id + "/pdf", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode().value()).isEqualTo(422);
    }

    @Test
    void aVoidInvoiceHasNoTaxInvoice() {
        Clinic c = clinic();
        String id = invoiceId(c);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE master.platform_invoices SET status = 'void' WHERE tenant_id = ?", c.t().id()));
        assertThat(exchange("/v1/setup/subscription/invoices/" + id + "/pdf", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }
}
