package com.nabd.hms.platform.provisioning;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.iam.api.InternalCaller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-062: the regional cell's side of the Control Plane provisioning saga. Only a service identity with the provisioner scope
 * (the Control Plane) may call it; every command needs an Idempotency-Key and is answered from the stored result when repeated.
 * No Idempotent annotation on purpose: the shared IdempotencyFilter keys on (clinic in the path, service), and create has no
 * clinic in its path yet. CellProvisioningCommands keeps its own record (master.provisioning_command_log).
 */
@RestController
class InternalTenantCommandController {

    @io.swagger.v3.oas.annotations.media.Schema(name = "CellOwnerContact")
    record OwnerContact(@NotBlank String name, @NotBlank @Email String email, @NotBlank String mobile) {
    }

    /** A branch of an existing brand: created in the source clinic's cell and region, with the brand's owner. */
    @io.swagger.v3.oas.annotations.media.Schema(name = "CellBranchSpec")
    record BranchSpec(@NotNull UUID sourceTenantId, @NotBlank String code, String address, List<String> copySections) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "CellCreateTenantRequest")
    record CreateTenantRequest(
            @NotNull UUID tenantId,
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9](?:[A-Za-z0-9-]{1,61}[A-Za-z0-9])?$") String slug,
            @NotBlank String name,
            @NotBlank @Pattern(regexp = "^(IN|AE|SA|QA)$") String region,
            @NotBlank String timezone,
            String planCode,
            @NotNull @Valid OwnerContact ownerContact,
            String brandName,
            @Pattern(regexp = "^(clinic|pharmacy|lab)$") String edition,
            @Valid BranchSpec branch) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "CellLifecycleRequest")
    record LifecycleRequest(@NotBlank String to, @NotBlank String reason, List<String> approvedBy) {
    }

    private final CellProvisioningCommands commands;

    InternalTenantCommandController(CellProvisioningCommands commands) {
        this.commands = commands;
    }

    @PostMapping("/internal/v1/tenants")
    ResponseEntity<Map<String, Object>> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                               @Valid @RequestBody CreateTenantRequest req) {
        InternalCaller.provisioner();
        return reply(commands.createTenant(key(key), req), HttpStatus.CREATED);
    }

    @PostMapping("/internal/v1/tenants/{tid}/provisioning-steps/{step}")
    ResponseEntity<Map<String, Object>> step(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                             @PathVariable UUID tid, @PathVariable String step) {
        InternalCaller.provisioner();
        return reply(commands.step(key(key), tid, step), HttpStatus.OK);
    }

    @PostMapping("/internal/v1/tenants/{tid}/compensations/{step}")
    ResponseEntity<Map<String, Object>> compensate(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                   @PathVariable UUID tid, @PathVariable String step) {
        InternalCaller.provisioner();
        return reply(commands.compensate(key(key), tid, step), HttpStatus.OK);
    }

    @PostMapping("/internal/v1/tenants/{tid}/lifecycle")
    ResponseEntity<Map<String, Object>> lifecycle(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                  @PathVariable UUID tid, @Valid @RequestBody LifecycleRequest req) {
        InternalCaller.provisioner();
        return reply(commands.lifecycle(key(key), tid, req), HttpStatus.OK);
    }

    private static ResponseEntity<Map<String, Object>> reply(CellProvisioningCommands.Reply r, HttpStatus status) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(status);
        if (r.replayed()) b.header("Idempotent-Replayed", "true");
        return b.body(r.result());
    }

    private static UUID key(String raw) {
        try {
            if (raw != null) return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            // falls through to the same answer as a missing header
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key required", "This action needs an Idempotency-Key header holding a UUID.");
    }
}
