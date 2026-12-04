package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.PurchaseDtos;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** PHL-025: the pharmacist's purchase screen: suppliers, reorder suggestions from 30-day sales, draft purchase orders. */
@RestController
@RequestMapping("/v1/pharmacy")
public class PurchaseController {

    private final PurchaseService service;

    PurchaseController(PurchaseService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/suppliers")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public ResponseEntity<PurchaseDtos.Supplier> createSupplier(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PurchaseDtos.SupplierRequest req,
                                                                HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createSupplier(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req));
    }

    @GetMapping("/suppliers")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public List<PurchaseDtos.Supplier> suppliers() {
        return service.suppliers();
    }

    /** Sets (or with supplierId null clears) the item's preferred supplier, pack size and lead time override. */
    @PutMapping("/items/{itemId}/supplier")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public ResponseEntity<Void> setItemSupplier(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID itemId,
                                                @Valid @RequestBody PurchaseDtos.ItemSupplierRequest req, HttpServletRequest http) {
        service.setItemSupplier(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), itemId, req);
        return ResponseEntity.noContent().build();
    }

    /** Items whose suggested quantity is above 0, grouped by preferred supplier; supplierId narrows to one supplier. */
    @GetMapping("/reorder-suggestions")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public PurchaseDtos.Suggestions suggestions(@RequestParam(required = false) UUID supplierId) {
        return service.suggestions(supplierId);
    }

    /** One draft purchase order per supplier in the lines. */
    @Idempotent
    @PostMapping("/purchase-orders")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public ResponseEntity<PurchaseDtos.Orders> createOrders(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PurchaseDtos.OrdersRequest req,
                                                            HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createOrders(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req));
    }

    /** Newest first (200 at most); status narrows to one status. */
    @GetMapping("/purchase-orders")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public PurchaseDtos.OrderList orders(@RequestParam(required = false) String status) {
        return service.orders(status);
    }

    /** The approval threshold: a PO whose total reaches it needs a second person's approval before it is sent. */
    @GetMapping("/purchase-orders/settings")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public PurchaseDtos.Settings settings() {
        return service.settings();
    }

    @PutMapping("/purchase-orders/settings")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:approve')")
    public PurchaseDtos.Settings setSettings(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PurchaseDtos.SettingsRequest req, HttpServletRequest http) {
        return service.setSettings(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req);
    }

    /** Maker-checker: 403 maker-checker when the caller created the PO. */
    @Idempotent
    @PostMapping("/purchase-orders/{id}/approve")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:approve')")
    public PurchaseDtos.Order approve(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, HttpServletRequest http) {
        return service.approve(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id);
    }

    /** Sends the supplier a document link by WhatsApp or email; 409 approval-required above the threshold when not yet approved. */
    @Idempotent
    @PostMapping("/purchase-orders/{id}/send")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public PurchaseDtos.Order send(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, HttpServletRequest http) {
        return service.send(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id);
    }

    /** 409 po-already-received once goods came in against it. */
    @Idempotent
    @PostMapping("/purchase-orders/{id}/cancel")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public PurchaseDtos.Order cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, HttpServletRequest http) {
        return service.cancel(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id);
    }

    @GetMapping("/purchase-orders/{id}")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:purchase')")
    public PurchaseDtos.Order order(@PathVariable UUID id) {
        return service.order(id);
    }
}
