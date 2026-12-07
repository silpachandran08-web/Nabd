package com.nabd.hms.insurance.web;

import com.nabd.hms.insurance.internal.PreauthService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * FIN-037: the claims partner's status webhook. Public: the partner cannot send our JWT, so the HMAC-SHA256 (hex) of the raw body in
 * X-Webhook-Signature is the only credential (401 BAD_SIGNATURE). The body is never logged. The clinic entitlement guard skips this path:
 * the clinic is only known after the signature checks out.
 */
@RestController
@RequestMapping("/v1/insurance/webhooks")
public class PreauthWebhookController {

    private final PreauthService service;

    PreauthWebhookController(PreauthService service) {
        this.service = service;
    }

    @PostMapping("/{partner}")
    public ResponseEntity<Void> webhook(@PathVariable String partner, @RequestBody byte[] body, @RequestHeader(value = "X-Webhook-Signature", required = false) String signature) {
        service.receive(partner, body, signature);
        return ResponseEntity.ok().build();
    }
}
