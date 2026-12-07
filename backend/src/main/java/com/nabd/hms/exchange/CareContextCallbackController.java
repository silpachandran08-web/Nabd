package com.nabd.hms.exchange;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.identity.api.AbdmCallbackSignature;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * IDC-057: the ABDM HIP callbacks for patient-initiated linking (discovery, link init, link confirm). Anonymous at the HTTP layer
 * (PublicEndpointsSecurityConfig, /abdm/v3/hip/**); the gateway's signed bearer is verified here and anything else is 401. Always 202 for a signed, well-formed
 * request: the answer goes back to the gateway afterwards. The body is never logged.
 */
@RestController
class CareContextCallbackController {

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(name = "Idc057Identifier")
    record IdentifierDto(String type, String value) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(name = "Idc057DiscoverPatient")
    record DiscoverPatient(String id, List<IdentifierDto> verifiedIdentifiers) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(name = "Idc057DiscoverRequest")
    record DiscoverRequest(String requestId, String transactionId, String hipId, DiscoverPatient patient) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(name = "Idc057CareContextRef")
    record CareContextRef(String referenceNumber) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(name = "Idc057InitPatient")
    record InitPatient(String id, String referenceNumber, List<CareContextRef> careContexts) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(name = "Idc057InitRequest")
    record InitRequest(String requestId, String transactionId, String hipId, InitPatient patient) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(name = "Idc057Confirmation")
    record Confirmation(String linkRefNumber, String token) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(name = "Idc057ConfirmRequest")
    record ConfirmRequest(String requestId, String transactionId, String hipId, Confirmation confirmation) {
    }

    private final AbdmCallbackSignature auth;
    private final CareContextCallbackService service;

    CareContextCallbackController(AbdmCallbackSignature auth, CareContextCallbackService service) {
        this.auth = auth;
        this.service = service;
    }

    @PostMapping("/abdm/v3/hip/discover")
    ResponseEntity<Void> discover(@RequestHeader(value = "Authorization", required = false) String authorization,
                                  @RequestHeader(value = "X-HIP-ID", required = false) String hipHeader, @Valid @RequestBody DiscoverRequest req) {
        auth.require(authorization);
        String hip = hip(hipHeader, req.hipId(), req.requestId(), req.patient());
        List<CareContextCallbackService.Identifier> ids = req.patient().verifiedIdentifiers() == null ? List.of()
                : req.patient().verifiedIdentifiers().stream().limit(10).map(i -> new CareContextCallbackService.Identifier(i.type(), i.value())).toList();
        service.discover(hip, req.requestId().strip(), req.transactionId(), req.patient().id(), ids);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/abdm/v3/hip/link/init")
    ResponseEntity<Void> init(@RequestHeader(value = "Authorization", required = false) String authorization,
                              @RequestHeader(value = "X-HIP-ID", required = false) String hipHeader, @Valid @RequestBody InitRequest req) {
        auth.require(authorization);
        String hip = hip(hipHeader, req.hipId(), req.requestId(), req.patient());
        InitPatient p = req.patient();
        service.init(hip, req.requestId().strip(), req.transactionId(), p.id(), p.referenceNumber(),
                p.careContexts() == null ? List.of() : p.careContexts().stream().map(c -> c == null ? null : c.referenceNumber()).toList());
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/abdm/v3/hip/link/confirm")
    ResponseEntity<Void> confirm(@RequestHeader(value = "Authorization", required = false) String authorization,
                                 @RequestHeader(value = "X-HIP-ID", required = false) String hipHeader, @Valid @RequestBody ConfirmRequest req) {
        auth.require(authorization);
        String hip = hip(hipHeader, req.hipId(), req.requestId(), req.confirmation());
        service.confirm(hip, req.requestId().strip(), req.transactionId(), req.confirmation().linkRefNumber(), req.confirmation().token());
        return ResponseEntity.accepted().build();
    }

    private static String hip(String header, String body, String requestId, Object payload) {
        String hip = header != null && !header.isBlank() ? header : body;
        if (hip == null || hip.isBlank() || requestId == null || requestId.isBlank() || requestId.length() > 100 || payload == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-callback", "Invalid callback", "requestId, hipId and the request body are required.");
        }
        return hip.strip();
    }
}
