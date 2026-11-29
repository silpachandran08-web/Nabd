package com.nabd.control.ops;

import com.nabd.control.ControlPlaneProperties;
import com.nabd.control.router.LoginRouterProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

/**
 * PLT-063: the operator fleet view. Asks every cell for its regional aggregate in parallel and returns only the five aggregate
 * fields per region, copied by name: a field a cell adds later (or a patient-level one it should not send) never passes through.
 * A cell that fails or times out is listed as unavailable and the other regions still load.
 */
@RestController
public class FleetController {

    private final CellOpsClient cells;
    private final ControlPlaneProperties props;
    private final LoginRouterProperties router;

    public FleetController(CellOpsClient cells, ControlPlaneProperties props, LoginRouterProperties router) {
        this.cells = cells;
        this.props = props;
        this.router = router;
    }

    @GetMapping("/internal/v1/ops/fleet")
    public ResponseEntity<?> fleet(@RequestHeader(value = "Authorization", required = false) String auth) {
        String want = router.internalToken();
        if (want == null || want.isBlank() || auth == null || !auth.startsWith("Bearer ")
                || !MessageDigest.isEqual(auth.substring(7).getBytes(StandardCharsets.UTF_8), want.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(401).body(Map.of("title", "UNAUTHORIZED", "status", 401));
        }
        var names = new TreeSet<String>(props.cells().urls().keySet());
        props.regions().forEach(r -> names.add(r.toLowerCase(Locale.ROOT)));
        List<CompletableFuture<Map<String, Object>>> calls = new ArrayList<>();
        for (String cell : names) {
            calls.add(CompletableFuture.supplyAsync(() -> entry(cell)));
        }
        return ResponseEntity.ok(Map.of("regions", calls.stream().map(CompletableFuture::join).toList()));
    }

    private Map<String, Object> entry(String cell) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("cell", cell);
        e.put("region", cell.toUpperCase(Locale.ROOT));
        try {
            Map<String, Object> s = cells.summary(cell);
            Map<String, Object> out = new LinkedHashMap<>();
            for (String k : List.of("tenants", "facilities", "sloStatus")) out.put(k, s.get(k));
            out.put("auditChain", pick(s.get("auditChain"), "verifyRuns", "verifyFailures"));
            out.put("queueLag", pick(s.get("queueLag"), "pending", "dead", "oldestPendingSeconds"));
            e.put("available", true);
            e.put("summary", out);
        } catch (RuntimeException ex) {
            e.put("available", false);
            e.put("summary", null);
        }
        return e;
    }

    private static Map<String, Object> pick(Object nested, String... keys) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : keys) out.put(k, nested instanceof Map<?, ?> m ? m.get(k) : null);
        return out;
    }
}
