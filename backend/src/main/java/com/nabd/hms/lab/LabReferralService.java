package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.EmailSender;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabReferralDtos.ReferralReport;
import com.nabd.hms.lab.LabReferralDtos.ReferralRow;
import com.nabd.hms.lab.LabReferralDtos.Sharing;
import com.nabd.hms.lab.LabReferralDtos.SharingRequest;
import com.nabd.hms.lab.LabReferralRepository.Target;
import com.nabd.hms.lab.LabReportRepository.Report;
import com.nabd.hms.shared.FileStore;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * PHL-058: when a report is released to the patient and the patient said yes to sharing at registration (lab_orders.share_with_referrer)
 * and the lab switched sharing on for that referring doctor, the doctor gets a link to the report PDF: WhatsApp through the notification
 * port when the doctor has a phone and the clinic has the template, else email. The message carries the link only: no patient, no
 * value, no test. The link is a 256-bit token whose hash is stored; it ends after {@link #LINK_TTL}, or when a newer version of the
 * report replaces it; every open is counted. A sensitive report (HIV and the like) is never shared with a referrer. The sharing runs
 * in the release's transaction behind a savepoint (the caller), so a problem here never undoes the patient's release.
 * The referrals report is read straight from orders (the volumes are small and exact); a rollup table is a later optimisation.
 */
@Service
@Transactional
public class LabReferralService {

    static final Duration LINK_TTL = Duration.ofDays(7);
    private static final Logger log = LoggerFactory.getLogger(LabReferralService.class);
    private static final int MAX_DAYS = 366;

    private final LabReferralRepository repo;
    private final FileStore files;
    private final NotificationPort notifications;
    private final EmailSender email;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final String apiBase;

    LabReferralService(LabReferralRepository repo, FileStore files, NotificationPort notifications, EmailSender email, TenantContext tenantContext,
                       ClinicClock clock, AuditService audit, ActorDirectory actors, @Value("${app.api-base-url:http://localhost:8080}") String apiBase) {
        this.repo = repo;
        this.files = files;
        this.notifications = notifications;
        this.email = email;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.apiBase = apiBase.replaceAll("/+$", "");
    }

    // ------------------------------------------------------------------ sharing on release

    /** Called by LabReportService once the report is with the patient (inside a savepoint). Returns the channel used, or null when nothing was sent. */
    String shareOnRelease(UUID tenantId, Report r, UUID staffId, String ip) {
        Target t = repo.target(tenantId, r.orderId()).orElse(null);
        if (t == null || !t.shareReports()) return null; // no referrer, or the lab does not share with this doctor: nothing to say
        String skip = !t.consent() ? "patient_declined" : r.sensitive() ? "sensitive" : null;
        String phone = blank(t.phone());
        String mail = blank(t.email());
        String channel = phone != null && notifications.sendable(NotificationPurpose.LAB_REFERRER_REPORT, "en") ? "whatsapp" : mail != null ? "email" : null;
        if (skip == null && channel == null) skip = "no_contact";
        if (skip != null) {
            record(tenantId, staffId, ip, "lab.referrer_report_not_shared", r.id(), Map.of("reason", skip));
            return null;
        }
        String token = OpaqueTokens.generate();
        if (!repo.insertShare(tenantId, r.id(), r.orderId(), t.doctorId(), OpaqueTokens.sha256Hex(token), channel, clock.now().plus(LINK_TTL))) return null;
        String link = apiBase + "/v1/public/lab/referrer-reports/" + tenantId + "." + token + "/pdf";
        if ("whatsapp".equals(channel)) {
            notifications.request(new NotificationRequest(NotificationPurpose.LAB_REFERRER_REPORT, "lab_report", r.id(), null, phone, "en",
                    List.of(link), null, null, null, "lab-referrer:" + r.id()));
        } else {
            sendEmailAfterCommit(mail, "A lab report is ready", "A lab report for a patient you referred is ready. Open it here (valid " + LINK_TTL.toDays()
                    + " days):\n" + link + "\n");
        }
        record(tenantId, staffId, ip, "lab.referrer_report_shared", r.id(), Map.of("channel", channel, "version", r.version(), "referringDoctorId", t.doctorId()));
        return channel;
    }

    /** A newer version replaced the report: the doctor's links to the old one end. */
    void revokeForOrder(UUID tenantId, UUID orderId) {
        repo.revokeForOrder(tenantId, orderId);
    }

    /** Best effort: a mail failure is logged, never undoes the release. */
    private void sendEmailAfterCommit(String to, String subject, String body) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    email.send(to, subject, body);
                } catch (RuntimeException e) {
                    log.warn("PHL-058 referrer report email was not delivered: {}", e.toString());
                }
            }
        });
    }

    // ------------------------------------------------------------------ the public link

    /** The report PDF behind a live link, re-checked against the hash recorded when it was made; counts the open. Empty for any other token. */
    public Optional<byte[]> publicPdf(String token) {
        UUID tenantId = tenantContext.current();
        var open = repo.byToken(tenantId, OpaqueTokens.sha256Hex(token)).orElse(null);
        if (open == null) return Optional.empty();
        byte[] bytes = files.content(open.fileId()).orElse(null);
        if (bytes == null || !sha256(bytes).equals(open.pdfSha256())) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "report-integrity", "Report unavailable", "The stored report could not be verified.");
        }
        repo.markOpened(tenantId, open.shareId());
        audit.record(tenantId, "system", null, "referring doctor link", "external", null, "lab.referrer_report_opened", "lab_referrer_share", open.shareId(), Map.of(), Map.of());
        return Optional.of(bytes);
    }

    // ------------------------------------------------------------------ settings and the report

    /** 404 unknown doctor, 422 sharing on with no way to reach the doctor. */
    @Transactional
    public Sharing setSharing(UUID staffId, String ip, UUID doctorId, SharingRequest req) {
        UUID tenantId = tenantContext.current();
        String mail = blank(req.email());
        String phone = blank(req.phone());
        boolean on = Boolean.TRUE.equals(req.shareReports());
        if (on && mail == null && phone == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "referrer-no-contact", "No way to reach the doctor", "Add an email or a phone first.");
        }
        if (!repo.updateSharing(tenantId, doctorId, on, mail, phone)) throw ApiException.notFound("Referring doctor not found.");
        if (!on) repo.revokeForDoctor(tenantId, doctorId);
        record(tenantId, staffId, ip, "lab.referrer_sharing_set", doctorId, Map.of("shareReports", on, "email", mail != null, "phone", phone != null));
        return new Sharing(doctorId, on, mail, phone);
    }

    /** from..to are clinic-local days, both included; default the current month so far. At most a year. */
    @Transactional(readOnly = true)
    public ReferralReport report(LocalDate from, LocalDate to) {
        UUID tenantId = tenantContext.current();
        LocalDate today = clock.today(tenantId);
        LocalDate end = to == null ? today : to;
        LocalDate start = from == null ? end.withDayOfMonth(1) : from;
        if (end.isBefore(start) || start.plusDays(MAX_DAYS).isBefore(end)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Pick a period of at most a year, with from on or before to.");
        }
        var zone = clock.zone(tenantId);
        List<ReferralRow> rows = repo.roll(tenantId, start.atStartOfDay(zone).toInstant(), end.plusDays(1).atStartOfDay(zone).toInstant()).stream()
                .map(x -> new ReferralRow(x.doctorId(), x.name(), x.regNo(), x.shareReports(), x.email(), x.phone(), x.orders(), x.tests(), x.revenue())).toList();
        return new ReferralReport(start, end, rows, rows.stream().mapToInt(ReferralRow::orders).sum(), rows.stream().mapToInt(ReferralRow::tests).sum(),
                rows.stream().map(ReferralRow::revenue).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, UUID id, Map<String, Object> after) {
        if (staffId == null) {
            audit.record(tenantId, "system", null, "lab report timer", "system", ip, action, "lab_report", id, Map.of(), after);
            return;
        }
        String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, a[0], a[1], ip, action, "lab_report", id, Map.of(), after);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
