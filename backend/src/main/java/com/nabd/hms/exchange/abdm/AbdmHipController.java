package com.nabd.hms.exchange.abdm;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.identity.api.AbdmGatewayAuth;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * IDC-058: the HIP callbacks of the ABDM gateway. Anonymous at the HTTP layer (PublicEndpointsSecurityConfig, /abdm/v3/hip/); the gateway's signed
 * bearer is verified first and anything else is 401 (fails closed without a key set). Always 202 for a signed, well-formed call: the answer to ABDM goes
 * out afterwards through the gateway. The body is never logged (it carries the patient's ABHA address). Both calls are idempotent per consent id and
 * transaction id.
 */
@RestController
class AbdmHipController {

    private final AbdmGatewayAuth auth;
    private final AbdmHipService service;

    AbdmHipController(AbdmGatewayAuth auth, AbdmHipService service) {
        this.auth = auth;
        this.service = service;
    }

    @PostMapping("/abdm/v3/hip/consent/notify")
    ResponseEntity<Void> consentNotify(@RequestHeader(value = "Authorization", required = false) String authorization,
                                       @RequestHeader(value = "X-HIP-ID", required = false) String hip, @RequestHeader(value = "REQUEST-ID", required = false) String requestId,
                                       @Valid @RequestBody Map<String, Object> body) {
        auth.require(authorization);
        service.consentNotify(hip, requestId, body);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/abdm/v3/hip/health-information/request")
    ResponseEntity<Void> healthInformationRequest(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                  @RequestHeader(value = "X-HIP-ID", required = false) String hip, @RequestHeader(value = "REQUEST-ID", required = false) String requestId,
                                                  @RequestHeader(value = "X-HIU-ID", required = false) String hiu,
                                                  @Valid @RequestBody Map<String, Object> body) {
        auth.require(authorization);
        if (hip == null || hip.isBlank()) throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request", "X-HIP-ID is required.");
        service.healthInformationRequest(hip, hiu, requestId, body);
        return ResponseEntity.accepted().build();
    }
}
