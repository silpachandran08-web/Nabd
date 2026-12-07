package com.nabd.hms.reports;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.packages.api.PackageLedgerQueries;
import com.nabd.hms.packages.api.PackageLedgerQueries.Sold;
import com.nabd.hms.patient.api.NotificationPreferences;
import com.nabd.hms.patient.api.PatientSummaries;
import com.nabd.hms.reports.dto.PackageWinBackRequest;
import com.nabd.hms.reports.dto.PackageWinBackResponse;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ADM-049 AC3: "send win-back" for the expiry-loss report. Only patients with live marketing consent are asked of the notification
 * port (which checks consent again, MARKETING class); the rest are skipped and counted. One request per patient and lapsed package
 * (dedupe key = the package instance), so repeating the call, or a double click, sends nothing twice. Comms Gateway applies quiet
 * hours (BULK lane). The message names only the patient's first name; counts go to the audit row, never names.
 */
@Service
@Transactional
public class PackageWinBackService {

    static final Duration SEND_WINDOW = Duration.ofDays(3);
    private static final String SUBJECT = "package_winback";

    private final PackageLedgerQueries ledger;
    private final PackageReports reports;
    private final PatientSummaries patients;
    private final NotificationPreferences preferences;
    private final NotificationPort notifications;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final ClinicClock clock;

    PackageWinBackService(PackageLedgerQueries ledger, PackageReports reports, PatientSummaries patients, NotificationPreferences preferences,
                          NotificationPort notifications, ActorDirectory actors, AuditService audit, ClinicClock clock) {
        this.ledger = ledger;
        this.reports = reports;
        this.patients = patients;
        this.preferences = preferences;
        this.notifications = notifications;
        this.actors = actors;
        this.audit = audit;
        this.clock = clock;
    }

    public PackageWinBackResponse send(UUID tenantId, UUID staffId, String ip, PackageWinBackRequest req) {
        if (req.branch() != null && !req.branch().equals(tenantId)) throw ApiException.notFound("Unknown branch."); // a facility is its own tenant
        ZoneId zone = clock.zone(tenantId);
        LocalDate today = clock.today(zone);
        LocalDate f = req.from() != null ? req.from() : req.to() != null ? req.to() : today.minusDays(29);
        LocalDate t = req.to() != null ? req.to() : req.from() != null ? req.from() : today;
        if (t.isBefore(f)) throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-period", "Invalid period", "The start date must be on or before the end date.");
        if (ChronoUnit.DAYS.between(f, t) + 1 > ReportLibraryService.MAX_RANGE_DAYS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "RANGE_TOO_LONG", "Range too long", "Pick at most " + ReportLibraryService.MAX_RANGE_DAYS + " days.");
        }
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        List<Sold> lapsed = ledger.lapsedBetween(tenantId, f, t, today);
        Set<UUID> consented = lapsed.isEmpty() ? Set.of() : reports.marketingAudience();
        Map<UUID, String> firstNames = new HashMap<>();
        Instant now = clock.now();
        int requested = 0, already = 0, noConsent = 0, noName = 0, held = 0;
        for (Sold s : lapsed) {
            if (!consented.contains(s.patientId())) {
                noConsent++;
                continue;
            }
            String first = firstNames.computeIfAbsent(s.patientId(), id -> patients.find(id).map(PatientSummaries.Summary::name)
                    .map(n -> n.isBlank() ? "" : n.trim().split("\\s+")[0]).orElse(""));
            if (first.isEmpty()) {
                noName++;
                continue;
            }
            String language = preferences.of(s.patientId()).language();
            if (!notifications.sendable(NotificationPurpose.PACKAGE_WINBACK, language)) {
                held++;
                continue;
            }
            NotificationOutcome out = notifications.request(new NotificationRequest(NotificationPurpose.PACKAGE_WINBACK, SUBJECT, s.instanceId(), s.patientId(), null,
                    language, List.of(first), null, now, now.plus(SEND_WINDOW), "pkg-winback:" + s.instanceId()));
            if (out.duplicate()) already++;
            else if ("requested".equalsIgnoreCase(out.status())) requested++;
            else noConsent++; // consent withdrawn between the audience read and the request: blocked, nothing sent
        }
        PackageWinBackResponse res = new PackageWinBackResponse(lapsed.size(), requested, already, noConsent, noName, held);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), ip, "package_winback.requested", SUBJECT, tenantId, null,
                Map.of("from", f.toString(), "to", t.toString(), "candidates", res.candidates(), "requested", requested, "alreadyRequested", already,
                        "skippedNoConsent", noConsent, "skippedNoName", noName, "heldNoTemplate", held));
        return res;
    }
}
