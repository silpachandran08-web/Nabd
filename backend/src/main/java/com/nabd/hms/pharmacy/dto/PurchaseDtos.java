package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-025: suppliers, reorder suggestions and draft purchase orders. */
public final class PurchaseDtos {

    private PurchaseDtos() {
    }

    /** gstin (IN) or vatNo; paymentTermsDays default 30, leadTimeDays default 2. */
    @Schema(name = "PharmacySupplierRequest")
    public record SupplierRequest(@NotBlank @Size(max = 200) String name, @Size(max = 20) String gstin, @Size(max = 20) String vatNo,
                                  @Size(max = 60) String drugLicence, @Size(max = 30) String phone, @Email @Size(max = 200) String email,
                                  @Min(0) @Max(365) Integer paymentTermsDays,
                                  @Min(0) @Max(90) Integer leadTimeDays) {
    }

    @Schema(name = "PharmacySupplier")
    public record Supplier(UUID id, String name, String gstin, String vatNo, String drugLicence, String phone, String email, int paymentTermsDays,
                           int leadTimeDays, boolean active) {
    }

    /** The item's preferred supplier (null clears it), the supplier's pack size and an item-level lead time override. */
    @Schema(name = "PharmacyItemSupplierRequest")
    public record ItemSupplierRequest(UUID supplierId, @Min(1) @Max(100000) Integer supplierPackSize, @Min(0) @Max(90) Integer leadTimeDays) {
    }

    /** velocity = units out in the last 30 clinic days / 30. */
    @Schema(name = "PharmacyReorderLine")
    public record SuggestionLine(UUID itemId, String itemName, int reorderLevel, int onHand, int onOrder, BigDecimal velocity,
                                 int leadTimeDays, int packSize, int suggestedQty) {
    }

    /** supplierId null = items with no preferred supplier (they cannot be ordered until one is set). */
    @Schema(name = "PharmacyReorderGroup")
    public record SuggestionGroup(UUID supplierId, String supplierName, List<SuggestionLine> lines) {
    }

    @Schema(name = "PharmacyReorderSuggestions")
    public record Suggestions(List<SuggestionGroup> groups) {
    }

    @Schema(name = "PharmacyPurchaseOrderLineRequest")
    public record OrderLineRequest(@NotNull UUID supplierId, @NotNull UUID itemId, @NotNull @Min(1) @Max(1000000) Integer qty,
                                   @Min(0) Integer suggestedQty, @DecimalMin("0") @Digits(integer = 10, fraction = 2) BigDecimal rate) {
    }

    /** One draft purchase order is created per supplier in the lines. */
    @Schema(name = "PharmacyPurchaseOrdersRequest")
    public record OrdersRequest(@NotEmpty @Size(max = 10000) List<@Valid @NotNull OrderLineRequest> lines, @Size(max = 500) String note) {
    }

    @Schema(name = "PharmacyPurchaseOrderLine")
    public record OrderLine(UUID id, UUID itemId, String itemName, int qty, Integer suggestedQty, BigDecimal rate, int receivedQty) {
    }

    /**
     * The supplier's GSTIN/VAT number, drug licence and payment terms as they were when the order was drafted. poNumber is per clinic
     * per financial year (PO/26-27/00001 in India, PO/2026/00001 elsewhere); null on a PHL-025 draft made before numbering.
     * requiresApproval: totalAmount is at or above the clinic's threshold, so it must be approved by someone other than createdBy before it is sent.
     */
    @Schema(name = "PharmacyPurchaseOrder")
    public record Order(UUID id, String poNumber, UUID supplierId, String supplierName, String gstin, String vatNo, String drugLicence, int paymentTermsDays,
                        String status, BigDecimal totalAmount, String note, boolean requiresApproval, UUID createdBy, Instant createdAt,
                        UUID approvedBy, Instant approvedAt, Instant sentAt, String sentChannel, List<OrderLine> lines) {
    }

    @Schema(name = "PharmacyPurchaseOrderSummary")
    public record OrderSummary(UUID id, String poNumber, String supplierName, String status, BigDecimal totalAmount, int lineCount,
                               boolean requiresApproval, Instant createdAt) {
    }

    @Schema(name = "PharmacyPurchaseOrderList")
    public record OrderList(List<OrderSummary> orders) {
    }

    /** threshold null = no PO needs approval. */
    @Schema(name = "PharmacyPurchaseSettings")
    public record Settings(BigDecimal approvalThreshold) {
    }

    @Schema(name = "PharmacyPurchaseSettingsRequest")
    public record SettingsRequest(@DecimalMin("0") @Digits(integer = 12, fraction = 2) BigDecimal approvalThreshold) {
    }

    @Schema(name = "PharmacyPurchaseOrders")
    public record Orders(List<Order> orders) {
    }
}
