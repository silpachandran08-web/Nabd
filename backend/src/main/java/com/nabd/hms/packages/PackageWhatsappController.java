package com.nabd.hms.packages;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** COM-045: the clinic decides which packages the WhatsApp bot sells. */
@RestController
@RequestMapping("/v1/packages")
class PackageWhatsappController {

    @Schema(name = "SellOnWhatsappRequest")
    record Request(@NotNull Boolean enabled) {
    }

    private final PackageOrderService orders;

    PackageWhatsappController(PackageOrderService orders) {
        this.orders = orders;
    }

    @PostMapping("/{id}/sell-on-whatsapp")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('packages:edit')")
    void set(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody Request req) {
        orders.setSellOnWhatsapp(tenantId, staffId, id, req.enabled());
    }
}
