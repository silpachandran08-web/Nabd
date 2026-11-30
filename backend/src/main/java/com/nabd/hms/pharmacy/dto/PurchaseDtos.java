package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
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

    /** gstin (IN) or vatNo (KSA); paymentTermsDays default 30, leadTimeDays default 2. */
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
                                   @Min(0) Integer suggestedQty) {
    }

    /** One draft purchase order is created per supplier in the lines. */
    @Schema(name = "PharmacyPurchaseOrdersRequest")
    public record OrdersRequest(@NotEmpty @Size(max = 10000) List<@Valid @NotNull OrderLineRequest> lines) {
    }

    @Schema(name = "PharmacyPurchaseOrderLine")
    public record OrderLine(UUID itemId, String itemName, int qty, Integer suggestedQty) {
    }

    /** The supplier's GSTIN/VAT number, drug licence and payment terms as they were when the order was drafted. */
    @Schema(name = "PharmacyPurchaseOrder")
    public record Order(UUID id, UUID supplierId, String supplierName, String gstin, String vatNo, String drugLicence, int paymentTermsDays,
                        String status, UUID createdBy, Instant createdAt, List<OrderLine> lines) {
    }

    @Schema(name = "PharmacyPurchaseOrders")
    public record Orders(List<Order> orders) {
    }
}
