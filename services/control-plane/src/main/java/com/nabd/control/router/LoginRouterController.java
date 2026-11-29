package com.nabd.control.router;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** PLT-063. The public resolve call (no token, rate-limited per IP) and the cells' registration call (service token). */
@RestController
public class LoginRouterController {

    public record ResolveRequest(String identifier) {
    }

    public record RegisterRequest(String identifier, String region) {
    }

    private final LoginRouter router;
    private final LoginRouterProperties props;
    /** client IP to {minute, count}. shortcut: per pod and in memory, so the limit is per replica; move to Valkey if replicas multiply. */
    private final Map<String, long[]> windows = new ConcurrentHashMap<>();

    public LoginRouterController(LoginRouter router, LoginRouterProperties props) {
        this.router = router;
        this.props = props;
    }

    @PostMapping("/v1/login-router/resolve")
    public ResponseEntity<?> resolve(@RequestBody ResolveRequest body, HttpServletRequest req) {
        if (!allow(req.getRemoteAddr())) {
            return problem(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many sign-in lookups. Try again in a minute.");
        }
        return ResponseEntity.ok(router.resolve(body == null ? null : body.identifier()));
    }

    @PostMapping("/internal/v1/login-routes")
    public ResponseEntity<?> register(@RequestBody RegisterRequest body, @RequestHeader(value = "Authorization", required = false) String auth) {
        if (!authorised(auth)) return problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "A service token is required.");
        if (body == null || !router.register(body.identifier(), body.region())) {
            return problem(HttpStatus.UNPROCESSABLE_ENTITY, "ROUTE_REJECTED", "The identifier or the region cannot be routed.");
        }
        return ResponseEntity.noContent().build();
    }

    boolean authorised(String auth) {
        String want = props.internalToken();
        return want != null && !want.isBlank() && auth != null && auth.startsWith("Bearer ")
                && MessageDigest.isEqual(auth.substring(7).getBytes(StandardCharsets.UTF_8), want.getBytes(StandardCharsets.UTF_8));
    }

    private boolean allow(String ip) {
        long minute = System.currentTimeMillis() / 60_000;
        if (windows.size() > 10_000) windows.values().removeIf(w -> w[0] != minute);
        long[] w = windows.compute(ip, (k, v) -> v == null || v[0] != minute ? new long[]{minute, 1} : new long[]{minute, v[1] + 1});
        return w[1] <= props.resolvePerMinute();
    }

    static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        p.setType(URI.create("https://nabd.health/problems/" + code));
        p.setTitle(code);
        return ResponseEntity.status(status).body(p);
    }
}
