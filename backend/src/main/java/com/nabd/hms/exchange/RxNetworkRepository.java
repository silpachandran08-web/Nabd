package com.nabd.hms.exchange;

import com.nabd.hms.exchange.api.RxNetwork;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Only the V4940 definer functions: the app role has no privilege on the exchange tables. */
@Repository
class RxNetworkRepository {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    RxNetworkRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    void publish(UUID rxId, String prescriber, String regNo, Instant signedAt, Instant validUntil, List<RxNetwork.Line> lines) {
        List<java.util.Map<String, Object>> l = lines.stream().map(x -> {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("lineRef", x.lineRef());
            m.put("drug", x.drug());
            m.put("sig", x.sig());
            m.put("qty", x.qty());
            return m;
        }).toList();
        jdbc.queryForObject("SELECT exchange_rx_publish(?, ?, ?, ?, ?, ?::jsonb)::text", String.class, rxId, prescriber, regNo,
                Timestamp.from(signedAt), validUntil == null ? null : Timestamp.from(validUntil), json.writeValueAsString(l));
    }

    void revoke(UUID rxId) {
        jdbc.queryForObject("SELECT exchange_rx_revoke(?)::text", String.class, rxId);
    }

    Optional<RxNetwork.Manifest> lookup(UUID rxId) {
        return jdbc.query("SELECT * FROM exchange_rx_lookup(?)", (rs, i) -> {
            String lines = rs.getString("lines");
            List<RxNetwork.Remaining> out = null;
            if (lines != null) {
                out = new ArrayList<>();
                for (JsonNode n : json.readTree(lines)) {
                    out.add(new RxNetwork.Remaining(n.path("lineRef").asString(), n.path("drug").asString(null), n.path("sig").asString(null),
                            new BigDecimal(n.path("qty").asString()), new BigDecimal(n.path("remaining").asString())));
                }
            }
            Timestamp last = rs.getTimestamp("last_claim_at");
            Timestamp valid = rs.getTimestamp("valid_until");
            Timestamp revoked = rs.getTimestamp("revoked_at");
            return new RxNetwork.Manifest(rs.getObject("issuer_tenant_id", UUID.class), rs.getString("issuer_clinic_name"), rs.getString("prescriber_name"),
                    rs.getString("prescriber_reg_no"), rs.getTimestamp("signed_at").toInstant(), valid == null ? null : valid.toInstant(),
                    revoked == null ? null : revoked.toInstant(), lines == null, out, last == null ? null : last.toInstant(), rs.getString("last_claimant"));
        }, rxId).stream().findFirst();
    }

    /** The claim's JSON answer: result plus remaining per line. */
    JsonNode claim(UUID rxId, String key, List<java.util.Map<String, Object>> lines) {
        String r = jdbc.queryForObject("SELECT exchange_rx_claim(?, ?, ?::jsonb)::text", String.class, rxId, key, json.writeValueAsString(lines));
        return json.readTree(r);
    }

    List<RxNetwork.Claim> claimsFor(UUID rxId) {
        return jdbc.query("SELECT claimant_display_name, claimed_at FROM exchange_rx_claims_for_issuer(?)",
                (rs, i) -> new RxNetwork.Claim(rs.getString(1), rs.getTimestamp(2).toInstant()), rxId);
    }
}
