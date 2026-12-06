package com.nabd.hms.queue;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** ADM-053: the owner's tagged click-to-WhatsApp links. The links carry only a tag (no patient data); bookings through them show per tag in /v1/reports/sources. */
@RestController
class CampaignLinkController {

    @Schema(name = "CampaignLinkCreateRequest")
    record CreateRequest(@NotNull @Pattern(regexp = "instagram|tiktok|snapchat|other") String channel,
                         @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9-]{1,23}", message = "2-24 letters, digits or hyphens") String tag,
                         @Size(max = 20) @Pattern(regexp = "[A-Za-z0-9]{3,20}", message = "3-20 letters or digits") String promoCode) {
    }

    /** qrPngUrl is null until a QR renderer is chosen (no dependency added for it); the screen shows the link to copy. */
    @Schema(name = "CampaignLinkResponse")
    record Link(UUID id, String channel, String tag, String promoCode, String url, String qrPngUrl, Instant createdAt) {
    }

    private final CampaignLinkService service;

    CampaignLinkController(CampaignLinkService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/v1/growth/links")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('setup:edit')")
    Link create(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @Valid @RequestBody CreateRequest req, HttpServletRequest http) {
        return service.create(tenantId, staffId, req, RequestMeta.clientIp(http));
    }

    @GetMapping("/v1/growth/links")
    @PreAuthorize("hasAuthority('setup:edit')")
    List<Link> list(@CurrentTenant UUID tenantId) {
        return service.list(tenantId);
    }
}
