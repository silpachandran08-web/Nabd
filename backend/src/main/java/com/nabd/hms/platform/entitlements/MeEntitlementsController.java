package com.nabd.hms.platform.entitlements;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** PLT-059: what staff-web needs to hide navigation for modules the clinic does not have, and to show the kill banner. */
@RestController
public class MeEntitlementsController {

    public record ModuleState(String code, boolean enabled) {
    }

    /** tenantStatus (ADM-020, additive): staff-web shows the read-only banner when suspended and the owner's payment banner when overdue.
     *  edition (PHL-032, PHL-056): "pharmacy" or "lab" for a pharmacy-only or lab-only tenant, whose navigation is that module only;
     *  "clinic" for every other facility type. */
    /** exportUntil: end of the 90-day export window after a downgrade (PLT-059); the module stays readable after it. */
    public record ReadOnlyModule(String code, java.time.Instant exportUntil) {
    }

    /** readOnlyModules (PLT-059, additive): modules the plan no longer includes whose data stays readable, with the export window. */
    public record MeEntitlements(List<ModuleState> modules, List<String> killedFeatures, Integer seatLimit, String tenantStatus, String edition,
                                 List<ReadOnlyModule> readOnlyModules) {
    }

    private final PlanEntitlements entitlements;
    private final com.nabd.hms.platform.tenant.TenantLifecycleService lifecycle;
    private final com.nabd.hms.platform.subscriptions.OwnerPlanService plans;

    MeEntitlementsController(PlanEntitlements entitlements, com.nabd.hms.platform.tenant.TenantLifecycleService lifecycle,
                             com.nabd.hms.platform.subscriptions.OwnerPlanService plans) {
        this.entitlements = entitlements;
        this.lifecycle = lifecycle;
        this.plans = plans;
    }

    @GetMapping("/v1/me/entitlements")
    @PreAuthorize("isAuthenticated()")
    public MeEntitlements get() {
        UUID t = PlanEntitlements.currentTenant();
        List<ModuleState> mods = entitlements.modules().entrySet().stream().map(e -> new ModuleState(e.getKey(), e.getValue())).toList();
        List<String> killed = PlanEntitlements.FEATURES.stream().sorted()
                .filter(f -> entitlements.state(t, f) == PlanEntitlements.State.KILLED).toList();
        int seats = entitlements.seatLimit();
        List<ReadOnlyModule> readOnly = plans.readOnlyModules(t).stream()
                .filter(r -> !Boolean.TRUE.equals(entitlements.modules().get(r.code())))
                .map(r -> new ReadOnlyModule(r.code(), r.exportUntil())).toList();
        return new MeEntitlements(mods, killed, seats == Integer.MAX_VALUE ? null : seats, lifecycle.statusOf(t).orElse(null),
                EntitlementGuard.editionOf(entitlements.facilityType(t)), readOnly);
    }
}
