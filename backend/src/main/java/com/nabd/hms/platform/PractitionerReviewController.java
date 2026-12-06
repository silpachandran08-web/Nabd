package com.nabd.hms.platform;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.identity.api.RegistrationReview;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-037: the support console's review of a doctor's council registration from the document she uploaded. Needs practitioner_registry:edit
 * (super_admin, support_engineer). shortcut: the story asks for a step-up confirmation as well; operator sessions have no step-up mechanism yet
 * (the MFA of the login is the only second factor), so none is demanded here. Add it when the console issues step-up tokens.
 */
@RestController
class PractitionerReviewController {

    @Schema(name = "PractitionerReviewRequest")
    record Request(@Size(max = 200) String note) {
    }

    private final RegistrationReview review;
    private final PlatformAudit audit;

    PractitionerReviewController(RegistrationReview review, PlatformAudit audit) {
        this.review = review;
        this.audit = audit;
    }

    @GetMapping("/v1/platform/identity/registrations")
    @PreAuthorize("hasAuthority('practitioner_registry:edit')")
    List<RegistrationReview.Item> queue() {
        return review.queue();
    }

    /** 200 {registrationId, method DOCUMENT_REVIEW, verifiedAt}; repeat calls answer the same and write nothing again. 409 document-missing. */
    @PostMapping("/v1/platform/identity/registrations/{id}/verify")
    @PreAuthorize("hasAuthority('practitioner_registry:edit')")
    RegistrationReview.Decision verify(@PathVariable UUID id, @Valid @RequestBody(required = false) Request req, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        UUID operator = UUID.fromString(jwt.getSubject());
        RegistrationReview.Decision d = review.verify(operator, id, req == null ? null : req.note());
        if (d.changed()) {
            audit.record(d.tenantId(), operator, RequestMeta.clientIp(http), "platform.practitioner_registration_verified", "practitioner_registration", d.registrationId(),
                    Map.of("registry", d.registry(), "method", d.method()));
        }
        return d;
    }
}
