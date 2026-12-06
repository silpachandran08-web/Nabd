package com.nabd.hms.specialty;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.iam.api.ServiceIdentity;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** CLN-049: the Edge hands in the clean upload a patient sent through a photo follow-up link (service identity; the tenant is in the path). */
@RestController
class InternalDermPhotoController {

    @Schema(name = "InternalDermPhotoUpload")
    record UploadRequest(@NotNull UUID uploadId) {
    }

    private final DermService service;

    InternalDermPhotoController(DermService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/internal/v1/tenants/{tid}/derm-photo-links/{token}/uploads")
    Map<String, Object> accept(@PathVariable UUID tid, @PathVariable @Pattern(regexp = "^[A-Za-z0-9_-]{20,100}$") String token, @Valid @RequestBody UploadRequest req) {
        ServiceIdentity edge = InternalCaller.current();
        if (!edge.mayAct(tid)) throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        return Map.of("photoId", service.acceptUpload(tid, token, req.uploadId()));
    }
}
