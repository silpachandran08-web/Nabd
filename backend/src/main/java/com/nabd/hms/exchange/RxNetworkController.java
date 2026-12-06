package com.nabd.hms.exchange;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.exchange.dto.RxClaimDtos;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-034: a pharmacy dispenses an e-Rx issued by another Nabd clinic. */
@RestController
@RequestMapping("/v1/exchange/rx-claims")
public class RxNetworkController {

    private final RxNetworkService service;

    RxNetworkController(RxNetworkService service) {
        this.service = service;
    }

    /** 201 with what remains per line. 409 already-dispensed (also exceeds-remaining, revoked, expired), 403 cross-region, 422 signature-invalid.
     * Idempotency-Key required: it is also the claim key in the exchange, so a retry replays the first answer. */
    @Idempotent
    @PostMapping
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    @ResponseStatus(HttpStatus.CREATED)
    public RxClaimDtos.Created claim(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") String key,
                                     @Valid @RequestBody RxClaimDtos.ClaimRequest req, HttpServletRequest http) {
        return service.claim(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), key, req);
    }

    /** What is left to dispense per line; 404 for an unknown Rx. */
    @GetMapping("/{rxId}")
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public RxClaimDtos.Status status(@PathVariable UUID rxId) {
        return service.status(rxId);
    }
}
