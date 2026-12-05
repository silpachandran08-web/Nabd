package com.nabd.hms.clinical;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.lab.api.LabTrendSource;
import com.nabd.hms.specialty.api.RegisterLink;
import com.nabd.hms.specialty.api.RegisterTargets;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-046: a patient's BP, glucose and HbA1c over time for the trend chart, each point marked against the targets of the registers the patient is in.
 * Glucose is always returned in mg/dL (entered values are converted exactly, see {@link RegisterTargets}); the chart shows the clinic's own band and nothing
 * when no target is configured, so a point is never called out of range on a number the clinic has not set.
 */
@Service
public class TrendsService {

    static final int MAX_POINTS = 200;
    private static final Set<String> MEASURES = Set.of("bp", "glucose", "hba1c");
    /** HbA1c LOINC codes (NGSP % and IFCC-derived %); pending clinical confirmation, see DECISIONS_PENDING. */
    private static final List<String> HBA1C_LOINC = List.of("4548-4", "17856-6");

    @Schema(name = "TrendPoint")
    public record Point(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant at,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Systolic for bp; mg/dL for glucose; percent for hba1c") BigDecimal value,
                        @Schema(nullable = true, description = "Diastolic, for bp only") BigDecimal secondary,
                        @Schema(nullable = true, allowableValues = {"fasting", "random", "post_prandial"}) String context,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean outOfRange) {
    }

    @Schema(name = "TrendSeries")
    public record Series(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"bp", "glucose", "hba1c"}) String measure,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "mmHg, mg_dl or percent") String unit,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Oldest first, at most 200") List<Point> points,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "The clinic's target for this measure; empty when none is configured") Map<String, Object> targetBand) {
    }

    @Schema(name = "PatientTrends")
    public record Trends(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Series> series) {
    }

    private final VitalsRepository vitals;
    private final RegisterLink registers;
    private final LabTrendSource labs;
    private final ClinicalReadScope scopes;
    private final ClinicClock clock;

    TrendsService(VitalsRepository vitals, RegisterLink registers, LabTrendSource labs, ClinicalReadScope scopes, ClinicClock clock) {
        this.vitals = vitals;
        this.registers = registers;
        this.labs = labs;
        this.scopes = scopes;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    Trends trends(Jwt jwt, UUID patientId, String measuresCsv, LocalDate from) {
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        if (!vitals.patientExists(tenantId, patientId)) {
            throw ApiException.notFound();
        }
        scopes.requirePatient(scope, patientId);
        Set<String> wanted = new LinkedHashSet<>();
        for (String m : (measuresCsv == null || measuresCsv.isBlank() ? "bp,glucose,hba1c" : measuresCsv).split(",")) {
            String t = m.trim();
            if (!MEASURES.contains(t)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-measure", "Invalid measure", "measures must be a list of bp, glucose, hba1c.");
            }
            wanted.add(t);
        }
        Instant since = from == null ? Instant.EPOCH : clock.dayStart(tenantId, from);
        Map<String, Object> targets = registers.targetsFor(tenantId, patientId);
        List<VitalsModels.VitalsRow> rows = new ArrayList<>(vitals.findByPatientSince(tenantId, patientId, since, MAX_POINTS * 2));
        Collections.reverse(rows);
        List<Series> out = new ArrayList<>();
        if (wanted.contains("bp")) {
            List<Point> pts = new ArrayList<>();
            for (VitalsModels.VitalsRow r : rows) {
                if (r.bpSystolic() != null && r.bpDiastolic() != null) {
                    pts.add(new Point(r.recordedAt(), BigDecimal.valueOf(r.bpSystolic()), BigDecimal.valueOf(r.bpDiastolic()), null,
                            RegisterTargets.bpOut(targets, r.bpSystolic(), r.bpDiastolic())));
                }
            }
            out.add(new Series("bp", "mmHg", tail(pts), band(targets, "bp")));
        }
        if (wanted.contains("glucose")) {
            List<Point> pts = new ArrayList<>();
            for (VitalsModels.VitalsRow r : rows) {
                if (r.bloodSugar() != null) {
                    BigDecimal mgDl = RegisterTargets.toMgDl(r.bloodSugar(), r.glucoseUnit());
                    pts.add(new Point(r.recordedAt(), mgDl, null, r.glucoseContext(), RegisterTargets.glucoseOut(targets, mgDl, r.glucoseContext())));
                }
            }
            out.add(new Series("glucose", "mg_dl", tail(pts), band(targets, "glucose")));
        }
        if (wanted.contains("hba1c")) {
            List<Point> pts = new ArrayList<>();
            for (LabTrendSource.Point p : labs.released(tenantId, patientId, HBA1C_LOINC, since, MAX_POINTS)) {
                if (p.unit() == null || "%".equals(p.unit().trim())) { // mmol/mol results are not converted here: skipped rather than misread as percent
                    pts.add(new Point(p.at(), p.value(), null, null, RegisterTargets.hba1cOut(targets, p.value())));
                }
            }
            out.add(new Series("hba1c", "percent", tail(pts), band(targets, "hba1c")));
        }
        return new Trends(patientId, out);
    }

    private static List<Point> tail(List<Point> pts) {
        return pts.size() <= MAX_POINTS ? pts : List.copyOf(pts.subList(pts.size() - MAX_POINTS, pts.size()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> band(Map<String, Object> targets, String key) {
        return targets.get(key) instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : Map.of();
    }
}
