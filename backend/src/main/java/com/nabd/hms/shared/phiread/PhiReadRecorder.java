package com.nabd.hms.shared.phiread;

import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.RequestCorrelationFilter;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.MDC;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * PLT-039: writes captured reads to phi_read_log on one background thread, so the request never waits on the insert,
 * then applies the read-volume rule (distinct patients per actor in the last hour, list views excluded). A full queue
 * runs the write on the caller instead of dropping it.
 */
@Component
public class PhiReadRecorder {

    public static final String VOLUME_ALERT_EVENT = "shared.phi_read.volume_alert.v1";
    static final int WINDOW_MINUTES = 60;

    /** One request's read. patientIds empty means "resolve from queueEntryLookup". No clinical content, identifiers only. */
    record Read(UUID tenantId, UUID actorId, UUID sessionId, boolean clinician, UUID breakGlassGrantId, String purpose,
                String resourceType, UUID resourceId, String endpoint, String ip, String requestId, List<UUID> patientIds,
                UUID queueEntryLookup, boolean list, long readAtMillis, String policyVersion, String decision,
                List<String> policyIds) {
    }

    private static final Logger log = LoggerFactory.getLogger(PhiReadRecorder.class);

    private final PhiReadRepository repo;
    private final TenantContext tenantContext;
    private final EventPublisher events;
    private final TransactionTemplate tx;
    private final int nonClinicianLimit;
    private final int clinicianLimit;
    private final Counter failures;
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(10_000),
            r -> {
                Thread t = new Thread(r, "phi-read-writer");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.CallerRunsPolicy());

    PhiReadRecorder(PhiReadRepository repo, TenantContext tenantContext, EventPublisher events, PlatformTransactionManager txManager,
                    MeterRegistry meters,
                    @Value("${app.phi-read.volume-limit.non-clinician:60}") int nonClinicianLimit,
                    @Value("${app.phi-read.volume-limit.clinician:150}") int clinicianLimit) {
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.events = events;
        this.tx = new TransactionTemplate(txManager);
        this.nonClinicianLimit = nonClinicianLimit;
        this.clinicianLimit = clinicianLimit;
        this.failures = Counter.builder("nabd.phi_read.write_failures").register(meters);
    }

    void submit(Read read) {
        writer.execute(() -> write(read));
    }

    /**
     * IDC-027 AC3: a read the policy engine denied. The request fails (404/403), so no response advice runs: the PEP calls this
     * instead. Identifiers only; written off the request path like a permit. Called with the request's caller, not a token.
     */
    public void recordDeny(UUID tenantId, UUID actorId, UUID breakGlassGrantId, UUID patientId, String resourceType, String bundleVersion,
                           List<String> policyIds) {
        jakarta.servlet.http.HttpServletRequest http = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes a ? a.getRequest() : null;
        String endpoint = http == null ? null : (String) http.getAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        submit(new Read(tenantId, actorId, null, false, breakGlassGrantId, breakGlassGrantId != null ? "break_glass" : "treatment", resourceType, null, endpoint,
                http == null ? null : com.nabd.hms.common.RequestMeta.clientIp(http),
                org.slf4j.MDC.get(com.nabd.hms.common.RequestCorrelationFilter.MDC_KEY), List.of(patientId), null, false,
                System.currentTimeMillis(), bundleVersion, "deny", policyIds));
    }

    /**
     * PLT-039: for a read whose patient the controller or service knows but the response body does not carry (a PDF, a sheet, a consent state).
     * Same row as an annotated read; staff sessions only; call after the read is authorised and found. Identifiers only.
     */
    public void recordRead(UUID patientId, String resourceType, UUID resourceId) {
        recordRead(patientId == null ? List.of() : List.of(patientId), resourceType, resourceId);
    }

    /** One submitted Read for several patients (an export), so the queue and the volume query run once. */
    public void recordRead(List<UUID> patientIds, String resourceType, UUID resourceId) {
        if (patientIds.isEmpty() || !(SecurityContextHolder.getContext().getAuthentication() instanceof Authentication a) || !(a.getPrincipal() instanceof Jwt jwt)
                || jwt.getClaimAsString("tenantId") == null
                || !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
            return;
        }
        HttpServletRequest http = attrs.getRequest();
        UUID bg = uuidOrNull(jwt.getClaimAsString("bg"));
        List<String> perms = jwt.getClaimAsStringList("permissions");
        PhiReadDecisions.Noted decided = PhiReadDecisions.of(http);
        submit(new Read(UUID.fromString(jwt.getClaimAsString("tenantId")), uuidOrNull(jwt.getSubject()), uuidOrNull(jwt.getClaimAsString("sid")),
                perms != null && perms.contains("clinical:edit"), bg, bg != null ? "break_glass" : "treatment", resourceType, resourceId,
                (String) http.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE), RequestMeta.clientIp(http),
                MDC.get(RequestCorrelationFilter.MDC_KEY), List.copyOf(patientIds), null, resourceType.endsWith("_list"), System.currentTimeMillis(),
                decided == null ? null : decided.version(), decided == null ? null : "permit", PhiReadDecisions.ids(decided)));
    }

    /** PLT-039: a signed-URL read has no session (the signature is the credential), so the row's actor is the system, no actor id. */
    public void recordSignedUrlRead(UUID tenantId, UUID patientId, String resourceType, UUID resourceId, String ip) {
        submit(new Read(tenantId, null, null, false, null, "treatment", resourceType, resourceId, null, ip, null, List.of(patientId), null, false,
                System.currentTimeMillis(), null, null, null));
    }

    private static UUID uuidOrNull(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** PLT-041: another write (a secure-link open) on the same background thread, with the same full-queue rule. */
    void submitTask(Runnable task) {
        writer.execute(task);
    }

    void write(Read r) {
        try {
            tx.executeWithoutResult(s -> {
                tenantContext.set(r.tenantId());
                List<UUID> patients = r.patientIds().isEmpty() && r.queueEntryLookup() != null
                        ? repo.queueEntryPatient(r.tenantId(), r.queueEntryLookup()) : r.patientIds();
                if (patients.isEmpty()) {
                    return;
                }
                repo.insert(r, patients);
                if (!r.list() && r.actorId() != null) { // RC3-D1: list views are logged but do not count toward the volume alert
                    int distinct = repo.distinctPatientsLastHour(r.tenantId(), r.actorId());
                    if (distinct > (r.clinician() ? clinicianLimit : nonClinicianLimit)
                            && repo.insertAlert(r.tenantId(), r.actorId(), distinct, WINDOW_MINUTES)) {
                        events.publish(r.tenantId(), VOLUME_ALERT_EVENT, Map.of("tenantId", r.tenantId(), "actorId", r.actorId(),
                                "distinctPatients", distinct, "windowMinutes", WINDOW_MINUTES));
                    }
                }
            });
        } catch (RuntimeException e) {
            failures.increment(); // identifiers only in the message below; never the row content
            log.error("phi read log write failed (tenant {}, resource {}): {}", r.tenantId(), r.resourceType(), e.toString());
        }
    }

    /** Tests and shutdown: true once everything submitted so far is written. */
    public boolean awaitIdle(long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (writer.getCompletedTaskCount() < writer.getTaskCount()) {
            if (System.currentTimeMillis() > end) {
                return false;
            }
            Thread.sleep(10);
        }
        return true;
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        writer.shutdown();
        writer.awaitTermination(5, TimeUnit.SECONDS);
    }
}
