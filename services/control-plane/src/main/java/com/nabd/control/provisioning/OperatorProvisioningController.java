package com.nabd.control.provisioning;

import com.nabd.control.provisioning.CellClient.CellException;
import com.nabd.control.router.LoginRouterProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-062 AC2/AC4: the operator REST door onto the provisioning saga and the two-operator lifecycle moves. A job is created
 * (queued), run, and retried from its failing step; a suspend/offboard is requested by one operator and approved by another,
 * and only then is the cell called. Same internal bearer as the fleet view; the operator ids come in headers and bodies.
 *
 * shortcut: the bearer proves the caller is the operator console's server, not which operator it is; the console must
 * authenticate the operator and pass X-Operator-Id. Replace with operator sign-in in this service when it has one.
 */
@RestController
public class OperatorProvisioningController {

    private static final String BASE = "/internal/v1/ops";

    private final ProvisioningSaga saga;
    private final LifecycleApprovals approvals;
    private final LoginRouterProperties props;

    public OperatorProvisioningController(ProvisioningSaga saga, LifecycleApprovals approvals, LoginRouterProperties props) {
        this.saga = saga;
        this.approvals = approvals;
        this.props = props;
    }

    public record CreateJob(String slug, String name, String region, String ownerName, String ownerEmail, String ownerMobile, String timezone,
                            String planCode, String brandName, String edition, UUID sourceTenantId, String branchCode, String branchAddress,
                            List<String> copySections) {
    }

    public record LifecycleMove(String to, String reason) {
    }

    @PostMapping(BASE + "/provisioning-jobs")
    public ResponseEntity<?> create(@RequestHeader(value = "Authorization", required = false) String auth,
                                    @RequestHeader(value = "X-Operator-Id", required = false) String operator, @RequestBody CreateJob b) {
        ResponseEntity<?> denied = denied(auth);
        if (denied != null) return denied;
        UUID by = operatorUuid(operator);
        UUID id = saga.submit(new ProvisioningSaga.Request(by, b.slug(), b.name(), b.region(), b.ownerName(), b.ownerEmail(), b.ownerMobile(),
                b.timezone(), b.planCode(), b.brandName(), b.edition(), b.sourceTenantId(), b.branchCode(), b.branchAddress(), b.copySections()));
        return ResponseEntity.status(201).body(saga.view(id));
    }

    @GetMapping(BASE + "/provisioning-jobs/{id}")
    public ResponseEntity<?> job(@RequestHeader(value = "Authorization", required = false) String auth, @PathVariable UUID id) {
        ResponseEntity<?> denied = denied(auth);
        return denied != null ? denied : ResponseEntity.ok(saga.view(id));
    }

    @PostMapping(BASE + "/provisioning-jobs/{id}/run")
    public ResponseEntity<?> run(@RequestHeader(value = "Authorization", required = false) String auth, @PathVariable UUID id) {
        ResponseEntity<?> denied = denied(auth);
        return denied != null ? denied : ResponseEntity.ok(saga.run(id));
    }

    @PostMapping(BASE + "/provisioning-jobs/{id}/retry")
    public ResponseEntity<?> retry(@RequestHeader(value = "Authorization", required = false) String auth, @PathVariable UUID id) {
        ResponseEntity<?> denied = denied(auth);
        return denied != null ? denied : ResponseEntity.ok(saga.retry(id));
    }

    /** One operator asks; nothing reaches the cell until a different operator approves. */
    @PostMapping(BASE + "/tenants/{tenantId}/lifecycle-requests")
    public ResponseEntity<?> request(@RequestHeader(value = "Authorization", required = false) String auth,
                                     @RequestHeader(value = "X-Operator-Id", required = false) String operator, @PathVariable UUID tenantId,
                                     @RequestBody LifecycleMove b) {
        ResponseEntity<?> denied = denied(auth);
        if (denied != null) return denied;
        if (operator == null || operator.isBlank() || b.to() == null || b.to().isBlank() || b.reason() == null || b.reason().isBlank()) {
            return bad("X-Operator-Id, to and reason are required.");
        }
        return ResponseEntity.status(201).body(Map.of("requestId", approvals.request(tenantId, b.to(), b.reason(), operator), "status", "pending"));
    }

    @PostMapping(BASE + "/lifecycle-requests/{requestId}/approve")
    public ResponseEntity<?> approve(@RequestHeader(value = "Authorization", required = false) String auth,
                                     @RequestHeader(value = "X-Operator-Id", required = false) String operator, @PathVariable UUID requestId) {
        ResponseEntity<?> denied = denied(auth);
        if (denied != null) return denied;
        if (operator == null || operator.isBlank()) return bad("X-Operator-Id is required.");
        return ResponseEntity.ok(Map.of("requestId", requestId, "status", approvals.approve(requestId, operator)));
    }

    @ExceptionHandler(CellException.class)
    ResponseEntity<?> refused(CellException e) {
        int status = e.status() >= 400 && e.status() < 600 ? e.status() : 502;
        return ResponseEntity.status(status).body(Map.of("title", e.code(), "status", status, "detail", String.valueOf(e.getMessage())));
    }

    private static ResponseEntity<?> bad(String detail) {
        return ResponseEntity.status(400).body(Map.of("title", "BAD_REQUEST", "status", 400, "detail", detail));
    }

    private static UUID operatorUuid(String operator) {
        try {
            return UUID.fromString(operator);
        } catch (RuntimeException e) {
            throw new CellException(400, "OPERATOR_REQUIRED", "X-Operator-Id must be the operator's id.", false);
        }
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
