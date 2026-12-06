package com.nabd.edge;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ACC-054: GET /internal/v1/aggregator/demand, called only by Core (which holds the operator authorities and answers the console).
 * Service bearer token; empty token configured = always 401. Aggregates only, no cache header beyond no-store.
 */
@RestController
class AggregatorDemandApi {

    private final DemandRollup rollup;
    private final EdgeProperties props;

    AggregatorDemandApi(DemandRollup rollup, EdgeProperties props) {
        this.rollup = rollup;
        this.props = props;
    }

    @GetMapping("/internal/v1/aggregator/demand")
    ResponseEntity<?> demand(@RequestHeader(value = "Authorization", required = false) String auth,
                             @RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        String want = props.demandToken();
        if (want.isBlank() || auth == null || !auth.startsWith("Bearer ")
                || !MessageDigest.isEqual(auth.substring(7).getBytes(StandardCharsets.UTF_8), want.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(401).header("Cache-Control", "no-store").body(Map.of("status", 401, "code", "UNAUTHORIZED"));
        }
        LocalDate yesterday = rollup.today().minusDays(1);
        try {
            LocalDate f = from == null ? yesterday : LocalDate.parse(from);
            LocalDate t = to == null ? f : LocalDate.parse(to);
            if (t.isBefore(f) || f.plusDays(92).isBefore(t)) {
                return ResponseEntity.status(400).body(Map.of("status", 400, "code", "VALIDATION", "field", "to"));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("from", f.toString());
            body.put("to", t.toString());
            body.put("rows", rollup.report(f, t));
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(body);
        } catch (DateTimeParseException e) {
            return ResponseEntity.status(400).body(Map.of("status", 400, "code", "VALIDATION", "field", "from"));
        }
    }
}
