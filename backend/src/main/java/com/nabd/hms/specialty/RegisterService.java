package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.engagement.api.RegisterRecalls;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.specialty.api.RegisterTargets;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-046: chronic disease registers (diabetes, hypertension, asthma, thyroid). The register list, the enrolled patients with their last readings and
 * the overdue / out-of-range filters, manual enrolment, and the clinic's own targets and review interval. Nothing clinical is built in: a target the
 * clinic has not configured flags nothing and a register with no review interval has no review dates (see V5032 and DECISIONS_PENDING). The overdue
 * pass turns a review that is {@value #OVERDUE_GRACE_DAYS} days late (the story's rule) into one recall and one event per enrolment.
 */
@Service
@Transactional // private helpers (register, item) call RegisterRepository; every public entry already opens its own (TenancyRulesTest)
public class RegisterService {

    static final int OVERDUE_GRACE_DAYS = 14;
    static final int PAGE_MAX = 100;
    private static final int SCAN_MAX = 5000;
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() { };
    private static final Set<String> CONTEXTS = Set.of("fasting", "random", "post_prandial");

    @Schema(name = "SpecialtyRegister")
    public record RegisterItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String condition,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> codes,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> measures,
                               @Schema(nullable = true, description = "Days between reviews; null until the clinic sets it") Integer reviewDays,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Out-of-range targets the clinic set; empty = nothing is flagged") Map<String, Object> targets,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean autoEnrol,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "False while the clinic has set neither targets nor an interval") boolean configured) {
    }

    @Schema(name = "SpecialtyRegisterList")
    public record RegisterList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<RegisterItem> items) {
    }

    @Schema(name = "SpecialtyRegisterReading")
    public record Reading(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String measure,
                          @Schema(nullable = true) Integer systolic, @Schema(nullable = true) Integer diastolic,
                          @Schema(nullable = true, description = "Glucose in the unit it was entered in") BigDecimal value,
                          @Schema(nullable = true, allowableValues = {"mg_dl", "mmol_l"}) String unit,
                          @Schema(nullable = true, allowableValues = {"fasting", "random", "post_prandial"}) String context,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant at,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean outOfRange) {
    }

    @Schema(name = "SpecialtyRegisterPatient")
    public record PatientItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID enrolmentId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String patientName,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Reading> lastReading,
                              @Schema(nullable = true) Instant lastVisit,
                              @Schema(nullable = true) LocalDate nextReview,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean overdue,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean outOfRange) {
    }

    @Schema(name = "SpecialtyRegisterPatientPage")
    public record PatientPage(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PatientItem> items,
                              @Schema(nullable = true) String nextCursor) {
    }

    private final RegisterRepository repo;
    private final RegisterLinkImpl link;
    private final SpecialtyService specialties;
    private final ClinicalReadScope scopes;
    private final RegisterRecalls recalls;
    private final EventPublisher events;
    private final PatientRefs refs;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ClinicClock clock;
    private final ObjectMapper json;

    RegisterService(RegisterRepository repo, RegisterLinkImpl link, SpecialtyService specialties, ClinicalReadScope scopes, RegisterRecalls recalls,
                    EventPublisher events, PatientRefs refs, AuditService audit, ActorDirectory actors, ClinicClock clock, ObjectMapper json) {
        this.repo = repo;
        this.link = link;
        this.specialties = specialties;
        this.scopes = scopes;
        this.recalls = recalls;
        this.events = events;
        this.refs = refs;
        this.audit = audit;
        this.actors = actors;
        this.clock = clock;
        this.json = json;
    }

    private RegisterItem item(RegisterRepository.Def d) {
        Map<String, Object> targets = link.parse(d.targetsJson());
        return new RegisterItem(d.id(), d.condition(), d.name(), d.codes(), json.readValue(d.measuresJson(), STRINGS), d.reviewDays(), targets, d.autoEnrol(),
                d.overridden() && (d.reviewDays() != null || !targets.isEmpty()));
    }

    @Transactional(readOnly = true)
    RegisterList list(Jwt jwt) {
        ReadScope scope = scopes.resolve(jwt);
        return new RegisterList(repo.defs(scope.tenantId()).stream().map(this::item).toList());
    }

    private RegisterRepository.Def register(UUID tenantId, UUID registerId) {
        return repo.def(tenantId, registerId).orElseThrow(ApiException::notFound);
    }

    @Transactional
    RegisterItem saveConfig(Jwt jwt, UUID registerId, Integer reviewDays, Map<String, Object> targets, Boolean autoEnrol, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        requireEntitled();
        RegisterRepository.Def d = register(tenantId, registerId);
        if (reviewDays != null && (reviewDays < 1 || reviewDays > 730)) {
            throw bad("reviewDays must be between 1 and 730");
        }
        if (targets != null) {
            validateTargets(targets);
        }
        Map<String, Object> was = Map.of("reviewDays", d.reviewDays() == null ? "none" : d.reviewDays(), "autoEnrol", d.autoEnrol(), "targets", link.parse(d.targetsJson()));
        Integer days = reviewDays != null ? reviewDays : d.reviewDays();
        Map<String, Object> merged = targets != null ? targets : link.parse(d.targetsJson());
        boolean auto = autoEnrol != null ? autoEnrol : d.autoEnrol();
        repo.saveOverride(tenantId, registerId, days, json.writeValueAsString(merged), auto, scope.staffId());
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", actor.id(), actor.name(), actor.role(), ip, "register.configured", "register_definitions", registerId, was,
                Map.of("reviewDays", days == null ? "none" : days, "autoEnrol", auto, "targets", merged));
        return item(register(tenantId, registerId));
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-targets", "Invalid targets", detail);
    }

    /** Only the documented keys, numeric and positive, min not above max: a typo must not silently disable a flag. */
    static void validateTargets(Map<String, Object> t) {
        for (Map.Entry<String, Object> e : t.entrySet()) {
            switch (e.getKey()) {
                case "bp" -> bands(e.getValue(), List.of("systolicMin", "systolicMax", "diastolicMin", "diastolicMax"), "systolicMin", "systolicMax", "diastolicMin", "diastolicMax");
                case "hba1c" -> bands(e.getValue(), List.of("min", "max"), "min", "max");
                case "glucose" -> {
                    if (!(e.getValue() instanceof Map<?, ?> g)) throw bad("glucose must be an object keyed by context");
                    for (Map.Entry<?, ?> c : g.entrySet()) {
                        if (!CONTEXTS.contains(String.valueOf(c.getKey()))) throw bad("glucose context must be fasting, random or post_prandial");
                        bands(c.getValue(), List.of("min", "max"), "min", "max");
                    }
                }
                default -> throw bad("Unknown target " + e.getKey());
            }
        }
    }

    private static void bands(Object v, List<String> keys, String... pairs) {
        if (!(v instanceof Map<?, ?> m)) throw bad("A target must be an object");
        for (Map.Entry<?, ?> e : m.entrySet()) {
            if (!keys.contains(String.valueOf(e.getKey())) || !(e.getValue() instanceof Number n) || n.doubleValue() <= 0) {
                throw bad("Target " + e.getKey() + " must be a positive number from " + keys);
            }
        }
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (m.get(pairs[i]) instanceof Number lo && m.get(pairs[i + 1]) instanceof Number hi && lo.doubleValue() > hi.doubleValue()) {
                throw bad(pairs[i] + " must not exceed " + pairs[i + 1]);
            }
        }
    }

    @Transactional(readOnly = true)
    PatientPage patients(Jwt jwt, UUID registerId, String status, String cursor, int limit) {
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        RegisterRepository.Def d = register(tenantId, registerId);
        Map<String, Object> targets = link.parse(d.targetsJson());
        LocalDate today = clock.clinicDate(tenantId);
        if (!Set.of("all", "overdue", "out_of_range").contains(status)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-status", "Invalid status", "status must be all, overdue or out_of_range.");
        }
        boolean overdueOnly = "overdue".equals(status);
        boolean outOnly = "out_of_range".equals(status);
        int size = Math.max(1, Math.min(limit, PAGE_MAX));
        LocalDate afterDate = null;
        UUID afterId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] c = cursor.split("\\|");
                afterDate = LocalDate.parse(c[0]);
                afterId = UUID.fromString(c[1]);
            } catch (RuntimeException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-cursor", "Invalid cursor", "The cursor is not valid.");
            }
        }
        List<PatientItem> out = new ArrayList<>();
        String nextCursor = null;
        int scanned = 0;
        boolean more = true;
        while (more && out.size() < size && scanned < SCAN_MAX) {
            List<RegisterRepository.Row> rows = repo.page(tenantId, registerId, overdueOnly, today, scope.listPrefilter("e.patient_id", "e.tenant_id"), afterDate, afterId, size + 1);
            more = rows.size() > size;
            for (RegisterRepository.Row r : rows.subList(0, Math.min(rows.size(), size))) {
                scanned++;
                afterDate = r.nextReviewOn() == null ? LocalDate.of(9999, 12, 31) : r.nextReviewOn();
                afterId = r.enrolmentId();
                if (out.size() >= size) {
                    break;
                }
                PatientItem p = patient(r, targets, today);
                if (outOnly && !p.outOfRange()) {
                    continue;
                }
                out.add(p);
                nextCursor = afterDate + "|" + afterId;
            }
            if (rows.isEmpty()) {
                more = false;
            }
        }
        // the policy decides every row (IDC-027); a denied row is dropped, never a reason to fail the page
        List<PatientItem> allowed = scopes.permitted(scope, out, PatientItem::patientId);
        return new PatientPage(allowed, more || out.size() >= size && nextCursor != null && scanned >= size ? nextCursor : null);
    }

    private PatientItem patient(RegisterRepository.Row r, Map<String, Object> targets, LocalDate today) {
        List<Reading> readings = new ArrayList<>();
        boolean out = false;
        if (r.bpSystolic() != null) {
            boolean o = RegisterTargets.bpOut(targets, r.bpSystolic(), r.bpDiastolic());
            readings.add(new Reading("bp", r.bpSystolic(), r.bpDiastolic(), null, null, null, r.bpAt(), o));
            out |= o;
        }
        if (r.glucose() != null) {
            boolean o = RegisterTargets.glucoseOut(targets, RegisterTargets.toMgDl(r.glucose(), r.glucoseUnit()), r.glucoseContext());
            readings.add(new Reading("glucose", null, null, r.glucose(), r.glucoseUnit() == null ? "mg_dl" : r.glucoseUnit(), r.glucoseContext(), r.glucoseAt(), o));
            out |= o;
        }
        boolean overdue = r.nextReviewOn() != null && r.nextReviewOn().isBefore(today);
        return new PatientItem(r.enrolmentId(), r.patientId(), r.patientName(), readings, r.lastVisit(), r.nextReviewOn(), overdue, out);
    }

    @Transactional
    UUID enrol(Jwt jwt, UUID registerId, UUID patientId, String source, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        requireEntitled();
        RegisterRepository.Def d = register(tenantId, registerId);
        if (!repo.patientExists(tenantId, patientId)) {
            throw ApiException.notFound();
        }
        scopes.requirePatient(scope, patientId);
        LocalDate next = d.reviewDays() == null ? null : clock.clinicDate(tenantId).plusDays(d.reviewDays());
        UUID id = repo.insertEnrolment(tenantId, patientId, registerId, source, scope.staffId(), next).orElseThrow(() ->
                new ApiException(HttpStatus.CONFLICT, "already-enrolled", "ALREADY_ENROLLED", "The patient is already in this register.", Map.of("code", "ALREADY_ENROLLED")));
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", actor.id(), actor.name(), actor.role(), ip, "register.enrolled", "register_enrolments", id, null,
                Map.of("registerId", registerId.toString(), "source", source));
        return id;
    }

    private void requireEntitled() {
        if (!specialties.entitled(RegisterLinkImpl.MODULE)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "entitlement-expired", "ENTITLEMENT_EXPIRED",
                    "Your clinic's plan no longer includes this specialty. Existing records stay readable; ask the owner to upgrade to add new ones.",
                    Map.of("code", "ENTITLEMENT_EXPIRED", "module", RegisterLinkImpl.MODULE));
        }
    }

    /** The overdue pass for the bound tenant: each enrolment late by the grace period gets one recall and one event; a failure rolls the whole pass back so the next run retries. */
    @Transactional
    public int remindOverdue(UUID tenantId) {
        LocalDate cutoff = clock.clinicDate(tenantId).minusDays(OVERDUE_GRACE_DAYS);
        int n = 0;
        for (RegisterRepository.Overdue o : repo.claimOverdue(tenantId, cutoff, 500)) {
            recalls.reviewOverdue(tenantId, o.patientId(), o.id(), o.dueOn());
            repo.markNotified(tenantId, o.id());
            events.publish(tenantId, DomainEventType.SPECIALTY_REGISTER_REVIEW_OVERDUE, o.id(),
                    Map.of("tenantId", tenantId, "enrolmentId", o.id(), "patientRef", refs.refFor(o.patientId()), "registerId", o.registerId()));
            n++;
        }
        return n;
    }
}
