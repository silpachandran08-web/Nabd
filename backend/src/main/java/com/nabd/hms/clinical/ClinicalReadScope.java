package com.nabd.hms.clinical;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.VisitReadGate;
import com.nabd.hms.exchange.api.AccessPolicies;
import com.nabd.hms.exchange.api.ClinicalReadPolicy;
import com.nabd.hms.patient.api.ConsentGateSql;
import com.nabd.hms.shared.phiread.PhiReadDecisions;
import com.nabd.hms.shared.phiread.PhiReadRecorder;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import com.nabd.hms.staff.StaffService;
import com.nabd.hms.staff.dto.CallerInfo;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * IDC-027: the policy enforcement point (PEP) of every GET under /v1/clinical/** (plus dental and today's vaccine log). A controller
 * resolves the caller once, then a require* probe (or {@link #permitted} for a clinic-wide list) collects the facts of the
 * request (caller, patient, consent state, treating relation) and asks the policy decision point ({@link ClinicalReadPolicy},
 * Cedar, policies/bundle) for the decision. The SQL here only reports facts; it decides nothing. A denial is 404
 * 'patient-not-found' (never 403, so existence does not leak), except 403 'verification-required' (NB-041) and 403 'read-denied'
 * (the billing/reception notes floor). A PDP error is 503, never a permit. ClinicalReadScopeArchTest fails the build for a
 * clinical GET that skips it. (IDC-001 built the SQL gates this replaces; the behaviour is the same, see ClinicalReadScopeApiTest.)
 */
@Component
public class ClinicalReadScope implements VisitReadGate {

    /** For a clinical GET that returns no patient data (drug search, rx sets, templates); the arch test accepts it. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NoPatientData {
    }

    private final JdbcTemplate jdbc;
    private final StaffService staffService;
    private final TenantContext tenantContext;
    private final ClinicalReadPolicy pdp;
    private final AccessPolicies access;
    private final Timer pepTimer;
    private final PhiReadRecorder recorder;

    ClinicalReadScope(PhiReadRecorder recorder, JdbcTemplate jdbc, StaffService staffService, TenantContext tenantContext, ClinicalReadPolicy pdp, AccessPolicies access, MeterRegistry meters) {
        this.recorder = recorder;
        this.jdbc = jdbc;
        this.staffService = staffService;
        this.tenantContext = tenantContext;
        this.pdp = pdp;
        this.access = access;
        this.pepTimer = Timer.builder("nabd.pep.clinical_read").description("PEP overhead per clinical read: facts query plus policy decision")
                .publishPercentiles(0.95).register(meters);
    }

    /**
     * NB-041 dual-verification gate, same refusal as /v1/patients/** (PatientService), then scope and field grants. Verification is
     * refused here (not only by the floor-staff-unverified policy) so a list with no rows still refuses an unverified caller.
     */
    @Transactional(readOnly = true)
    public ReadScope resolve(Jwt jwt) {
        UUID tenantId = UUID.fromString(jwt.getClaimAsString("tenantId"));
        UUID staffId = UUID.fromString(jwt.getSubject());
        CallerInfo caller = staffService.getCallerInfo(tenantId, staffId);
        if (!caller.emailVerified() || !caller.mobileVerified()) {
            throw verificationRequired();
        }
        // PLT-012 break-glass (bg claim: audited, owner-alerted, read-only, 30 min) lifts own-patients scoping only;
        // a withdrawn consent still gates. Otherwise the emergency token could not reach the stranger it exists for.
        // IDC-030: the grant is read from the database on every request (fail closed on expiry/early end, no token refresh needed) and
        // names ONE patient: the policy's break-glass fact is true for that patient only, never for the whole clinic.
        UUID bgPatient = jwt.hasClaim("bg") ? breakGlassPatient(tenantId, staffId, jwt.getClaimAsString("bg")) : null;
        boolean breakGlass = bgPatient != null;
        boolean scoped = "own_patients_only".equals(caller.scope()) && !breakGlass;
        return new ReadScope(tenantId, staffId, scoped ? staffId : null,
                caller.fieldGrants() == null ? List.of() : caller.fieldGrants(),
                caller.roleCode() == null ? "custom" : caller.roleCode(), caller.scope(), breakGlass, bgPatient,
                breakGlass ? UUID.fromString(jwt.getClaimAsString("bg")) : null); // parsed once breakGlassPatient found the grant
    }

    private UUID breakGlassPatient(UUID tenantId, UUID staffId, String grantId) {
        try {
            return jdbc.queryForList("SELECT patient_id FROM break_glass_grants WHERE tenant_id = ? AND id = ? AND staff_id = ? "
                    + "AND deactivated_at IS NULL AND expires_at > now() AND patient_id IS NOT NULL", UUID.class, tenantId, UUID.fromString(grantId), staffId)
                    .stream().findFirst().orElse(null);
        } catch (IllegalArgumentException e) { // a malformed claim names no grant
            return null;
        }
    }

    @Transactional(readOnly = true)
    public void requirePatient(ReadScope scope, UUID patientId) {
        enforce(scope, ClinicalReadPolicy.Action.READ_PATIENT, patientId);
    }

    /** IDC-028: the policy model's treatedBy fact (the caller is the doctor of one of the patient's appointments or visits). */
    @Transactional(readOnly = true)
    public boolean treatedBy(ReadScope scope, UUID patientId) {
        return facts(scope, List.of(patientId)).get(patientId).treatedByStaff();
    }

    /** Gate resolved through the visit's patient (queue_entries.patient_id). */
    @Transactional(readOnly = true)
    public void requireVisit(ReadScope scope, UUID queueEntryId) {
        enforce(scope, ClinicalReadPolicy.Action.READ_PATIENT, visitPatient(scope, queueEntryId), visitEncounter(scope, queueEntryId));
    }

    /** IDC-027 AC6: the note body and its amendments, which billing and reception roles never read (platform floor). */
    @Transactional(readOnly = true)
    public void requireNote(ReadScope scope, UUID queueEntryId) {
        enforce(scope, ClinicalReadPolicy.Action.READ_NOTE, visitPatient(scope, queueEntryId), visitEncounter(scope, queueEntryId));
    }

    /** VisitReadGate for modules that cannot import clinical; runs in the caller's transaction (self-calls skip the proxy). */
    @Override
    public void requireVisit(Jwt jwt, UUID queueEntryId) {
        requireVisit(resolve(jwt), queueEntryId);
    }

    @Transactional(readOnly = true)
    public void requireDocument(ReadScope scope, UUID documentId) {
        probe(scope);
        enforce(scope, ClinicalReadPolicy.Action.READ_PATIENT, jdbc.queryForList(
                "SELECT d.patient_id FROM clinical_documents d WHERE d.tenant_id = ? AND d.id = ?", UUID.class, scope.tenantId(), documentId)
                .stream().findFirst().orElse(null));
    }

    /** A clinic-wide list: the rows the policy permits, in order. Fail closed: a PDP error fails the whole read (503). */
    public <T> List<T> permitted(ReadScope scope, List<T> rows, Function<T, UUID> patientId) {
        if (rows.isEmpty()) {
            return rows;
        }
        Map<UUID, Boolean> verdict = new HashMap<>();
        Timer.Sample t = Timer.start();
        try {
            Map<UUID, ClinicalReadPolicy.Facts> facts = facts(scope, new LinkedHashSet<>(rows.stream().map(patientId).toList()));
            for (var e : facts.entrySet()) {
                var d = pdp.decide(ClinicalReadPolicy.Action.READ_PATIENT, e.getValue());
                if (d.error()) {
                    throw policyUnavailable();
                }
                verdict.put(e.getKey(), d.permit());
                if (d.permit()) {
                    PhiReadDecisions.note(d.bundleVersion(), d.policyIds());
                } else {
                    logDeny(scope, ClinicalReadPolicy.Action.READ_PATIENT, e.getKey(), e.getValue().patientExists(), d);
                }
            }
        } finally {
            t.stop(pepTimer);
        }
        return rows.stream().filter(r -> verdict.getOrDefault(patientId.apply(r), false)).toList();
    }

    /**
     * IDC-029 simulator: the decision the PEP would reach for this staff member reading this patient now (no token, so never
     * break-glass). Null = no such staff member in the tenant.
     */
    @Transactional(readOnly = true)
    public Simulated simulate(UUID tenantId, UUID staffId, UUID patientId, ClinicalReadPolicy.Action action) {
        CallerInfo caller = staffService.findCallerInfo(tenantId, staffId).orElse(null);
        if (caller == null) {
            return null;
        }
        ReadScope scope = new ReadScope(tenantId, staffId, null, List.of(), caller.roleCode() == null ? "custom" : caller.roleCode(), caller.scope(), false);
        probe(scope);
        ClinicalReadPolicy.Facts f = facts(scope, List.of(patientId)).get(patientId);
        f = new ClinicalReadPolicy.Facts(f.staffId(), f.role(), f.scope(), caller.emailVerified() && caller.mobileVerified(), false, f.patientId(),
                f.patientExists(), f.consentDefaultDeny(), f.consentGranted(), f.emergencyBasis(), f.consentWithdrawn(), f.treatedByStaff(),
                f.visibilityMode(), f.staffHasDepartment(), f.patientHasEncounters(), f.seenInViewerDept(), f.careTeamMember(), f.deptOverride());
        return new Simulated(pdp.decide(action, f));
    }

    /** What the simulator reports: the decision and the policies that determined it. */
    public record Simulated(ClinicalReadPolicy.Decision decision) {
    }

    /** The single tenant-binding site (name frozen in the tenancy baseline): every read binds the caller's tenant here. */
    private void probe(ReadScope scope) {
        tenantContext.set(scope.tenantId());
    }

    /** IDC-029: the encounter (first leg) of a visit, so a department rule judges that encounter and not the patient's other ones. */
    private UUID visitEncounter(ReadScope scope, UUID queueEntryId) {
        return jdbc.queryForList("SELECT COALESCE(q.encounter_id, q.id) FROM queue_entries q WHERE q.tenant_id = ? AND q.id = ?", UUID.class,
                scope.tenantId(), queueEntryId).stream().findFirst().orElse(null);
    }

    private UUID visitPatient(ReadScope scope, UUID queueEntryId) {
        probe(scope);
        return jdbc.queryForList("SELECT q.patient_id FROM queue_entries q WHERE q.tenant_id = ? AND q.id = ?", UUID.class,
                scope.tenantId(), queueEntryId).stream().findFirst().orElse(null);
    }

    /** One read of one patient (null = the id resolved to nothing): facts, decision, then the error the decision maps to. */
    private void enforce(ReadScope scope, ClinicalReadPolicy.Action action, UUID patientId) {
        enforce(scope, action, patientId, null);
    }

    private void enforce(ReadScope scope, ClinicalReadPolicy.Action action, UUID patientId, UUID encounterId) {
        if (patientId == null) {
            throw patientNotFound();
        }
        Timer.Sample t = Timer.start();
        try {
            probe(scope);
            ClinicalReadPolicy.Facts f = facts(scope, List.of(patientId), encounterId).get(patientId);
            ClinicalReadPolicy.Decision d = pdp.decide(action, f);
            if (d.permit()) {
                PhiReadDecisions.note(d.bundleVersion(), d.policyIds());
                return;
            }
            if (d.error()) {
                throw policyUnavailable();
            }
            logDeny(scope, action, patientId, f.patientExists(), d);
            if (d.determinedBy("floor-staff-unverified")) {
                throw verificationRequired();
            }
            if (d.determinedBy("floor-role-no-clinical-notes")) {
                throw new ApiException(HttpStatus.FORBIDDEN, "read-denied", "Not permitted",
                        "This role cannot read clinical notes.");
            }
            throw patientNotFound();
        } finally {
            t.stop(pepTimer);
        }
    }

    /** IDC-027 AC3: a denial is a decision too; one row per denied read (a patient that does not exist has nothing to log against). */
    private void logDeny(ReadScope scope, ClinicalReadPolicy.Action action, UUID patientId, boolean patientExists, ClinicalReadPolicy.Decision d) {
        if (!patientExists) {
            return;
        }
        recorder.recordDeny(scope.tenantId(), scope.staffId(), scope.breakGlass() ? scope.breakGlassGrantId() : null, patientId, "clinical_" + action.name().toLowerCase() + "_denied",
                d.bundleVersion(), d.policyIds());
    }

    /** The facts of every patient asked for; one that does not exist in the caller's tenant comes back with patientExists=false. */
    private Map<UUID, ClinicalReadPolicy.Facts> facts(ReadScope scope, Collection<UUID> patientIds) {
        return facts(scope, patientIds, null);
    }

    private Map<UUID, ClinicalReadPolicy.Facts> facts(ReadScope scope, Collection<UUID> patientIds, UUID encounterId) {
        probe(scope);
        Map<UUID, ClinicalReadPolicy.Facts> out = new HashMap<>();
        String sql = "SELECT p.id, " + ConsentGateSql.facts("p.id", "p.tenant_id") + ", "
                + "(EXISTS (SELECT 1 FROM appointments rs_a WHERE rs_a.tenant_id = p.tenant_id AND rs_a.doctor_id = ? AND rs_a.patient_id = p.id)"
                + " OR EXISTS (SELECT 1 FROM queue_entries rs_q WHERE rs_q.tenant_id = p.tenant_id AND rs_q.doctor_id = ? AND rs_q.patient_id = p.id)) AS treated "
                + "FROM patients p WHERE p.tenant_id = ? AND p.id = ANY (?)";
        jdbc.query(con -> {
            var ps = con.prepareStatement(sql);
            ps.setObject(1, scope.staffId());
            ps.setObject(2, scope.staffId());
            ps.setObject(3, scope.tenantId());
            ps.setArray(4, con.createArrayOf("uuid", patientIds.toArray()));
            return ps;
        }, rs -> {
            UUID id = rs.getObject("id", UUID.class);
            out.put(id, new ClinicalReadPolicy.Facts(scope.staffId(), scope.role(), scope.staffScope(), true, scope.breakGlassFor(id), id, true,
                    rs.getBoolean("cf_default_deny"), rs.getBoolean("cf_granted"), rs.getBoolean("cf_emergency"), rs.getBoolean("cf_withdrawn"),
                    rs.getBoolean("treated")));
        });
        for (UUID id : patientIds) {
            out.computeIfAbsent(id, k -> new ClinicalReadPolicy.Facts(scope.staffId(), scope.role(), scope.staffScope(), true, scope.breakGlassFor(k), k,
                    false, false, false, false, false, false));
        }
        // IDC-029: the facility's visibility mode, department cells and care team, read now (a policy change applies on the next request)
        Map<UUID, AccessPolicies.ViewFacts> view = access.viewFacts(scope.tenantId(), scope.staffId(), patientIds, encounterId);
        out.replaceAll((id, f) -> {
            AccessPolicies.ViewFacts v = view.get(id);
            return v == null ? f : f.withView(v.visibilityMode(), v.staffHasDepartment(), v.patientHasEncounters(), v.seenInViewerDept(),
                    v.careTeamMember(), v.deptOverride());
        });
        return out;
    }

    private static ApiException verificationRequired() {
        return new ApiException(HttpStatus.FORBIDDEN, "verification-required", "Verification required",
                "Both email and mobile verification must be complete before patient data is reachable.");
    }

    private static ApiException policyUnavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "policy-unavailable", "Policy engine unavailable",
                "The access decision could not be made; nothing was read. Try again.");
    }

    /** No id, name or reason in the body: the same answer for withdrawn, out of scope and missing. */
    public static ApiException patientNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "patient-not-found", "Record not available",
                "The requested patient record was not found.");
    }
}
