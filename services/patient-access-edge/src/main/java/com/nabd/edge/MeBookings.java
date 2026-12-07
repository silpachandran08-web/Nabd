package com.nabd.edge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * ACC-048: "my bookings" and the live queue for a patient signed in with the ACC-047 phone + OTP session (bearer token {tenant}.{challenge}.{secret};
 * the tenant comes from the token and is checked against the stored session, so one clinic's session never opens another's data).
 * Every read and write is for the household behind the session's phone hash only; an appointment that is not in that household is the same 404
 * as one that does not exist (no information leak). Reschedule and cancel go through the same Core route and rules as chat (ACC-007/009).
 * The queue stream polls Core's status every 3 s per open stream (shortcut: fan-out from the visit event stream when streams outnumber ~1k).
 */
@RestController
class MeBookings {

    private static final Logger log = LoggerFactory.getLogger(MeBookings.class);
    private static final String NO_STORE = "no-store";
    private static final long POLL_SECONDS = 3;
    private static final long STREAM_MAX_MS = 5 * 60_000L;
    private static final int MAX_STREAMS_PER_PHONE = 3;

    public record ActionRequest(String newStartTime, String reasonCode) {
    }

    private record Who(UUID tenantId, String phoneHash) {
    }

    private final CoreClient core;
    private final RateLimiter limiter;
    private final TenantTx tx;
    private final ScheduledExecutorService poller = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "me-queue-stream");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicInteger> streams = new java.util.concurrent.ConcurrentHashMap<>();

    MeBookings(CoreClient core, RateLimiter limiter, TenantTx tx) {
        this.core = core;
        this.limiter = limiter;
        this.tx = tx;
    }

    @GetMapping("/public/v1/me/appointments")
    ResponseEntity<?> list(@RequestParam(defaultValue = "upcoming") String scope, @RequestParam(required = false) String cursor,
                           @RequestHeader(value = "Authorization", required = false) String auth) {
        Who w = who(auth);
        if (w == null) return problem(401, "UNAUTHENTICATED");
        if (limited(w)) return problem(429, "RATE_LIMITED");
        if (!List.of("upcoming", "past").contains(scope)) return problem(400, "INVALID_SCOPE");
        Map<UUID, String> doctors = core.profile(w.tenantId()).doctors().stream().collect(Collectors.toMap(CoreClient.Doctor::id, CoreClient.Doctor::name, (a, b) -> a));
        var items = core.myAppointments(w.tenantId(), w.phoneHash(), scope).stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("appointmentRef", a.appointmentId());
            m.put("patientRef", a.patientRef());
            m.put("firstName", a.firstName());
            m.put("doctorId", a.doctorId());
            m.put("doctorName", doctors.getOrDefault(a.doctorId(), ""));
            m.put("startTime", a.startTime());
            m.put("status", a.status());
            return m;
        }).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("nextCursor", null);
        return ok(out);
    }

    @GetMapping("/public/v1/me/reason-codes")
    ResponseEntity<?> reasons(@RequestParam(required = false) String locale, @RequestHeader(value = "Authorization", required = false) String auth) {
        Who w = who(auth);
        if (w == null) return problem(401, "UNAUTHENTICATED");
        if (limited(w)) return problem(429, "RATE_LIMITED");
        return ok(Map.of("items", core.reasonCodes(w.tenantId(), "cancel", locale)));
    }

    @PostMapping("/public/v1/me/appointments/{ref}/{action}")
    ResponseEntity<?> act(@PathVariable String ref, @PathVariable String action, @RequestBody(required = false) ActionRequest r,
                          @RequestHeader(value = "Authorization", required = false) String auth,
                          @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        Who w = who(auth);
        if (w == null) return problem(401, "UNAUTHENTICATED");
        if (limited(w)) return problem(429, "RATE_LIMITED");
        if (!List.of("reschedule", "cancel").contains(action)) return problem(404, "NOT_FOUND");
        if (key == null || key.isBlank() || key.length() > 64) return problem(400, "IDEMPOTENCY_KEY_REQUIRED");
        UUID id = uuid(ref);
        if (id == null) return problem(404, "NOT_FOUND");
        String patientRef = ownerOf(w, id);
        if (patientRef == null) return problem(404, "NOT_FOUND");
        Map<String, String> extra = new LinkedHashMap<>();
        if (action.equals("reschedule")) {
            try {
                extra.put("newStartTime", Instant.parse(r == null ? "" : r.newStartTime()).toString());
            } catch (RuntimeException e) {
                return problem(400, "INVALID_SLOT");
            }
        } else {
            var chosen = r == null || r.reasonCode() == null ? null
                    : core.reasonCodes(w.tenantId(), "cancel", null).stream().filter(c -> c.code().equals(r.reasonCode())).findFirst().orElse(null);
            if (chosen == null) return problem(400, "REASON_REQUIRED");
            extra.put("reasonCode", chosen.code());
            if (chosen.requiresNote()) extra.put("note", "Patient chose this reason on the patient web app");
        }
        String seed = w.tenantId() + "|" + w.phoneHash() + "|" + key + "|" + id;
        var res = core.act(w.tenantId(), id, action, patientRef, extra, seed);
        return switch (res.outcome()) {
            case OK -> ok(Map.of("status", action.equals("cancel") ? "CANCELLED" : "RESCHEDULED"));
            case INSIDE_WINDOW -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("status", 422);
                m.put("code", "INSIDE_CANCELLATION_WINDOW");
                m.put("windowHours", res.windowHours());
                yield ResponseEntity.status(422).header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(m);
            }
            case CONFLICT -> problem(409, "SLOT_TAKEN");
            default -> problem(404, "NOT_FOUND");
        };
    }

    /** Own entries only: Core's status is read for the session's phone hash, never for a caller-named patient or appointment. */
    @GetMapping("/public/v1/me/queue/stream")
    Object stream(@RequestHeader(value = "Authorization", required = false) String auth) {
        Who w = who(auth);
        if (w == null) return problem(401, "UNAUTHENTICATED");
        if (limited(w)) return problem(429, "RATE_LIMITED");
        String k = w.tenantId() + ":" + w.phoneHash();
        if (streams.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet() > MAX_STREAMS_PER_PHONE) {
            release(k);
            return problem(429, "TOO_MANY_STREAMS");
        }
        SseEmitter em = new SseEmitter(STREAM_MAX_MS);
        var done = new java.util.concurrent.atomic.AtomicBoolean();
        var last = new java.util.concurrent.atomic.AtomicReference<String>("");
        var version = new AtomicInteger();
        var task = new ScheduledFuture<?>[1];
        Runnable stop = () -> {
            if (done.compareAndSet(false, true)) {
                if (task[0] != null) task[0].cancel(false);
                release(k);
            }
        };
        em.onCompletion(stop);
        em.onTimeout(stop);
        em.onError(e -> stop.run());
        task[0] = poller.scheduleWithFixedDelay(() -> {
            try {
                var items = core.status(w.tenantId(), w.phoneHash()).stream().map(v -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("appointmentRef", v.appointmentId());
                    m.put("position", v.position());
                    m.put("rangeLabel", v.text());
                    return m;
                }).toList();
                String sig = items.toString();
                if (!sig.equals(last.getAndSet(sig)) || version.get() == 0) {
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("items", items);
                    ev.put("v", version.incrementAndGet());
                    em.send(SseEmitter.event().name("queue").data(ev, org.springframework.http.MediaType.APPLICATION_JSON));
                } else {
                    em.send(SseEmitter.event().comment("keep-alive"));
                }
            } catch (IOException | RuntimeException e) {
                stop.run();
                if (e instanceof RuntimeException) {
                    log.warn("queue stream stopped: {}", e.getClass().getSimpleName()); // log-phi-ok: class name only
                }
                em.completeWithError(e);
            }
        }, 0, POLL_SECONDS, TimeUnit.SECONDS);
        return em;
    }

    @ExceptionHandler({Http.UpstreamDown.class, Http.UpstreamStatusException.class})
    ResponseEntity<?> upstream(RuntimeException e) {
        log.warn("me bookings upstream failed: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name only
        return problem(503, "UNAVAILABLE");
    }

    // ---- helpers ----

    private void release(String k) {
        streams.computeIfPresent(k, (x, n) -> n.decrementAndGet() <= 0 ? null : n);
    }

    private boolean limited(Who w) {
        return limiter.phone(w.tenantId(), w.phoneHash()) != RateLimiter.Decision.ALLOW;
    }

    /** The household member whose appointment this is, or null (not theirs and not there look the same). */
    private String ownerOf(Who w, UUID appointmentId) {
        for (String ref : core.householdRefs(w.tenantId(), w.phoneHash())) {
            if (core.detail(w.tenantId(), appointmentId, ref) != null) return ref;
        }
        return null;
    }

    private Who who(String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) return null;
        String[] p = auth.substring(7).split("\\.");
        if (p.length != 3) return null;
        UUID tenant = uuid(p[0]), id = uuid(p[1]);
        if (tenant == null || id == null) return null;
        String ph = tx.run(tenant, (jdbc, st) -> jdbc.queryForList("SELECT phone_hash FROM otp_challenges WHERE id = ? AND session_hash = ? AND verified_at IS NOT NULL AND session_expires_at > now()",
                String.class, id, sha(p[2])).stream().findFirst().orElse(null));
        return ph == null ? null : new Who(tenant, ph);
    }

    private static ResponseEntity<?> ok(Object body) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(body);
    }

    private static ResponseEntity<Map<String, Object>> problem(int status, String code) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(Map.of("status", status, "code", code));
    }

    private static UUID uuid(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
