package com.nabd.control.router;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * PLT-063 / ADR-09: finds which regional cell holds a staff identifier. Only an HMAC of the normalised identifier is stored,
 * keyed per region, so the table cannot be reversed to an email or phone and cannot be correlated across regions.
 */
@Service
public class LoginRouter {

    public record Region(String code, String host) {
    }

    /** regionCode and regionHost are null when the identifier is not known; the regions list is the same either way. */
    public record Resolution(String regionCode, String regionHost, List<Region> regions) {
    }

    private final JdbcTemplate jdbc;
    private final Map<String, String> peppers = new TreeMap<>();
    private final Map<String, String> hosts = new TreeMap<>();

    public LoginRouter(JdbcTemplate jdbc, LoginRouterProperties props) {
        this.jdbc = jdbc;
        // a region whose env var is present but blank is left out (it cannot be HMACed or followed) instead of failing every resolve
        props.peppers().forEach((k, v) -> { if (v != null && !v.isBlank()) peppers.put(k.toUpperCase(Locale.ROOT), v); });
        props.hosts().forEach((k, v) -> { if (v != null && !v.isBlank()) hosts.put(k.toUpperCase(Locale.ROOT), v); });
    }

    /** Email: trimmed and lower-cased. Mobile: digits with an optional leading plus. Null when nothing usable is left. */
    static String normalise(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 254) return null;
        if (s.contains("@")) return s.toLowerCase(Locale.ROOT);
        String digits = s.replaceAll("[^0-9]", "");
        return digits.isEmpty() ? null : (s.startsWith("+") ? "+" : "") + digits;
    }

    static byte[] hmac(String pepper, String normalised) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(normalised.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<Region> regions() {
        List<Region> out = new ArrayList<>();
        hosts.forEach((code, host) -> out.add(new Region(code, host)));
        return out;
    }

    /** Same work for a known and an unknown identifier: one HMAC per region, one indexed query. Null identifier is not resolvable. */
    public Resolution resolve(String identifier) {
        String n = normalise(identifier);
        if (n == null || peppers.isEmpty()) return new Resolution(null, null, regions());
        byte[][] keys = peppers.values().stream().map(p -> hmac(p, n)).toArray(byte[][]::new);
        String region = jdbc.query(con -> {
            var ps = con.prepareStatement("SELECT region FROM login_routes WHERE identifier_hmac = ANY (?) ORDER BY updated_at DESC LIMIT 1");
            ps.setArray(1, con.createArrayOf("bytea", keys));
            return ps;
        }, rs -> rs.next() ? rs.getString(1) : null);
        // a route to a region that has no public host cannot be followed: answer as unknown
        String host = region == null ? null : hosts.get(region);
        return host == null ? new Resolution(null, null, regions()) : new Resolution(region, host, regions());
    }

    /** Records (or moves) the route for an identifier. False when the identifier is unusable or the region has no pepper. */
    public boolean register(String identifier, String region) {
        String n = normalise(identifier);
        String r = region == null ? "" : region.toUpperCase(Locale.ROOT);
        String pepper = peppers.get(r);
        if (n == null || pepper == null) return false;
        jdbc.update("INSERT INTO login_routes (identifier_hmac, region, cell) VALUES (?, ?, ?) ON CONFLICT (identifier_hmac) "
                + "DO UPDATE SET region = excluded.region, cell = excluded.cell, updated_at = now()", hmac(pepper, n), r, r.toLowerCase(Locale.ROOT));
        return true;
    }
}
