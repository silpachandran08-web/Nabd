package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabOrderRepository.OrderRow;
import com.nabd.hms.lab.LabReportRepository.Line;
import com.nabd.hms.lab.LabReportRepository.Report;
import com.nabd.hms.patient.api.PatientDemographics;
import com.nabd.hms.patient.api.PatientDemographics.Demographics;
import com.nabd.hms.patient.api.SecureDocumentLinks;
import com.nabd.hms.shared.FileStore;
import com.nabd.hms.shared.notify.NotificationPort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * PHL-049: a validated lab order becomes a report (PDF with ranges, flags, method, sample times, the validator and a verify QR).
 * It always reaches the ordering doctor's results inbox. It reaches the patient (an IDC-015 secure link, messaged through the
 * consent gate) when: every test of the order is opted in to auto-release and none is sensitive; or the doctor (or a lab:release
 * holder) releases it; or the tenant's N-hour timer passes (lab_settings.auto_release_hours). A sensitive test (the flag, or HIV by
 * name) is never released by auto-release or the timer. An amended result makes the next version: the old one is superseded and its
 * links end; if the patient had the old one, the new one goes to them at once (unless it is sensitive). A messaging problem never
 * rolls back the validation: the release runs in a savepoint and the report simply stays withheld.
 */
@Service
@Transactional
public class LabReportService {

    /** Backstop for a catalogue that forgot the flag: an HIV test is sensitive whatever lab_tests.sensitive says. */
    private static final Pattern HIV = Pattern.compile("(?i)hiv");
    private static final DateTimeFormatter DAY_TIME = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH);
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Pdf(byte[] bytes, String sha256) {
    }

    private final LabReportRepository repo;
    private final LabOrderRepository orders;
    private final PatientDemographics patients;
    private final ActorDirectory actors;
    private final FileStore files;
    private final SecureDocumentLinks links;
    private final NotificationPort notifications;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final LabReferralService referrals;
    private final TransactionTemplate nested;
    private final String verifyBase;

    LabReportService(LabReportRepository repo, LabOrderRepository orders, PatientDemographics patients, ActorDirectory actors, FileStore files,
                     SecureDocumentLinks links, NotificationPort notifications, TenantContext tenantContext, ClinicClock clock, AuditService audit,
                     EventPublisher events, LabReferralService referrals, PlatformTransactionManager txm, @Value("${app.patient-web-base-url:http://localhost:3810}") String patientWebBase) {
        this.repo = repo;
        this.orders = orders;
        this.patients = patients;
        this.actors = actors;
        this.files = files;
        this.links = links;
        this.notifications = notifications;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.referrals = referrals;
        this.nested = new TransactionTemplate(txm);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.verifyBase = patientWebBase.replaceAll("/+$", "") + "/lab/verify/";
    }

    // ------------------------------------------------------------------ made by validation and amendment

    /** Called by LabValidationService in its transaction once the order is released (or after an amendment), with the order locked. */
    public void onOrderReleased(UUID staffId, String ip, UUID orderId) {
        try { // a report problem (PDF, storage) must not undo a validation: savepoint, log, move on
            nested.executeWithoutResult(st -> generate(staffId, ip, orderId));
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(LabReportService.class).error("PHL-049 report for order {} not made", orderId, e);
        }
    }

    private void generate(UUID staffId, String ip, UUID orderId) {
        UUID tenantId = tenantContext.current();
        OrderRow order = orders.find(tenantId, orderId, false).orElseThrow(() -> ApiException.notFound("Order not found."));
        Demographics p = patients.find(order.patientId()).orElseThrow(() -> ApiException.notFound("Patient not found."));
        String sex = p.gender() == null || p.gender().isBlank() ? "any" : p.gender().substring(0, 1).toUpperCase(Locale.ROOT);
        int ageDays = p.dob() == null ? 0 : (int) ChronoUnit.DAYS.between(p.dob(), clock.today(tenantId));
        List<Line> lines = repo.lines(tenantId, orderId, sex, Math.max(0, ageDays));
        if (lines.isEmpty()) return;

        Report prior = repo.latest(tenantId, orderId).orElse(null);
        int version = prior == null ? 1 : prior.version() + 1;
        boolean sensitive = lines.stream().anyMatch(LabReportService::sensitive);
        boolean allAuto = lines.stream().allMatch(l -> l.autoRelease() && !sensitive(l));
        boolean critical = lines.stream().anyMatch(l -> Set.of("C", "HH", "LL").contains(l.flag()));
        String verifyCode = HexFormat.of().formatHex(randomBytes());
        byte[] bytes = LabPdf.render(LabPdf.A4, sheet(tenantId, order, p, lines, version, verifyCode), null, verifyBase + verifyCode);
        String sha = sha256(bytes);
        UUID fileId = files.storeGenerated(staffId, "lab_report", "application/pdf", bytes, order.patientId(), null);
        Integer hours = repo.autoReleaseHours(tenantId);
        Instant dueAt = sensitive || hours == null ? null : clock.now().plus(Duration.ofHours(hours));
        boolean patientHadIt = prior != null && "released".equals(prior.status());
        if (prior != null && !"superseded".equals(prior.status())) {
            repo.supersede(tenantId, prior.id());
            links.expireForFile(prior.fileId());
            referrals.revokeForOrder(tenantId, orderId);
            record(tenantId, staffId, ip, "lab.report_superseded", prior.id(), Map.of("status", prior.status()), Map.of("status", "superseded", "byVersion", version));
        }
        UUID id = repo.insert(tenantId, orderId, order.patientId(), version, sensitive, critical, fileId, sha, verifyCode, dueAt, staffId);
        record(tenantId, staffId, ip, "lab.report_created", id, Map.of(), Map.of("orderId", orderId, "version", version, "sensitive", sensitive,
                "pdfSha256", sha, "withheldFromPatient", !(allAuto || patientHadIt) || sensitive));
        if (!sensitive && (allAuto || patientHadIt)) {
            release(tenantId, repo.find(tenantId, id, true).orElseThrow(), staffId, ip, patientHadIt ? "amended" : "auto");
        }
    }

    // ------------------------------------------------------------------ release, timer, inbox

    public record Released(String status, String notice, String error) {
    }

    /** The ordering doctor, or a lab:release holder, sends a withheld report to the patient. 409 when it is not withheld any more. */
    public Released release(UUID staffId, boolean canRelease, String ip, UUID reportId) {
        UUID tenantId = tenantContext.current();
        Report r = repo.find(tenantId, reportId, true).orElseThrow(() -> ApiException.notFound("Report not found."));
        boolean ordering = staffId.equals(r.orderingDoctorId());
        if (!ordering && !canRelease) throw ApiException.notFound("Report not found.");
        if (!"withheld".equals(r.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "report-not-withheld", "Report not withheld",
                    "superseded".equals(r.status()) ? "A newer version of this report exists." : "This report is already with the patient.");
        }
        release(tenantId, r, staffId, ip, ordering ? "doctor" : "lab");
        Report after = repo.find(tenantId, reportId, false).orElseThrow();
        return new Released(after.status(), after.patientNotice(), "failed".equals(after.patientNotice()) ? "The patient could not be messaged." : null);
    }

    /** The N-hour timer, one tenant (the caller binds it): withheld, non-sensitive reports past due_at go to the patient. Returns how many. */
    public int releaseDue() {
        UUID tenantId = tenantContext.current();
        int n = 0;
        for (UUID id : repo.dueIds(tenantId, clock.now())) {
            Report r = repo.find(tenantId, id, true).orElse(null);
            if (r == null || !"withheld".equals(r.status()) || r.sensitive()) continue;
            if (release(tenantId, r, r.createdBy(), null, "timer")) n++;
        }
        return n;
    }

    /** true when the report is now with the patient. A failed attempt (no processing consent, no template) leaves it withheld. */
    private boolean release(UUID tenantId, Report r, UUID staffId, String ip, String mode) {
        if (r.sensitive() && ("auto".equals(mode) || "timer".equals(mode) || "amended".equals(mode))) { // belt and braces: never for HIV
            throw new IllegalStateException("a sensitive report is released by a person only");
        }
        try {
            Object[] out = nested.execute(st -> {
                SecureDocumentLinks.Issued issued = links.issueForFile(staffId, ip, r.fileId(), r.patientId(), null);
                // "failed" = the request was blocked (no messaging consent) or cancelled
                return new Object[]{issued.linkId(), "failed".equals(notifications.sendState("secure_link", issued.linkId())) ? "blocked" : "sent"};
            });
            repo.markReleased(tenantId, r.id(), mode, staffId, (UUID) out[0], (String) out[1]);
            record(tenantId, staffId, ip, "lab.report_released", r.id(), Map.of("status", "withheld"),
                    Map.of("status", "released", "mode", mode, "notice", out[1], "version", r.version()));
            events.publish(tenantId, DomainEventType.LAB_REPORT_RELEASED, r.id(), Map.of("orderId", r.orderId().toString(), "reportId", r.id().toString(),
                    "reportVersion", r.version(), "mode", mode, "notice", out[1]));
            shareWithReferrer(tenantId, r, staffId, ip);
            return true;
        } catch (RuntimeException e) {
            String why = e instanceof ApiException a ? a.getMessage() : e.getClass().getSimpleName();
            repo.markFailed(tenantId, r.id(), why == null ? "release failed" : why);
            record(tenantId, staffId, ip, "lab.report_release_failed", r.id(), Map.of(), Map.of("mode", mode, "reason", why == null ? "release failed" : why));
            return false;
        }
    }

    /** PHL-058: the referring doctor's link, in its own savepoint so a problem here never undoes the patient's release. */
    private void shareWithReferrer(UUID tenantId, Report r, UUID staffId, String ip) {
        try {
            nested.executeWithoutResult(st -> referrals.shareOnRelease(tenantId, r, staffId, ip));
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(LabReportService.class).warn("PHL-058 referrer share for report {} not made", r.id(), e);
        }
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "LabReportItem")
    public record Item(UUID id, UUID orderId, UUID patientId, String patientName, int version, boolean updated, String status, boolean sensitive,
                       boolean critical, Instant createdAt, Instant releasedAt, String releaseMode, String patientNotice, Instant dueAt,
                       boolean acknowledged) {
    }

    public record Inbox(List<Item> items, int unread) {
    }

    @Transactional(readOnly = true)
    public Inbox inbox(UUID doctorId, boolean unreadOnly) {
        UUID tenantId = tenantContext.current();
        return new Inbox(repo.inbox(tenantId, doctorId, unreadOnly, 100).stream().map(this::item).toList(), repo.unread(tenantId, doctorId));
    }

    @Transactional(readOnly = true)
    public List<Item> withheld() {
        return repo.withheld(tenantContext.current(), 100).stream().map(this::item).toList();
    }

    /** The ordering doctor marks a report as seen. Idempotent. */
    public void acknowledge(UUID staffId, String ip, UUID reportId) {
        UUID tenantId = tenantContext.current();
        Report r = repo.find(tenantId, reportId, true).orElseThrow(() -> ApiException.notFound("Report not found."));
        if (!staffId.equals(r.orderingDoctorId())) throw ApiException.notFound("Report not found.");
        if (repo.acknowledge(tenantId, reportId, staffId)) {
            record(tenantId, staffId, ip, "lab.report_acknowledged", reportId, Map.of(), Map.of("version", r.version()));
        }
    }

    /** The stored PDF, re-checked against the hash recorded when it was made. Only the ordering doctor or a lab:release holder. */
    @Transactional(readOnly = true)
    public Pdf pdf(UUID staffId, boolean canRelease, UUID reportId) {
        UUID tenantId = tenantContext.current();
        Report r = repo.find(tenantId, reportId, false).orElseThrow(() -> ApiException.notFound("Report not found."));
        if (!staffId.equals(r.orderingDoctorId()) && !canRelease) throw ApiException.notFound("Report not found.");
        byte[] bytes = files.content(r.fileId()).orElseThrow(() -> integrity("The stored report PDF is missing from storage."));
        if (!sha256(bytes).equals(r.pdfSha256())) throw integrity("The stored report PDF no longer matches the hash recorded when it was made.");
        return new Pdf(bytes, r.pdfSha256());
    }

    // ------------------------------------------------------------------ public verify (the QR on the PDF)

    /** What a stranger who scans the QR learns: the report is ours, which version, whether a newer one replaced it. No patient, no values. */
    public record Verification(String clinicName, int version, boolean superseded, int latestVersion, Instant issuedAt, String pdfSha256) {
    }

    /** Tenant-less first step of the public verify; null for an unknown code. */
    public UUID verifyTenant(String code) {
        return repo.verifyTenant(code);
    }

    /** Second step, with the tenant bound by the caller. */
    @Transactional(readOnly = true)
    public Optional<Verification> verify(String code) {
        UUID tenantId = tenantContext.current();
        return repo.byVerifyCode(tenantId, code).map(m -> new Verification(orders.clinicName(tenantId), ((Number) m.get("version")).intValue(),
                "superseded".equals(m.get("status")), ((Number) m.get("latest")).intValue(), ((java.sql.Timestamp) m.get("created_at")).toInstant(),
                (String) m.get("pdf_sha256")));
    }

    // ------------------------------------------------------------------ catalogue and tenant settings

    /** A test's release policy. A sensitive test cannot be opted in to auto-release (400). */
    public void setReleasePolicy(UUID staffId, String ip, UUID testId, boolean sensitive, boolean autoRelease) {
        UUID tenantId = tenantContext.current();
        if (sensitive && autoRelease) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "A sensitive test is never auto-released.");
        }
        if (!repo.setReleasePolicy(tenantId, testId, sensitive, autoRelease)) throw ApiException.notFound("Lab test not found.");
        record(tenantId, staffId, ip, "lab.test_release_policy_changed", testId, Map.of(), Map.of("sensitive", sensitive, "autoRelease", autoRelease));
    }

    /** The hours a report waits for the doctor before it goes to the patient; null turns the timer off. Applies to reports made after. */
    public void setAutoReleaseHours(UUID staffId, String ip, Integer hours) {
        UUID tenantId = tenantContext.current();
        repo.setAutoReleaseHours(tenantId, hours);
        record(tenantId, staffId, ip, "lab.auto_release_hours_changed", tenantId, Map.of(), hours == null ? Map.of() : Map.of("hours", hours));
    }

    @Transactional(readOnly = true)
    public Integer autoReleaseHours() {
        return repo.autoReleaseHours(tenantContext.current());
    }

    // ------------------------------------------------------------------ the sheet

    private List<String> sheet(UUID tenantId, OrderRow order, Demographics p, List<Line> lines, int version, String verifyCode) {
        ZoneId zone = clock.zone(tenantId);
        List<String> out = new ArrayList<>();
        out.add(orders.clinicName(tenantId));
        out.add("LABORATORY REPORT   Ref " + verifyCode.substring(0, 8).toUpperCase(Locale.ROOT) + "   Version " + version
                + (version > 1 ? " (UPDATED REPORT: replaces version " + (version - 1) + ")" : ""));
        Integer years = p.dob() == null ? null : (int) ChronoUnit.YEARS.between(p.dob(), clock.today(tenantId));
        out.add("Patient: " + p.name() + "   MRN: " + p.mrn() + "   Age/Sex: " + (years == null ? "-" : years + " y") + " / " + (p.gender() == null ? "-" : p.gender()));
        if (order.orderingDoctorId() != null) {
            out.add("Ordered by: " + actors.findActor(tenantId, order.orderingDoctorId()).map(ActorDirectory.Actor::name).orElse("-"));
        }
        String sample = null;
        for (Line l : lines) {
            if (!l.accession().equals(sample)) {
                sample = l.accession();
                out.add("");
                out.add("Sample " + sample + ": collected " + at(l.collectedAt(), zone) + ", received " + at(l.receivedAt(), zone));
            }
            String value = l.value() != null ? l.value().stripTrailingZeros().toPlainString() : l.valueText();
            out.add("  " + l.name() + ": " + value + (l.unit() == null ? "" : " " + l.unit()) + "   " + flag(l.flag()) + "   Ref: " + range(l)
                    + (l.method() == null ? "" : "   Method: " + l.method())
                    + (l.performedAt() == null ? "" : "   Performed at " + l.performedAt())); // PHL-055
            if (l.comment() != null && !l.comment().isBlank()) out.add("    Note: " + l.comment());
        }
        out.add("");
        Instant reported = lines.stream().map(Line::releasedAt).filter(java.util.Objects::nonNull).max(Instant::compareTo).orElse(null);
        out.add("Reported: " + at(reported, zone));
        Set<UUID> validators = new LinkedHashSet<>();
        lines.forEach(l -> {
            if (l.validatedBy() != null) validators.add(l.validatedBy());
        });
        for (UUID v : validators) {
            String reg = repo.pathologistRegistration(tenantId, v).map(x -> " (Reg. no " + x + ")").orElse("");
            out.add("Validated and signed electronically by " + actors.findActor(tenantId, v).map(ActorDirectory.Actor::name).orElse("-") + reg);
        }
        out.add("Flags: H high, L low, HH/LL critical, A abnormal. Verify this report: " + verifyBase + verifyCode);
        return out;
    }

    private static String flag(String f) {
        return f == null || "N".equals(f) ? "Normal" : switch (f) {
            case "H" -> "HIGH";
            case "L" -> "LOW";
            case "HH" -> "CRITICAL HIGH";
            case "LL" -> "CRITICAL LOW";
            case "C" -> "CRITICAL";
            default -> "ABNORMAL";
        };
    }

    private static String range(Line l) {
        if (l.textRange() != null && !l.textRange().isBlank()) return l.textRange();
        if (l.low() != null && l.high() != null) return plain(l.low()) + " - " + plain(l.high());
        if (l.high() != null) return "< " + plain(l.high());
        if (l.low() != null) return "> " + plain(l.low());
        return "-";
    }

    private static String plain(BigDecimal d) {
        return d.stripTrailingZeros().toPlainString();
    }

    private static String at(Instant t, ZoneId zone) {
        return t == null ? "-" : DAY_TIME.format(t.atZone(zone));
    }

    private static boolean sensitive(Line l) {
        return l.sensitive() || HIV.matcher(l.code()).find() || HIV.matcher(l.name()).find();
    }

    private Item item(Report r) {
        String name = patients.find(r.patientId()).map(Demographics::name).orElse("-");
        return new Item(r.id(), r.orderId(), r.patientId(), name, r.version(), r.version() > 1, r.status(), r.sensitive(), r.critical(), r.createdAt(),
                r.releasedAt(), r.releaseMode(), r.patientNotice(), r.dueAt(), r.acknowledgedAt() != null);
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, UUID id, Map<String, Object> before, Map<String, Object> after) {
        if (staffId == null) {
            audit.record(tenantId, "system", null, "lab report timer", "system", ip, action, "lab_report", id, before, after);
            return;
        }
        String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, a[0], a[1], ip, action, "lab_report", id, before, after);
    }

    private static byte[] randomBytes() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return b;
    }

    private static ApiException integrity(String detail) {
        return new ApiException(HttpStatus.CONFLICT, "PDF_INTEGRITY_FAILED", "Report PDF failed its integrity check", detail);
    }

    private static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
