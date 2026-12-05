package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.GoodsReceiptRequest;
import com.nabd.hms.pharmacy.dto.GoodsReceiptResponse;
import com.nabd.hms.pharmacy.dto.PoReceiptDtos;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-007: direct goods receipt (supplier bill, no purchase order). */
@RestController
@RequestMapping("/v1/pharmacy")
public class GoodsReceiptController {

    private final GoodsReceiptService service;
    private final PoReceiptService poReceipts;

    GoodsReceiptController(GoodsReceiptService service, PoReceiptService poReceipts) {
        this.service = service;
        this.poReceipts = poReceipts;
    }

    // pharmacy:purchase is not a module:action pair of the RBAC model; receiving stock is a stock write, so it takes pharmacy:edit like adjustments.
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/receipts")
    @com.nabd.hms.organization.api.RequiresEntitlement("pharmacy_inhouse")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:edit')")
    public ResponseEntity<GoodsReceiptResponse> post(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody GoodsReceiptRequest req,
                                                     HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.post(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req));
    }

    /** PHL-027: a delivery against a sent purchase order; batches, expiry, MRP, free, damaged. 409 duplicate-supplier-bill / po-cancelled, 422 batch-expired. */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/purchase-orders/{id}/receipts")
    @com.nabd.hms.organization.api.RequiresEntitlement("pharmacy_inhouse")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public ResponseEntity<PoReceiptDtos.Response> postAgainstPo(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                                                @Valid @RequestBody PoReceiptDtos.Request req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(poReceipts.post(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id, req));
    }
}
