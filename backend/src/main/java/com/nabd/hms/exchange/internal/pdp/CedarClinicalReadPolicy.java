package com.nabd.hms.exchange.internal.pdp;

import com.cedarpolicy.AuthorizationEngine;
import com.cedarpolicy.model.AuthorizationRequest;
import com.cedarpolicy.model.AuthorizationResponse;
import com.cedarpolicy.model.AuthorizationSuccessResponse;
import com.cedarpolicy.model.entity.Entity;
import com.cedarpolicy.value.CedarList;
import com.cedarpolicy.value.EntityTypeName;
import com.cedarpolicy.value.EntityUID;
import com.cedarpolicy.value.PrimBool;
import com.cedarpolicy.value.PrimString;
import com.cedarpolicy.value.Value;
import com.nabd.hms.exchange.api.ClinicalReadPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * IDC-027: Cedar-backed {@link ClinicalReadPolicy}. Builds a two-entity world (the caller and one patient) from the facts,
 * evaluates the bundle, and returns the determining policy ids. Any failure is a deny (fail closed). The same bean publishes the
 * bundle version to /actuator/info.
 */
@Component
class CedarClinicalReadPolicy implements ClinicalReadPolicy, InfoContributor {

    private static final Logger log = LoggerFactory.getLogger(CedarClinicalReadPolicy.class);

    private final AuthorizationEngine engine;
    private final PolicyBundle bundle;

    CedarClinicalReadPolicy() {
        this.engine = PolicyBundle.engine();
        this.bundle = PolicyBundle.load(engine, "policies");
    }

    /** For tests: a bundle other than the packed one, or an engine that fails. */
    CedarClinicalReadPolicy(AuthorizationEngine engine, PolicyBundle bundle) {
        this.engine = engine;
        this.bundle = bundle;
    }

    @Override
    public String bundleVersion() {
        return bundle.version;
    }

    @Override
    public void contribute(Info.Builder builder) {
        builder.withDetail("policyBundle", Map.of("version", bundle.version, "policies", bundle.names.size()));
    }

    @Override
    public Decision decide(Action action, Facts f) {
        try {
            EntityUID staff = uid("Staff", f.staffId().toString());
            EntityUID patient = uid("Patient", f.patientId().toString());
            Map<String, Value> staffAttrs = new HashMap<>();
            staffAttrs.put("role", new PrimString(f.role()));
            staffAttrs.put("scope", new PrimString(f.scope() == null ? "all_patients" : f.scope()));
            staffAttrs.put("verified", new PrimBool(f.verified()));
            staffAttrs.put("hasDepartment", new PrimBool(f.staffHasDepartment()));
            Map<String, Value> patientAttrs = new HashMap<>();
            patientAttrs.put("exists", new PrimBool(f.patientExists()));
            patientAttrs.put("consentDefaultDeny", new PrimBool(f.consentDefaultDeny()));
            patientAttrs.put("consentGranted", new PrimBool(f.consentGranted()));
            patientAttrs.put("emergencyBasis", new PrimBool(f.emergencyBasis()));
            patientAttrs.put("consentWithdrawn", new PrimBool(f.consentWithdrawn()));
            patientAttrs.put("hasEncounters", new PrimBool(f.patientHasEncounters()));
            patientAttrs.put("seenInViewerDept", new PrimBool(f.seenInViewerDept()));
            patientAttrs.put("careTeam", new PrimBool(f.careTeamMember()));
            patientAttrs.put("deptOverride", new PrimString(f.deptOverride() == null ? "none" : f.deptOverride()));
            patientAttrs.put("treatedBy", new CedarList(new ArrayList<Value>(f.treatedByStaff() ? List.of(staff) : List.of())));
            Set<Entity> entities = Set.of(new Entity(staff, staffAttrs, Set.of()), new Entity(patient, patientAttrs, Set.of()));
            AuthorizationRequest req = new AuthorizationRequest(staff, uid("Action", action.cedarName), patient,
                    Map.of("breakGlass", new PrimBool(f.breakGlass()),
                            "visibilityMode", new PrimString(f.visibilityMode() == null ? Facts.ALL_DEPARTMENTS : f.visibilityMode())));
            AuthorizationResponse r = engine.isAuthorized(req, bundle.policies, entities);
            if (r.type != AuthorizationResponse.SuccessOrFailure.Success || r.success.isEmpty() || !r.success.get().getErrors().isEmpty()) {
                return failClosed("evaluation error: " + r);
            }
            AuthorizationSuccessResponse ok = r.success.get();
            List<String> ids = ok.getReason().stream().map(id -> bundle.names.getOrDefault(id, id)).sorted().toList();
            return new Decision(ok.isAllowed(), ids, bundle.version);
        } catch (Exception | LinkageError e) { // LinkageError: the native library failed to load or crashed the call
            return failClosed(e.toString());
        }
    }

    private Decision failClosed(String why) {
        log.error("clinical read policy decision failed, denying: {}", why); // facts and ids only, never PHI
        return new Decision(false, List.of(ERROR_ID), bundle.version);
    }

    private static EntityUID uid(String type, String id) {
        return EntityTypeName.parse("Nabd::" + type).orElseThrow().of(id);
    }
}
