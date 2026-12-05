package com.nabd.hms.exchange;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.exchange.api.RxNetwork;
import com.nabd.hms.exchange.dto.RxClaimDtos;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.rxsign.RxQr;
import com.nabd.hms.shared.rxsign.RxSigningKeys;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * PHL-034. The claim is decided inside exchange_rx_claim under a row lock on the manifest, so a double dispense is impossible whatever the
 * callers do; this class checks the QR signature first (422), maps the answer to the contract's statuses and audits the claimant's side
 * (the issuer's side is the rx-claim-audit consumer of the event the function writes). Nothing here reads another tenant's tables.
 */
@Service
@Transactional
public class RxNetworkService implements RxNetwork {

    private final RxNetworkRepository repo;
    private final RxSigningKeys keys;
    private final TenantContext tenant;
    private final AuditService audit;
    private final ActorDirectory actors;

    RxNetworkService(RxNetworkRepository repo, RxSigningKeys keys, TenantContext tenant, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.keys = keys;
        this.tenant = tenant;
        this.audit = audit;
        this.actors = actors;
    }

    @Override
    public void publish(UUID rxId, String prescriberName, String prescriberRegNo, Instant signedAt, Instant validUntil, List<Line> lines) {
        repo.publish(rxId, prescriberName, prescriberRegNo, signedAt, validUntil, lines);
    }

    @Override
    public void revoke(UUID rxId) {
        repo.revoke(rxId);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Manifest> lookup(UUID rxId) {
        return repo.lookup(rxId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Claim> claimsFor(UUID rxId) {
        return repo.claimsFor(rxId);
    }

    public RxClaimDtos.Created claim(UUID staffId, String ip, String idempotencyKey, RxClaimDtos.ClaimRequest req) {
        UUID t = tenant.current();
        RxQr.Parsed parsed = RxQr.decode(req.signature(), keys).filter(RxQr.Parsed::signatureValid)
                .filter(p -> p.claims().prescriptionId().equals(req.rxId()) && p.claims().tenantId().equals(req.issuerTenantRef()))
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "signature-invalid", "Prescription signature invalid",
                        "The QR does not match this prescription and issuer. Treat it as a paper prescription."));
        List<Map<String, Object>> lines = new ArrayList<>();
        for (RxClaimDtos.ClaimLine l : req.lines()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lineRef", l.lineRef());
            m.put("qty", l.qty());
            lines.add(m);
        }
        JsonNode r = repo.claim(req.rxId(), idempotencyKey, lines);
        String result = r.path("result").asString();
        switch (result) {
            case "ok", "replay" -> {
            }
            case "not_found", "own_tenant" -> throw ApiException.notFound();
            case "cross_region" -> throw new ApiException(HttpStatus.FORBIDDEN, "cross-region", "Issued in another region",
                    "This prescription was issued in another region and cannot be dispensed through Nabd. Treat it as a paper prescription.");
            case "already_dispensed" -> throw new ApiException(HttpStatus.CONFLICT, "already-dispensed", "Already dispensed",
                    "This prescription has already been dispensed.");
            case "exceeds_remaining" -> throw new ApiException(HttpStatus.CONFLICT, "exceeds-remaining", "More than remains",
                    "A line asks for more than is left to dispense.");
            case "revoked" -> throw new ApiException(HttpStatus.CONFLICT, "prescription-revoked", "Prescription revoked",
                    "The prescriber withdrew this prescription.");
            case "expired" -> throw new ApiException(HttpStatus.CONFLICT, "prescription-expired", "Prescription expired",
                    "This prescription is past its validity.");
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "unknown-line", "Unknown line",
                    "A line is not on this prescription, is repeated, or has no quantity.");
        }
        List<RxClaimDtos.Remaining> remaining = remaining(r.path("remaining"));
        if ("ok".equals(result)) {
            ActorDirectory.Actor a = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
            // ids and quantities only; the issuer's clinic is named by its tenant id, never a patient
            audit.record(t, "staff", staffId, a.name(), a.role(), ip, "exchange.rx_claimed", "network_rx", req.rxId(), null,
                    Map.of("issuerTenantId", req.issuerTenantRef().toString(), "rxId", req.rxId().toString(), "claimedLines", lines.size()));
        }
        return new RxClaimDtos.Created(remaining);
    }

    /** 404 when the Rx is unknown here (or this tenant's own), 403 cross-region. */
    @Transactional(readOnly = true)
    public RxClaimDtos.Status status(UUID rxId) {
        Manifest m = repo.lookup(rxId).orElseThrow(ApiException::notFound);
        if (m.crossRegion()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "cross-region", "Issued in another region",
                    "This prescription was issued in another region. Treat it as a paper prescription.");
        }
        return new RxClaimDtos.Status(m.lines().stream().map(l -> new RxClaimDtos.Remaining(l.lineRef(), l.remaining())).toList());
    }

    private static List<RxClaimDtos.Remaining> remaining(JsonNode n) {
        List<RxClaimDtos.Remaining> out = new ArrayList<>();
        for (JsonNode x : n) {
            out.add(new RxClaimDtos.Remaining(x.path("lineRef").asString(), new BigDecimal(x.path("remaining").asString())));
        }
        return out;
    }
}
