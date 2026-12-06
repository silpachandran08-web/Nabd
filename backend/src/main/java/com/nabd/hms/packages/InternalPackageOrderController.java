package com.nabd.hms.packages;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * COM-045: the chat edge lists the packages sold on WhatsApp and creates a package order (a pending order and its payment link).
 * The edge sends the opaque patientRef only. The order owns no package instance: that is made when the gateway reports payment.
 */
@RestController
class InternalPackageOrderController {

    @Schema(name = "PackageOrderCreateRequest")
    record Request(@NotNull UUID tenantId, @NotBlank @Size(max = 64) String patientRef, @NotNull UUID packageId) {
    }

    @Schema(name = "PackageOrderCreated")
    record Created(UUID orderId, String paymentLinkUrl, Instant expiresAt) {
    }

    @Schema(name = "WhatsappPackageOffer")
    record Offer(UUID packageId, String name, long priceMinor, String currency, long savingMinor) {
    }

    @Schema(name = "WhatsappPackageCatalogue")
    record Catalogue(List<Offer> packages, boolean lastOrderExpired) {
    }

    private final PackageOrderService orders;

    InternalPackageOrderController(PackageOrderService orders) {
        this.orders = orders;
    }

    @GetMapping("/internal/v1/tenants/{tid}/whatsapp-packages")
    Catalogue catalogue(@PathVariable UUID tid, @RequestParam String patientRef) {
        mayAct(tid);
        var c = orders.catalogue(tid, patientRef);
        return new Catalogue(c.packages().stream().map(o -> new Offer(o.packageId(), o.name(), o.priceMinor(), o.currency(), o.savingMinor())).toList(),
                c.lastOrderExpired());
    }

    /** Idempotency-Key: the same key replays the stored answer; a second tap with a new key still gets the same open link. */
    @Idempotent
    @PostMapping("/internal/v1/package-orders")
    @ResponseStatus(HttpStatus.CREATED)
    Created create(@Valid @RequestBody Request req) {
        mayAct(req.tenantId());
        var c = orders.create(req.tenantId(), req.patientRef(), req.packageId());
        return new Created(c.orderId(), c.paymentLinkUrl(), c.expiresAt());
    }

    private static void mayAct(UUID tenantId) {
        if (!InternalCaller.current().mayAct(tenantId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
    }
}
