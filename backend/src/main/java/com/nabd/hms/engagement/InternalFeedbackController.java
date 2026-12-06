package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * COM-057: the chat edge records a patient's one-tap feedback. shortcut: the shared comms service token (app.internal.comms-token, as
 * InternalRecipientsController) stands in for the mTLS identity "patient-edge" (PLT-009). The comment travels in the body over the
 * internal channel and is encrypted here (the edge holds no data key); it is never logged.
 */
@RestController
@Validated
class InternalFeedbackController {

    /** Constraint group checked by hand after the token check (so @Valid, which runs the Default group, never turns an anonymous 401 into a 400). */
    interface AfterToken {
    }

    @Schema(name = "FeedbackRecordRequest")
    record Request(@NotNull(groups = AfterToken.class) UUID tenantId, @NotNull(groups = AfterToken.class) UUID encounterId,
                   @Min(value = 0, groups = AfterToken.class) @Max(value = 10, groups = AfterToken.class) int score, String category,
                   @Size(max = FeedbackService.MAX_COMMENT, groups = AfterToken.class) String comment, boolean wantsCallback) {
    }

    @Schema(name = "FeedbackRecordResponse")
    record Response(UUID feedbackId, String complaintRef) {
    }

    private final FeedbackService service;
    private final byte[] token;

    private final jakarta.validation.Validator validator;

    InternalFeedbackController(FeedbackService service, jakarta.validation.Validator validator, @Value("${app.internal.comms-token:}") String token) {
        this.service = service;
        this.validator = validator;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    /** complaintRef is always null until COM-058 (complaints) exists: the callback wish is stored on the answer. */
    @PostMapping("/internal/v1/feedback")
    @ResponseStatus(HttpStatus.CREATED)
    Response record(@jakarta.validation.Valid @RequestBody Request r, @RequestHeader(value = "X-Internal-Token", required = false) String presented) {
        if (token.length == 0 || presented == null || !MessageDigest.isEqual(token, presented.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized", "Internal service identity required.");
        }
        // validated after the token check so an anonymous caller always gets 401, never a 400 that leaks the schema
        var violations = validator.validate(r, AfterToken.class);
        if (!violations.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                    violations.stream().map(v -> v.getPropertyPath() + ": " + v.getMessage()).sorted().collect(java.util.stream.Collectors.joining("; ")));
        }
        return new Response(service.record(r.tenantId(), r.encounterId(), r.score(), r.category(), r.comment(), r.wantsCallback()).feedbackId(), null);
    }
}
