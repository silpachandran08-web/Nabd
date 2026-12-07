package com.nabd.control.onboarding;

import com.nabd.control.provisioning.CellClient.CellException;
import com.nabd.control.router.LoginRouterProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

/**
 * COM-018: the operator door onto the WhatsApp onboarding board. Same internal bearer as the rest of /internal/v1/ops; the operator console
 * (platform:onboarding.view / .edit) authenticates the operator and calls here.
 * shortcut: the bearer proves the caller is the console's server, not which operator; same limit as OperatorProvisioningController.
 */
@RestController
public class OnboardingController {

    private static final String BASE = "/internal/v1/ops/whatsapp-onboarding";
    private final OnboardingCases cases;
    private final LoginRouterProperties props;

    public OnboardingController(OnboardingCases cases, LoginRouterProperties props) {
        this.cases = cases;
        this.props = props;
    }

    public record Create(UUID tenantId, UUID ownerOperatorId) {
    }

    public record Update(String step, UUID ownerOperatorId, String note) {
    }

    @GetMapping(BASE)
    public ResponseEntity<?> list(@RequestHeader(value = "Authorization", required = false) String auth, @RequestParam(required = false) String status,
                                  @RequestParam(required = false) String region, @RequestParam(required = false) String cursor) {
        ResponseEntity<?> denied = denied(auth);
        return denied != null ? denied : ResponseEntity.ok(cases.list(status, region, cursor, today()));
    }

    @PostMapping(BASE)
    public ResponseEntity<?> create(@RequestHeader(value = "Authorization", required = false) String auth, @RequestBody Create b) {
        ResponseEntity<?> denied = denied(auth);
        if (denied != null) return denied;
        if (b.tenantId() == null) throw new CellException(400, "BAD_REQUEST", "tenantId is required.", false);
        return ResponseEntity.status(201).body(cases.create(b.tenantId(), b.ownerOperatorId(), today()));
    }

    @PatchMapping(BASE + "/{caseId}")
    public ResponseEntity<?> update(@RequestHeader(value = "Authorization", required = false) String auth, @PathVariable UUID caseId, @RequestBody Update b) {
        ResponseEntity<?> denied = denied(auth);
        return denied != null ? denied : ResponseEntity.ok(cases.update(caseId, b.step(), b.ownerOperatorId(), b.note(), today()));
    }

    @ExceptionHandler(CellException.class)
    ResponseEntity<?> refused(CellException e) {
        int status = e.status() >= 400 && e.status() < 600 ? e.status() : 502;
        return ResponseEntity.status(status).body(Map.of("title", e.code(), "status", status, "detail", String.valueOf(e.getMessage())));
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private ResponseEntity<?> denied(String auth) {
        String want = props.internalToken();
        if (want == null || want.isBlank() || auth == null || !auth.startsWith("Bearer ")
                || !MessageDigest.isEqual(auth.substring(7).getBytes(StandardCharsets.UTF_8), want.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(401).body(Map.of("title", "UNAUTHORIZED", "status", 401));
        }
        return null;
    }
}
