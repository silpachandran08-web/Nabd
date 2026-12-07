package com.nabd.hms.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** FIN-022: the daily settlement report. Money is minor units (paise/halalas); no payer or patient data. */
public final class Fin022Settlements {

    private Fin022Settlements() {
    }

    @Schema(name = "Fin022SettlementItem")
    public record Item(UUID settlementId, String provider, LocalDate date, String currency, long grossMinor, long feesMinor, long taxOnFeesMinor,
                       long netMinor, int matched, int exceptions) {
    }

    @Schema(name = "Fin022SettlementPage")
    public record Page(List<Item> items, String nextCursor) {
    }

    @Schema(name = "Fin022SettlementLine")
    public record Line(UUID lineId, String gatewayRef, String kind, long amountMinor, long feeMinor, long taxMinor, String matchStatus,
                       UUID paymentId, Long nabdAmountMinor) {
    }

    @Schema(name = "Fin022SettlementLines")
    public record Lines(List<Line> items) {
    }

    /** A gateway payment Nabd recorded that no settlement listed after the grace days. */
    @Schema(name = "Fin022UnsettledPayment")
    public record Unsettled(UUID paymentId, UUID invoiceId, String provider, String gatewayRef, String method, long amountMinor, String currency,
                            Instant recordedAt) {
    }

    @Schema(name = "Fin022UnsettledList")
    public record UnsettledList(LocalDate asOf, int graceDays, int total, List<Unsettled> items) {
    }

    /** Day close: gateway money shown apart from cash. exceptions = settlement lines of that day's payouts that are not matched. */
    @Schema(name = "Fin022DayCloseGateway")
    public record DayCloseGateway(long collectedMinor, int collectedCount, long refundedMinor, long settledNetMinor, int settlements, int exceptions,
                                  int unsettled) {
    }
}
