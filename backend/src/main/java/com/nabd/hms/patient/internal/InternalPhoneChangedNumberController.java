package com.nabd.hms.patient.internal;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * COM-041: the Comms Gateway relays Meta's "user changed number" notice here; the number is flagged for re-verification in the clinic(s) the
 * gateway resolved (the Edge then asks for a code and the date of birth before serving records). shortcut: the shared comms service token
 * (app.internal.comms-token, blank = closed) stands in for the "comms-gateway" mTLS identity, as for the claim check and the SMS keyword relay.
 * The number arrives as its SHA-256 only; nothing here logs it.
 */
@RestController
class InternalPhoneChangedNumberController {

    @Schema(name = "PhoneChangedNumberRequest")
    record Request(@NotNull UUID tenantId, @NotNull @Pattern(regexp = "[0-9a-f]{64}") String phoneHash) {
    }

    @Schema(name = "PhoneChangedNumberResponse")
    record Response(boolean flagged) {
    }

    private static final String SERVICE = "comms-gateway";

    private final TenantScope tenantScope;
    private final PhoneReverificationService reverifications;
    private final byte[] token;

    InternalPhoneChangedNumberController(TenantScope tenantScope, PhoneReverificationService reverifications,
                                         @Value("${app.internal.comms-token:}") String token) {
        this.tenantScope = tenantScope;
        this.reverifications = reverifications;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/internal/v1/phone-reverifications:changed-number")
    Response changed(@RequestHeader(value = "X-Internal-Token", required = false) String presented, @Valid @RequestBody Request req) {
        if (token.length == 0 || presented == null || !MessageDigest.isEqual(token, presented.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized", "Internal service identity required.");
        }
        return tenantScope.run(req.tenantId(), () -> new Response(reverifications.flagChangedNumber(req.tenantId(), SERVICE, req.phoneHash())));
    }
}
