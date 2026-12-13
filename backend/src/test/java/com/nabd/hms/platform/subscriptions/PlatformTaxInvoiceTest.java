package com.nabd.hms.platform.subscriptions;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-037 AC4: GST split maths and the locally rendered tax invoice (no Spring, no network). */
class PlatformTaxInvoiceTest {

    private static final PlatformTaxInvoice.Supplier S = new PlatformTaxInvoice.Supplier("Nabd Health Pvt Ltd", "Bengaluru", "29ABCDE1234F1Z5", "998313", new BigDecimal("18"));

    @Test
    void splitIsExactAndTheTotalNeverChanges() {
        var igst = PlatformTaxInvoice.split(118000, new BigDecimal("18"), false);
        assertThat(igst).isEqualTo(new PlatformTaxInvoice.Split(100000, 0, 0, 18000));
        var intra = PlatformTaxInvoice.split(100001, new BigDecimal("18"), true);
        assertThat(intra.taxableMinor() + intra.cgstMinor() + intra.sgstMinor() + intra.igstMinor()).isEqualTo(100001);
        assertThat(intra.igstMinor()).isZero();
        assertThat(intra.sgstMinor() - intra.cgstMinor()).isBetween(0L, 1L);
    }

    @Test
    void sameStateNeedsTheClinicsGstinStateCode() {
        assertThat(PlatformTaxInvoice.sameState(S.gstin(), "29AAAAA0000A1Z5")).isTrue();
        assertThat(PlatformTaxInvoice.sameState(S.gstin(), "27AAAAA0000A1Z5")).isFalse();
        assertThat(PlatformTaxInvoice.sameState(S.gstin(), null)).isFalse();
        assertThat(PlatformTaxInvoice.sameState(S.gstin(), "not-a-gstin")).isFalse();
    }

    @Test
    void unconfiguredSupplierIsNotConfigured() {
        assertThat(S.configured()).isTrue();
        assertThat(new PlatformTaxInvoice.Supplier("", "", "", "", null).configured()).isFalse();
        assertThat(new PlatformTaxInvoice.Supplier("N", "", "short", "998313", BigDecimal.TEN).configured()).isFalse();
    }

    @Test
    void renderedPdfNamesTheSupplierGstinSacAndTheSplit() {
        var inv = new OwnerPlanRepository.Invoice(UUID.randomUUID(), "NABD-000042", "proration", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31),
                118000, "INR", "due", Instant.parse("2026-12-10T00:00:00Z"));
        String pdf = new String(PlatformTaxInvoice.render(S, inv, "Test Clinic", "29AAAAA0000A1Z5"), StandardCharsets.ISO_8859_1);
        assertThat(pdf).startsWith("%PDF").contains("29ABCDE1234F1Z5", "SAC 998313", "NABD-000042", "CGST @ 9%: INR 90.00", "SGST @ 9%: INR 90.00",
                "Taxable value: INR 1000.00", "Total inclusive of GST: INR 1180.00");
        String inter = new String(PlatformTaxInvoice.render(S, inv, "Test Clinic", null), StandardCharsets.ISO_8859_1);
        assertThat(inter).contains("IGST @ 18%: INR 180.00", "GSTIN: not provided");
    }
}
