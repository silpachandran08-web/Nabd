package com.nabd.hms.specialty;

import com.nabd.hms.billing.api.PackageRedemption;
import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.packages.api.SpecialtyPackages;
import com.nabd.hms.specialty.api.AyuFormulations;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-057 (AYU-01..03): the clinic's classical formulation list, the prakriti score and panchakarma blocks. The prakriti is stored
 * through the CLN-044 patient attribute (so its history and read gate are the attribute API's); the mix is always computed here from
 * the answers. A panchakarma block of 7, 14 or 21 days has one row per day; marking a day attended records the therapist's note,
 * redeems one session of the linked package (if any) and schedules the next-day reminder. Writes need specialty_ayu:edit, reads
 * specialty_ayu:view; the plan guard (SpecialtyWriteGuard) covers /v1/specialty/ayu/**.
 */
@Service
public class AyuService {

    @Schema(name = "AyuFormulation")
    public record FormulationView(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                                  String classicalRef, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String form,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean active) {
    }

    @Schema(name = "AyuFormulationList")
    public record FormulationList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<FormulationView> items) {
    }

    @Schema(name = "PanchakarmaDay")
    public record DayView(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) int dayNo, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean attended,
                          String therapistNote, Instant markedAt) {
    }

    @Schema(name = "PanchakarmaBlock")
    public record BlockView(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int totalDays,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate startDate,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"active", "completed", "cancelled"}) String status,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int attendedCount,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Days after the last attended day: totalDays minus the highest attended day number") int daysRemaining,
                            @Schema(description = "The day the next-day reminder is due (clinic date); null when nothing is left or nothing was attended yet") LocalDate nextReminderOn,
                            UUID packageInstanceItemId,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<DayView> days) {
    }

    @Schema(name = "PanchakarmaBlockList")
    public record BlockList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<BlockView> items) {
    }

    @Schema(name = "PrakritiResult")
    public record Prakriti(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) int vata, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int pitta,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int kapha) {
    }

    private final AyuRepository repo;
    private final SpecialtyFieldsRepository fieldSets;
    private final SpecialtyFieldsService fields;
    private final ClinicalReadScope scopes;
    private final SpecialtyPackages packages;
    private final PackageRedemption redemption;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;

    AyuService(AyuRepository repo, SpecialtyFieldsRepository fieldSets, SpecialtyFieldsService fields, ClinicalReadScope scopes, SpecialtyPackages packages,
               PackageRedemption redemption, ClinicClock clock, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.fieldSets = fieldSets;
        this.fields = fields;
        this.scopes = scopes;
        this.packages = packages;
        this.redemption = redemption;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    // ---- formulations ----------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    FormulationList formulations(Jwt jwt, boolean includeInactive) {
        ReadScope scope = scopes.resolve(jwt);
        return new FormulationList(repo.formulations(scope.tenantId(), includeInactive).stream().map(AyuService::view).toList());
    }

    @Transactional
    FormulationView createFormulation(Jwt jwt, String name, String classicalRef, String form, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        String n = required(name, "name");
        String f = required(form, "form");
        if (repo.nameTaken(scope.tenantId(), n, null)) throw duplicate();
        UUID id = repo.insertFormulation(scope.tenantId(), n, blankToNull(classicalRef), f, scope.staffId());
        record(scope, ip, "ayu_formulation.created", "ayu_formulations", id, null, Map.of("name", n, "form", f));
        return view(repo.find(scope.tenantId(), id).orElseThrow());
    }

    /** PATCH: only the parts that were sent change. */
    @Transactional
    FormulationView updateFormulation(Jwt jwt, UUID id, String name, String classicalRef, String form, Boolean active, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        AyuFormulations.Formulation before = repo.find(scope.tenantId(), id).orElseThrow(ApiException::notFound);
        String n = name == null ? before.name() : required(name, "name");
        String f = form == null ? before.form() : required(form, "form");
        if (!n.equalsIgnoreCase(before.name()) && repo.nameTaken(scope.tenantId(), n, id)) throw duplicate();
        repo.updateFormulation(scope.tenantId(), id, n, classicalRef == null ? before.classicalRef() : blankToNull(classicalRef), f, active == null ? before.active() : active);
        AyuFormulations.Formulation after = repo.find(scope.tenantId(), id).orElseThrow();
        record(scope, ip, "ayu_formulation.updated", "ayu_formulations", id, Map.of("name", before.name(), "form", before.form(), "active", before.active()),
                Map.of("name", after.name(), "form", after.form(), "active", after.active()));
        return view(after);
    }

    // ---- prakriti --------------------------------------------------------------------------------------------------------

    /** Whole-percent mix of the answers (V, P, K), the largest remainder method so the three always add to 100. */
    static Prakriti score(List<String> answers) {
        int[] n = new int[3];
        for (String a : answers) n["VPK".indexOf(a)]++;
        int total = answers.size();
        int[] pct = new int[3];
        int[] rem = new int[3];
        int used = 0;
        for (int i = 0; i < 3; i++) {
            pct[i] = n[i] * 100 / total;
            rem[i] = n[i] * 100 % total;
            used += pct[i];
        }
        for (int left = 100 - used; left > 0; left--) {
            int best = 0;
            for (int i = 1; i < 3; i++) if (rem[i] > rem[best]) best = i;
            pct[best]++;
            rem[best] = -1;
        }
        return new Prakriti(pct[0], pct[1], pct[2]);
    }

    @Transactional
    Prakriti savePrakriti(Jwt jwt, UUID patientId, List<String> answers, Prakriti claimed, String ip) {
        Prakriti computed = score(answers);
        if (claimed != null && !claimed.equals(computed)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "prakriti-result-mismatch", "PRAKRITI_RESULT_MISMATCH",
                    "The mix does not follow from the answers. Send only the answers, or the mix the answers give.",
                    Map.of("code", "PRAKRITI_RESULT_MISMATCH", "computed", computed));
        }
        int version = fieldSets.currentPatientSets().stream().filter(f -> "ayu_patient".equals(f.id())).mapToInt(SpecialtyFieldsRepository.FieldSetRow::version)
                .max().orElseThrow(ApiException::notFound);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("answers", answers);
        value.put("result", Map.of("vata", computed.vata(), "pitta", computed.pitta(), "kapha", computed.kapha()));
        fields.saveAttribute(jwt, patientId, "prakriti", version, value, ip);
        return computed;
    }

    // ---- panchakarma -----------------------------------------------------------------------------------------------------

    @Transactional
    BlockView startBlock(Jwt jwt, UUID patientId, String name, int totalDays, LocalDate startDate, UUID queueEntryId, UUID packageItemId, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        UUID tenantId = scope.tenantId();
        if (queueEntryId != null) scopes.requireVisit(scope, queueEntryId);
        if (packageItemId != null) packages.requireItemOfPatient(tenantId, patientId, packageItemId);
        LocalDate start = startDate == null ? clock.clinicDate(tenantId) : startDate;
        UUID id = repo.insertBlock(tenantId, patientId, queueEntryId, packageItemId, required(name, "name"), totalDays, start, scope.staffId());
        record(scope, ip, "panchakarma_block.started", "panchakarma_blocks", id, null,
                Map.of("patientId", patientId.toString(), "totalDays", totalDays, "startDate", start.toString(), "packageLinked", packageItemId != null));
        return blockView(tenantId, repo.block(tenantId, id).orElseThrow());
    }

    @Transactional(readOnly = true)
    BlockList blocks(Jwt jwt, UUID patientId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        return new BlockList(repo.blocksOfPatient(scope.tenantId(), patientId).stream().map(b -> blockView(scope.tenantId(), b)).toList());
    }

    /**
     * Marks one day. A repeat of the same request changes nothing but the note. An attended day cannot be un-attended (a package session
     * was used). The block's remaining days, status and next-day reminder are recomputed from the day rows.
     */
    @Transactional
    BlockView markDay(Jwt jwt, UUID blockId, int dayNo, boolean attended, String therapistNote, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        AyuRepository.BlockRow block = repo.blockForUpdate(tenantId, blockId).orElseThrow(ApiException::notFound);
        scopes.requirePatient(scope, block.patientId());
        if (dayNo < 1 || dayNo > block.totalDays()) throw ApiException.notFound();
        if ("cancelled".equals(block.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "block-cancelled", "BLOCK_CANCELLED", "This block was cancelled.", Map.of("code", "BLOCK_CANCELLED"));
        }
        AyuRepository.DayRow day = repo.days(tenantId, blockId).stream().filter(d -> d.dayNo() == dayNo).findFirst().orElseThrow(ApiException::notFound);
        if (day.attended() && !attended) {
            throw new ApiException(HttpStatus.CONFLICT, "day-already-attended", "DAY_ALREADY_ATTENDED", "This day is already marked attended.", Map.of("code", "DAY_ALREADY_ATTENDED"));
        }
        String note = blankToNull(therapistNote);
        boolean firstAttendance = attended && !day.attended();
        if (firstAttendance && block.packageItemId() != null) redemption.redeem(tenantId, scope.staffId(), block.packageItemId());
        repo.markDay(tenantId, blockId, dayNo, attended, note, scope.staffId());
        List<AyuRepository.DayRow> days = repo.days(tenantId, blockId);
        int remaining = remaining(block.totalDays(), days);
        boolean any = days.stream().anyMatch(AyuRepository.DayRow::attended);
        LocalDate reminder = any && remaining > 0 ? clock.clinicDate(tenantId).plusDays(1) : null;
        repo.updateBlockState(tenantId, blockId, remaining == 0 && any ? "completed" : "active", reminder);
        record(scope, ip, "panchakarma_day.marked", "panchakarma_blocks", blockId, Map.of("dayNo", dayNo, "attended", day.attended()),
                Map.of("dayNo", dayNo, "attended", attended, "daysRemaining", remaining, "packageRedeemed", firstAttendance && block.packageItemId() != null));
        return blockView(tenantId, repo.block(tenantId, blockId).orElseThrow());
    }

    private static int remaining(int total, List<AyuRepository.DayRow> days) {
        return total - days.stream().filter(AyuRepository.DayRow::attended).mapToInt(AyuRepository.DayRow::dayNo).max().orElse(0);
    }

    @Transactional(readOnly = true) // callers are transactional; the annotation keeps TenancyRulesTest's repository-in-transaction rule satisfied
    BlockView blockView(UUID tenantId, AyuRepository.BlockRow b) {
        List<AyuRepository.DayRow> days = repo.days(tenantId, b.id());
        return new BlockView(b.id(), b.patientId(), b.name(), b.totalDays(), b.startDate(), b.status(), (int) days.stream().filter(AyuRepository.DayRow::attended).count(),
                remaining(b.totalDays(), days), b.nextReminderOn(), b.packageItemId(),
                new ArrayList<>(days.stream().map(d -> new DayView(d.dayNo(), d.attended(), d.therapistNote(), d.markedAt())).toList()));
    }

    private static FormulationView view(AyuFormulations.Formulation f) {
        return new FormulationView(f.id(), f.name(), f.classicalRef(), f.form(), f.active());
    }

    private static ApiException duplicate() {
        return new ApiException(HttpStatus.CONFLICT, "formulation-exists", "FORMULATION_EXISTS", "A formulation with this name is already in the list.", Map.of("code", "FORMULATION_EXISTS"));
    }

    private static String required(String s, String field) {
        if (s == null || s.isBlank()) throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request", field + " is required.");
        return s.strip();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private void record(ReadScope scope, String ip, String action, String entity, UUID id, Map<String, Object> before, Map<String, Object> after) {
        ActorDirectory.Actor actor = actors.findActor(scope.tenantId(), scope.staffId()).orElseThrow(ApiException::notFound);
        audit.record(scope.tenantId(), "staff", scope.staffId(), actor.name(), actor.role(), ip, action, entity, id, before, after);
    }
}
