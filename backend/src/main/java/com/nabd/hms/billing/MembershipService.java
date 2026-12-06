package com.nabd.hms.billing;

import com.nabd.hms.billing.MembershipRepository.EnrolmentRow;
import com.nabd.hms.billing.MembershipRepository.PlanRow;
import com.nabd.hms.billing.api.PackageInvoicing;
import com.nabd.hms.billing.dto.Memberships;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.patient.api.FamilyLinks;
import com.nabd.hms.patient.api.PatientSummaries;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * FIN-031: membership plans and enrolments. A plan is a booking and check-in convenience plan (never a clinical care contract) and cannot be put
 * on sale until the counsel's wording-review reference of the clinic's market is recorded. Enrolling bills the plan price on an invoice of the
 * holder and links the holder and the family members (guardian or active caregiver link to the holder) to the plan's shared entitlements.
 */
@Service
@Transactional
class MembershipService {

    private final MembershipRepository repo;
    private final CheckoutService checkout;
    private final FamilyLinks family;
    private final PatientSummaries patients;
    private final ClinicClock clock;
    private final RegionRules regions;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;

    MembershipService(MembershipRepository repo, CheckoutService checkout, FamilyLinks family, PatientSummaries patients, ClinicClock clock,
                      RegionRules regions, AuditService audit, ActorDirectory actors, EventPublisher events) {
        this.repo = repo;
        this.checkout = checkout;
        this.family = family;
        this.patients = patients;
        this.clock = clock;
        this.regions = regions;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
    }

    Memberships.Plan createPlan(UUID tenantId, UUID staffId, String ip, Memberships.PlanRequest req) {
        List<Memberships.Entitlement> ents = req.entitlements() == null ? List.of() : req.entitlements();
        List<Memberships.MemberDiscount> discs = req.memberDiscounts() == null ? List.of() : req.memberDiscounts();
        Set<String> codes = new HashSet<>();
        for (Memberships.Entitlement e : ents) {
            if (e.total() < 1 || !codes.add(e.code().trim().toUpperCase())) throw invalidEntitlement("Each included entitlement needs a unique code and at least one unit.");
        }
        for (Memberships.MemberDiscount d : discs) {
            if (d.percent() == null || d.percent().signum() <= 0 || d.percent().compareTo(BigDecimal.valueOf(100)) > 0) {
                throw invalidEntitlement("A member discount is a percentage above 0 and up to 100.");
            }
        }
        if (ents.isEmpty() && discs.isEmpty()) throw invalidEntitlement("A plan needs an included entitlement or a member discount.");
        if (req.priceMinor() < 0 || req.maxMembers() < 1 || req.maxMembers() > 20) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "The price cannot be negative and a plan has 1 to 20 members.");
        }
        UUID id = repo.insertPlan(tenantId, staffId, req, currency(tenantId));
        record(tenantId, staffId, ip, "billing.membership_plan_created", "membership_plan", id, Map.of("name", req.name().trim(), "period", req.period()));
        return toPlan(repo.findPlan(tenantId, id).orElseThrow());
    }

    @Transactional(readOnly = true)
    Memberships.PlanList plans(UUID tenantId) {
        return new Memberships.PlanList(repo.listPlans(tenantId).stream().map(MembershipService::toPlan).toList());
    }

    Memberships.Plan putOnSale(UUID tenantId, UUID staffId, String ip, UUID planId, Memberships.OnSaleRequest req) {
        PlanRow plan = repo.findPlan(tenantId, planId).orElseThrow(ApiException::notFound);
        String ref = req.wordingReviewRef() == null ? "" : req.wordingReviewRef().trim();
        if (ref.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "wording-review-required", "Wording review required",
                    "Record counsel's wording review for your market before the plan goes on sale.", Map.of("code", "WORDING_REVIEW_REQUIRED"));
        }
        if (repo.putOnSale(tenantId, planId, ref)) {
            record(tenantId, staffId, ip, "billing.membership_plan_on_sale", "membership_plan", planId, Map.of("wordingReviewRef", ref));
        }
        return toPlan(repo.findPlan(tenantId, plan.id()).orElseThrow());
    }

    Memberships.Enrolment enrol(UUID tenantId, UUID staffId, String ip, Memberships.EnrolRequest req) {
        PlanRow plan = repo.findPlan(tenantId, req.planId()).orElseThrow(ApiException::notFound);
        if (!"on_sale".equals(plan.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "plan-not-on-sale", "Plan not on sale", "This plan is not on sale.", Map.of("code", "PLAN_NOT_ON_SALE"));
        }
        if (patients.find(req.holderPatientId()).isEmpty()) throw ApiException.notFound("Patient not found.");
        Set<UUID> members = new LinkedHashSet<>();
        members.add(req.holderPatientId());
        if (req.memberPatientIds() != null) members.addAll(req.memberPatientIds());
        if (members.size() > plan.maxMembers()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "max-members", "Too many members",
                    "This plan covers up to " + plan.maxMembers() + " members.", Map.of("code", "MAX_MEMBERS"));
        }
        for (UUID m : members) {
            if (!m.equals(req.holderPatientId()) && !family.linked(req.holderPatientId(), m)) { // also false for an unknown or inactive patient: one answer
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "not-family-linked", "Not a linked family member",
                        "Only patients linked to the plan holder as family can be members.", Map.of("code", "NOT_FAMILY_LINKED"));
            }
        }
        LocalDate start = clock.today(tenantId);
        LocalDate end = ("monthly".equals(plan.period()) ? start.plusMonths(1) : start.plusYears(1)).minusDays(1);
        UUID id = repo.insertEnrolment(tenantId, plan.id(), req.holderPatientId(), start, end);
        for (UUID m : members) repo.insertMember(tenantId, id, m);

        BigDecimal rate = regions.region(clock.region(tenantId)).standardTaxRate();
        var issued = checkout.sellPackageComponents(tenantId, staffId, req.holderPatientId(), false, List.of(new PackageInvoicing.Component(
                "MEMBERSHIP", plan.name(), 1, plan.priceMinor(), plan.priceMinor(), null, rate == null ? BigDecimal.ZERO : rate)));
        repo.setInvoice(tenantId, id, issued.invoiceId());
        record(tenantId, staffId, ip, "billing.membership_enrolled", "membership_enrolment", id, Map.of("planId", plan.id(), "memberCount", members.size()));
        events.publish(tenantId, DomainEventType.BILLING_MEMBERSHIP_ENROLLED, id, Map.of("enrolmentId", id, "planId", plan.id(), "memberCount", members.size()));
        return toEnrolment(repo.findEnrolment(tenantId, id).orElseThrow(), new ArrayList<>(members));
    }

    @Transactional(readOnly = true)
    Memberships.Usage usage(UUID tenantId, UUID enrolmentId) {
        EnrolmentRow e = repo.findEnrolment(tenantId, enrolmentId).orElseThrow(ApiException::notFound);
        PlanRow plan = repo.findPlan(tenantId, e.planId()).orElseThrow();
        Map<String, Map<UUID, Integer>> used = repo.usage(tenantId, enrolmentId);
        List<UUID> members = repo.memberIds(tenantId, enrolmentId);
        List<Memberships.EntitlementUsage> out = new ArrayList<>();
        for (Memberships.Entitlement ent : plan.entitlements()) {
            Map<UUID, Integer> by = used.getOrDefault(ent.code(), Map.of());
            int sum = by.values().stream().mapToInt(Integer::intValue).sum();
            out.add(new Memberships.EntitlementUsage(ent.code(), sum, ent.total(), sum >= ent.total(),
                    members.stream().map(m -> new Memberships.ByMember(m, by.getOrDefault(m, 0))).toList()));
        }
        return new Memberships.Usage(e.id(), e.status(), e.periodEnd(), out);
    }

    private String currency(UUID tenantId) {
        return regions.region(clock.region(tenantId)).currency();
    }

    private static ApiException invalidEntitlement(String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-entitlement", "Invalid entitlement", detail, Map.of("code", "INVALID_ENTITLEMENT"));
    }

    private static Memberships.Plan toPlan(PlanRow p) {
        return new Memberships.Plan(p.id(), p.name(), p.period(), p.priceMinor(), p.currency(), p.entitlements(), p.discounts(), p.maxMembers(), p.status(),
                p.wordingReviewRef());
    }

    private Memberships.Enrolment toEnrolment(EnrolmentRow e, List<UUID> members) {
        return new Memberships.Enrolment(e.id(), e.planId(), e.holderPatientId(), members, e.periodStart(), e.periodEnd(), e.status(), e.invoiceId());
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, String entity, UUID id, Map<String, Object> after) {
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElse(new ActorDirectory.Actor(staffId, "Unknown", "Unknown", false));
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, action, entity, id, null, after);
    }
}
