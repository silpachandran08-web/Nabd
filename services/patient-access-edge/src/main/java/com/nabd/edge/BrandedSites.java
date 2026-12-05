package com.nabd.edge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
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
import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * ACC-047: the clinic's branded booking page and embeddable widget. Unauthenticated public surface: a clinic is named only by its public slug
 * (Core resolves it; unknown, unpublished and foreign slugs are the same 404), reads are cacheable and carry no patient data, every OTP/session/booking
 * response is no-store. The booking goes through the same Core route and ACC-009 policy as WhatsApp, with channel web or widget.
 * The session is a bearer token kept in page memory (an httpOnly cookie would not be sent from an iframe on another site).
 */
@RestController
class BrandedSites {

    private static final Logger log = LoggerFactory.getLogger(BrandedSites.class);
    private static final SecureRandom RNG = new SecureRandom();
    private static final Pattern SLUG = Pattern.compile("^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$");
    private static final String PUBLIC_CACHE = "public, max-age=60, stale-while-revalidate=300";
    private static final String NO_STORE = "no-store";
    private static final int MAX_ATTEMPTS = 5;
    private static final Set<String> ASSETS = Set.of("widget.js", "page.js", "page.css");

    public record OtpRequest(String phone, String siteSlug) {
    }

    public record OtpVerify(String siteSlug, String challengeId, String code) {
    }

    public record BookRequest(String siteSlug, String doctorId, String slotStart, String forPatientRef, String via) {
    }

    private final CoreClient core;
    private final CommsClient comms;
    private final RateLimiter limiter;
    private final TenantTx tx;
    private final AvailabilityProjection availability;

    BrandedSites(CoreClient core, CommsClient comms, RateLimiter limiter, TenantTx tx, AvailabilityProjection availability) {
        this.core = core;
        this.comms = comms;
        this.limiter = limiter;
        this.tx = tx;
        this.availability = availability;
    }

    // ---- public reads (cacheable, same for every visitor) ----

    @GetMapping("/public/v1/sites/{slug}")
    ResponseEntity<?> site(@PathVariable String slug) {
        var s = load(slug);
        if (s == null) return problem(404, "NOT_FOUND");
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("clinicName", s.clinicName());
        v.put("logoUrl", s.logoUrl().isEmpty() ? null : s.logoUrl());
        v.put("theme", s.theme());
        v.put("introText", s.introText());
        v.put("languages", s.languages());
        v.put("timeZone", s.timeZone());
        v.put("doctors", s.doctors().stream().map(d -> Map.of("doctorId", d.id(), "name", d.name())).toList());
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PUBLIC_CACHE).body(v);
    }

    @GetMapping("/public/v1/sites/{slug}/availability")
    ResponseEntity<?> slots(@PathVariable String slug, @RequestParam String doctorId, @RequestParam String date) {
        var s = load(slug);
        UUID doctor = uuid(doctorId);
        if (s == null || doctor == null || s.doctors().stream().noneMatch(d -> d.id().equals(doctor))) return problem(404, "NOT_FOUND");
        LocalDate day;
        try {
            day = LocalDate.parse(date);
        } catch (DateTimeParseException e) {
            return problem(400, "INVALID_DATE");
        }
        var starts = AvailabilityProjection.slotStarts(availability.read(s.tenantId(), doctor, day)).stream().map(Instant::toString).toList();
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "public, max-age=30").body(Map.of("date", day.toString(), "slots", starts));
    }

    @GetMapping("/public/v1/widget.js")
    ResponseEntity<?> widget() {
        return asset("widget.js");
    }

    @GetMapping("/public/v1/assets/{name}")
    ResponseEntity<?> assets(@PathVariable String name) {
        return asset(name);
    }

    /** The standalone page: never framed. */
    @GetMapping("/b/{slug}")
    ResponseEntity<?> page(@PathVariable String slug) {
        return html(load(slug), "'none'");
    }

    /** The widget iframe: framed only by the clinic's own allowed origins (none listed = nobody). */
    @GetMapping("/public/v1/sites/{slug}/embed")
    ResponseEntity<?> embed(@PathVariable String slug) {
        var s = load(slug);
        return html(s, s == null || s.allowedOrigins().isEmpty() ? "'none'" : String.join(" ", s.allowedOrigins()));
    }

    // ---- OTP and session (never cached) ----

    @PostMapping("/public/v1/auth/otp/request")
    ResponseEntity<?> otpRequest(@RequestBody OtpRequest r, HttpServletRequest http) {
        var s = load(r.siteSlug());
        if (s == null) return problem(404, "NOT_FOUND");
        String digits = r.phone() == null ? "" : r.phone().replaceAll("[^0-9]", "");
        if (digits.length() < 8 || digits.length() > 15) return problem(400, "INVALID_PHONE");
        String ph = sha(digits);
        var ip = limiter.otpIp(sha(http.getRemoteAddr()).substring(0, 16));
        var phone = limiter.otpPhone(s.tenantId(), ph);
        if (ip != RateLimiter.Decision.ALLOW || phone != RateLimiter.Decision.ALLOW) {
            return ResponseEntity.status(429).header("Retry-After", "3600").header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(Map.of("status", 429, "code", "RATE_LIMITED"));
        }
        UUID id = UUID.randomUUID();
        String code = String.format("%06d", RNG.nextInt(1_000_000));
        tx.run(s.tenantId(), (jdbc, st) -> {
            jdbc.update("DELETE FROM otp_challenges WHERE created_at < now() - interval '1 day'"); // the purge for this table (shortcut: swept on use, not by edge_purge_expired)
            return jdbc.update("INSERT INTO otp_challenges (id, tenant_id, phone_hash, code_hash, expires_at) VALUES (?,?,?,?, now() + interval '10 minutes')",
                    id, s.tenantId(), ph, sha(id + ":" + code));
        });
        // The code goes out whether or not Core knows the number: the answer never says whether a record exists (no enumeration).
        comms.sendOtp(s.tenantId(), "+" + digits, code);
        return ResponseEntity.accepted().header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(Map.of("challengeId", id, "expiresInSeconds", 600));
    }

    @PostMapping("/public/v1/auth/otp/verify")
    ResponseEntity<?> otpVerify(@RequestBody OtpVerify r) {
        var s = load(r.siteSlug());
        if (s == null) return problem(404, "NOT_FOUND");
        UUID id = uuid(r.challengeId());
        String code = r.code() == null ? "" : r.code().trim();
        if (id == null) return problem(401, "INVALID_CODE");
        byte[] secret = new byte[32];
        RNG.nextBytes(secret);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        int outcome = tx.run(s.tenantId(), (jdbc, st) -> {
            var rows = jdbc.queryForList("SELECT code_hash, attempts FROM otp_challenges WHERE id = ? AND verified_at IS NULL AND expires_at > now() FOR UPDATE", id);
            if (rows.isEmpty()) return 401; // unknown, expired and already-used look the same
            if (((Number) rows.get(0).get("attempts")).intValue() >= MAX_ATTEMPTS) return 429;
            if (!MessageDigest.isEqual(((String) rows.get(0).get("code_hash")).getBytes(StandardCharsets.UTF_8), sha(id + ":" + code).getBytes(StandardCharsets.UTF_8))) {
                jdbc.update("UPDATE otp_challenges SET attempts = attempts + 1 WHERE id = ?", id);
                return 401;
            }
            jdbc.update("UPDATE otp_challenges SET verified_at = now(), session_hash = ?, session_expires_at = now() + interval '30 minutes' WHERE id = ?", sha(token), id);
            return 200;
        });
        if (outcome == 429) return ResponseEntity.status(429).header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(Map.of("status", 429, "code", "LOCKED"));
        if (outcome != 200) return problem(401, "INVALID_CODE");
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(Map.of("session", s.tenantId() + "." + id + "." + token, "expiresInSeconds", 1800));
    }

    // ---- booking (session required, never cached) ----

    @GetMapping("/public/v1/sites/{slug}/members")
    ResponseEntity<?> members(@PathVariable String slug, @RequestHeader(value = "Authorization", required = false) String auth) {
        var s = load(slug);
        if (s == null) return problem(404, "NOT_FOUND");
        String ph = session(auth, s);
        if (ph == null) return problem(401, "UNAUTHENTICATED");
        var list = core.household(s.tenantId(), ph).stream().map(m -> Map.of("patientRef", m.patientRef(), "firstName", m.firstName(), "relation", m.relation())).toList();
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(Map.of("members", list));
    }

    @PostMapping("/public/v1/bookings")
    ResponseEntity<?> book(@RequestBody BookRequest r, @RequestHeader(value = "Authorization", required = false) String auth,
                           @RequestHeader(value = "Idempotency-Key", required = false) String clientKey) {
        var s = load(r.siteSlug());
        if (s == null) return problem(404, "NOT_FOUND");
        String ph = session(auth, s);
        if (ph == null) return problem(401, "UNAUTHENTICATED");
        if (clientKey == null || clientKey.isBlank() || clientKey.length() > 64) return problem(400, "IDEMPOTENCY_KEY_REQUIRED");
        UUID doctor = uuid(r.doctorId());
        if (doctor == null || s.doctors().stream().noneMatch(d -> d.id().equals(doctor))) return problem(404, "NOT_FOUND");
        Instant slot;
        try {
            slot = Instant.parse(r.slotStart());
        } catch (RuntimeException e) {
            return problem(400, "INVALID_SLOT");
        }
        var household = core.household(s.tenantId(), ph);
        if (household.isEmpty()) return problem(409, "NOT_REGISTERED"); // gap: registering a new patient on the page is not built (report)
        CoreClient.Member who;
        if (r.forPatientRef() != null) {
            who = household.stream().filter(m -> m.patientRef().equals(r.forPatientRef())).findFirst().orElse(null);
            if (who == null) return problem(404, "NOT_FOUND");
        } else if (household.size() == 1) {
            who = household.get(0);
        } else {
            return problem(400, "PATIENT_REQUIRED");
        }
        String key = UUID.nameUUIDFromBytes((s.tenantId() + "|" + ph + "|" + clientKey).getBytes(StandardCharsets.UTF_8)).toString();
        try {
            var b = core.book(s.tenantId(), key, who.patientRef(), doctor, slot, "widget".equals(r.via()) ? "widget" : "web");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", b.status());
            out.put("slaDueAt", b.slaDueAt());
            if (b.deposit() != null) out.put("deposit", Map.of("url", b.deposit().url(), "amountMinor", b.deposit().amountMinor(), "currency", b.deposit().currency()));
            return ResponseEntity.status(201).header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(out);
        } catch (CoreClient.SlotTaken e) {
            return problem(409, "SLOT_TAKEN");
        }
    }

    @ExceptionHandler({Http.UpstreamDown.class, Http.UpstreamStatusException.class})
    ResponseEntity<?> upstream(RuntimeException e) {
        log.warn("branded site upstream failed: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name only, never the message (it may carry a response body)
        return problem(503, "UNAVAILABLE");
    }

    // ---- helpers ----

    private CoreClient.Site load(String slug) {
        return slug == null || !SLUG.matcher(slug).matches() ? null : core.site(slug);
    }

    /** The phone hash of a live session for THIS page's clinic, or null. */
    private String session(String auth, CoreClient.Site s) {
        if (auth == null || !auth.startsWith("Bearer ")) return null;
        String[] p = auth.substring(7).split("\\.");
        if (p.length != 3 || !s.tenantId().toString().equals(p[0])) return null;
        UUID id = uuid(p[1]);
        if (id == null) return null;
        return tx.run(s.tenantId(), (jdbc, st) -> jdbc.queryForList("SELECT phone_hash FROM otp_challenges WHERE id = ? AND session_hash = ? AND verified_at IS NOT NULL AND session_expires_at > now()",
                String.class, id, sha(p[2])).stream().findFirst().orElse(null));
    }

    private static ResponseEntity<?> html(CoreClient.Site s, String frameAncestors) {
        if (s == null) return problem(404, "NOT_FOUND");
        return resource("page.html", "text/html;charset=utf-8", "public, max-age=60", frameAncestors);
    }

    private static ResponseEntity<?> asset(String name) {
        if (!ASSETS.contains(name)) return problem(404, "NOT_FOUND");
        return resource(name, name.endsWith(".js") ? "text/javascript;charset=utf-8" : "text/css;charset=utf-8", "public, max-age=300", null);
    }

    private static ResponseEntity<?> resource(String name, String type, String cache, String frameAncestors) {
        try {
            var b = ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, type).header(HttpHeaders.CACHE_CONTROL, cache).header("X-Content-Type-Options", "nosniff");
            if (frameAncestors != null) {
                b.header("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src https: data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors " + frameAncestors);
                b.header("Referrer-Policy", "no-referrer");
            }
            return b.body(new ClassPathResource("public/" + name).getContentAsByteArray());
        } catch (IOException e) {
            return problem(404, "NOT_FOUND");
        }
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
