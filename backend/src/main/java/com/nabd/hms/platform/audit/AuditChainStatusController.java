package com.nabd.hms.platform.audit;

import com.nabd.hms.common.AuditChainSealer;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** PLT-038: state of the platform audit chain (tenant_id NULL). Read-only, same authority as the platform audit log; carries
 * only row ids and counts, never row content. A broken chain or deleted trailing rows reads {@code intact=false}. */
@RestController
@RequestMapping("/v1/platform/audit-chain")
@PreAuthorize("hasAuthority('audit_compliance:view')")
public class AuditChainStatusController {

    /** tipId: newest platform chain row id (null when the chain is empty). checkpointId: newest signed checkpoint the tip is
     * compared with (null before the first nightly run). firstBadId: first row that fails its hash, or null. truncated: the tip
     * is behind the signed checkpoint, i.e. trailing rows were deleted. verifyRuns/verifyFailures/truncations: counts since this
     * instance started (nightly job; failures cover every tenant chain plus the platform chain). */
    @Schema(name = "PlatformAuditChainStatus")
    public record Status(boolean intact, Long firstBadId, boolean truncated, Long tipId, Long checkpointId,
                         long verifyRuns, long verifyFailures, long truncations) {
    }

    private final AuditChainSealer sealer;
    private final MeterRegistry meters;

    AuditChainStatusController(AuditChainSealer sealer, MeterRegistry meters) {
        this.sealer = sealer;
        this.meters = meters;
    }

    @GetMapping("/status")
    public Status status() {
        var c = sealer.platformStatus();
        return new Status(c.intact(), c.firstBadId(), c.truncated(), c.tipId(), c.checkpointId(),
                count("audit.chain.verify.runs"), count("audit.chain.verify.failures"), count("audit.chain.truncations"));
    }

    private long count(String name) {
        var c = meters.find(name).counter();
        return c == null ? 0 : (long) c.count();
    }
}
