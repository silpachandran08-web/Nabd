package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PHL-028: supplier bills, payments and the ageing of what the pharmacy owes. Money is exact (BigDecimal, 2 places). */
public final class PayablesDtos {

    private PayablesDtos() {
    }

    /** Age is counted from the bill date: 0-30, 31-60, 61-90 and over 90 days. */
    @Schema(name = "PharmacyPayableBuckets")
    public record Buckets(BigDecimal days0to30, BigDecimal days31to60, BigDecimal days61to90, BigDecimal days90plus) {
    }

    /** due = bills - payments - debit notes (negative = paid ahead); buckets are what is still open after payments on account and debit notes
     * offset the oldest bills first. */
    @Schema(name = "PharmacySupplierPayable")
    public record SupplierPayable(UUID supplierId, String supplierName, BigDecimal due, Buckets buckets, int billCount, int mismatchCount) {
    }

    /** amount = the supplier's invoice total when recorded, else the receipt subtotal. variancePct is the invoice against the receipt, signed. */
    @Schema(name = "PharmacySupplierBill")
    public record Bill(UUID receiptId, String billNumber, LocalDate billDate, LocalDate dueDate, BigDecimal subtotal, BigDecimal billTotal, BigDecimal amount,
                       String matchStatus, BigDecimal variancePct, BigDecimal allocated, BigDecimal outstanding) {
    }

    @Schema(name = "PharmacySupplierBillRequest")
    public record BillRequest(@NotNull @DecimalMin("0") @Digits(integer = 12, fraction = 2) BigDecimal billTotal, LocalDate dueDate) {
    }

    @Schema(name = "PharmacySupplierPaymentAllocation")
    public record Allocation(@NotNull UUID receiptId, @NotNull @DecimalMin("0.01") @Digits(integer = 12, fraction = 2) BigDecimal amount) {
    }

    @Schema(name = "PharmacySupplierPaymentRequest")
    public record PaymentRequest(@NotNull UUID supplierId, @NotNull @DecimalMin("0.01") @Digits(integer = 12, fraction = 2) BigDecimal amount,
                                 @NotBlank String method, @Size(max = 100) String reference, @Valid @Size(max = 100) List<Allocation> allocations) {
    }

    @Schema(name = "PharmacySupplierPayment")
    public record Payment(UUID id, UUID supplierId, BigDecimal amount, String method, String reference, Instant paidAt, BigDecimal unallocated) {
    }
}
