package com.nabd.hms.exchange.abdm;

import com.nabd.hms.identity.api.AbdmGatewayAuth;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * IDC-059: the HIU callbacks of the ABDM gateway. Anonymous at the HTTP layer (PublicEndpointsSecurityConfig, /abdm/v3/hiu/); the four gateway answers verify the
 * gateway's signed bearer first (the same {@link AbdmGatewayAuth} as the HIP callbacks; 401 without a key set). The data push comes from the HIP, not the gateway: it
 * is accepted only for a transaction id this clinic was given and only if it decrypts with the one-time key. Always 202 for a well-formed call; the body is never
 * logged (it carries the patient's ABHA address and, for the push, clinical content).
 */
@RestController
class AbdmHiuCallbackController {

    private final AbdmGatewayAuth auth;
    private final AbdmHiuService service;

    AbdmHiuCallbackController(AbdmGatewayAuth auth, AbdmHiuService service) {
        this.auth = auth;
        this.service = service;
    }

    @PostMapping("/abdm/v3/hiu/consent/request/on-init")
    ResponseEntity<Void> onInit(@RequestHeader(value = "Authorization", required = false) String authorization, @Valid @RequestBody Map<String, Object> body) {
        auth.require(authorization);
        service.onInit(body);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/abdm/v3/hiu/consent/request/notify")
    ResponseEntity<Void> notify(@RequestHeader(value = "Authorization", required = false) String authorization, @RequestHeader(value = "REQUEST-ID", required = false) String requestId,
                                @Valid @RequestBody Map<String, Object> body) {
        auth.require(authorization);
        service.onNotify(requestId, body);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/abdm/v3/hiu/consent/on-fetch")
    ResponseEntity<Void> onFetch(@RequestHeader(value = "Authorization", required = false) String authorization, @Valid @RequestBody Map<String, Object> body) {
        auth.require(authorization);
        service.onFetch(body);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/abdm/v3/hiu/health-information/on-request")
    ResponseEntity<Void> onRequest(@RequestHeader(value = "Authorization", required = false) String authorization, @Valid @RequestBody Map<String, Object> body) {
        auth.require(authorization);
        service.onRequest(body);
        return ResponseEntity.accepted().build();
    }

    /** The data-push URL this clinic gives the HIPs (app.abdm.hiu.data-push-url). */
    @PostMapping("/abdm/v3/hiu/health-information/transfer")
    ResponseEntity<Void> transfer(@Valid @RequestBody Map<String, Object> body) {
        service.receive(body);
        return ResponseEntity.accepted().build();
    }
}
