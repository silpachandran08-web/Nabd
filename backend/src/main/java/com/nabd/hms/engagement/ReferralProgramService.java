package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.common.VisitCompletedListener;
import com.nabd.hms.engagement.api.ReferralRewards;
import com.nabd.hms.engagement.dto.ReferralProgramSettingsRequest;
import com.nabd.hms.engagement.dto.ReferralProgramSettingsResponse;
import com.nabd.hms.engagement.dto.ReferralRewardsPage;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.iam.api.StaffLicenceSync;
import com.nabd.hms.patient.api.FamilyLinks;
import com.nabd.hms.patient.api.PatientDemographics;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.patient.api.PatientRefs;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * COM-059 (FRD PAT-25): a patient's personal referral code, the attribution of a new patient who arrives with it, and the reward decision once
 * the friend's first visit is paid. No cash exists: the reward type is a clinic credit (discount, add-on or wallet credit) and billing, which owns
 * money, issues it (engagement.api.ReferralRewards). Self-referral (same person, same phone, family link) and staff are refused; a referrer earns at most
 * the clinic's monthly cap (default 5) and a capped row stays capped. The programme is off until the owner turns it on; a region that requires it also needs the advertising-permit
 * acknowledgement. Nothing here sends a message on its own (DEC-12): the patient asks for the code in chat.
 */
@Service
class ReferralProgramService implements VisitCompletedListener, ReferralRewards {

    static final Set<String> REWARD_TYPES = Set.of("discount", "addon", "wallet_credit");
    static final List<String> REWARD_TYPE_LIST = List.of("discount", "addon", "wallet_credit");
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O/1/I
    private static final int CODE_LENGTH = 7;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ReferralProgramRepository repo;
    private final ClinicClock clock;
    private final TenantContext tenant;
    private final TenantScope scope;
    private final PatientRefs refs;
    private final FamilyLinks families;
    private final StaffLicenceSync staff;
    private final PatientDemographics patients;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;
    private final RegionRules regions;

    ReferralProgramService(ReferralProgramRepository repo, ClinicClock clock, TenantContext tenant, TenantScope scope, PatientRefs refs, FamilyLinks families,
                    StaffLicenceSync staff, PatientDemographics patients, ActorDirectory actors, AuditService audit, EventPublisher events, RegionRules regions) {
        this.repo = repo;
        this.clock = clock;
        this.tenant = tenant;
        this.scope = scope;
        this.refs = refs;
        this.families = families;
        this.staff = staff;
        this.patients = patients;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
        this.regions = regions;
    }

    // ---- owner settings ----------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public ReferralProgramSettingsResponse get() {
        UUID t = tenant.current();
        return view(t, repo.settings(t));
    }

    @Transactional
    public ReferralProgramSettingsResponse put(UUID staffId, ReferralProgramSettingsRequest req) {
        UUID t = tenant.current();
        String type = req.rewardType() == null || req.rewardType().isBlank() ? null : req.rewardType().trim().toLowerCase(Locale.ROOT);
        if (type != null && !REWARD_TYPES.contains(type)) {
            throw unprocessable("CASH_NOT_ALLOWED", "Cash is not allowed", "Referral rewards are clinic credit only: a discount, a free add-on or wallet credit. Cash payouts to anyone are not possible.");
        }
        int cap = req.monthlyCap() == null ? 5 : req.monthlyCap();
        int expiry = req.expiryDays() == null ? 90 : req.expiryDays();
        if (cap < 1 || cap > 50 || expiry < 1 || expiry > 365) {
            throw unprocessable("INVALID_REFERRAL_SETTINGS", "Invalid referral settings", "The monthly cap is 1 to 50 and the reward expires after 1 to 365 days.");
        }
        String addon = req.addonChargeCode() == null || req.addonChargeCode().isBlank() ? null : req.addonChargeCode().trim();
        Long amount = "addon".equals(type) ? null : req.amountMinor();
        if (amount != null && (amount <= 0 || amount > 100_000_000L)) {
            throw unprocessable("INVALID_REFERRAL_SETTINGS", "Invalid referral settings", "The credit amount must be more than zero.");
        }
        if (!"addon".equals(type)) addon = null;
        if (req.enabled()) {
            if (type == null) throw unprocessable("REWARD_TYPE_REQUIRED", "Reward type required", "Choose the reward before turning the programme on.");
            if ("addon".equals(type) ? addon == null : amount == null) {
                throw unprocessable("REWARD_VALUE_REQUIRED", "Reward value required", "addon".equals(type) ? "Name the add-on that is given free." : "Set the credit amount.");
            }
        }
        ReferralProgramRepository.Settings before = repo.settings(t);
        boolean ksa = ksa(t);
        Instant ack = before.permitAckAt();
        if (req.enabled() && ksa && ack == null) {
            if (!Boolean.TRUE.equals(req.advertisingPermitAcknowledged())) {
                throw unprocessable("ADVERTISING_PERMIT_REQUIRED", "Advertising permit needed", "Healthcare promotions in Saudi Arabia may need an advertising permit. Confirm you hold it before turning the programme on.");
            }
            ack = clock.now(); // the server's time, never the client's
        }
        ReferralProgramRepository.Settings next = new ReferralProgramRepository.Settings(req.enabled(), type, amount, addon, cap, expiry, ack);
        repo.upsert(t, staffId, next);
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow();
        audit.record(t, "staff", staffId, actor.name(), actor.role(), null, "referral_program.updated", "referral_program", t,
                Map.of("enabled", before.enabled(), "rewardType", String.valueOf(before.rewardType()), "monthlyCap", before.monthlyCap(), "expiryDays", before.expiryDays()),
                Map.of("enabled", next.enabled(), "rewardType", String.valueOf(next.rewardType()), "monthlyCap", next.monthlyCap(), "expiryDays", next.expiryDays()));
        return view(t, next);
    }

    @Transactional(readOnly = true)
    public ReferralRewardsPage rows(int limit, int offset) {
        UUID t = tenant.current();
        int n = Math.max(1, Math.min(limit, 100));
        List<ReferralRewardsPage.Row> out = repo.rows(t, n, Math.max(0, offset)).stream().map(r -> new ReferralRewardsPage.Row(r.id(),
                patients.find(r.referrerPatientId()).map(PatientDemographics.Demographics::name).orElse(null), r.code(), r.status(),
                "capped".equals(r.status()) ? "MONTHLY_CAP_REACHED" : null, r.createdAt(), r.qualifiedAt())).toList();
        return new ReferralRewardsPage(out, repo.total(t));
    }

    // ---- the chat edge ----------------------------------------------------------------------------------------------------

    record CodeLink(String code, String link) {
    }

    /** Get or create the patient's code (idempotent). 403 PROGRAMME_OFF while the programme is off. */
    public CodeLink codeFor(UUID tenantId, String patientRef) {
        return scope.run(tenantId, () -> {
            requireOn(tenantId);
            UUID patient = refs.patientIdFor(patientRef).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "Unknown patient."));
            String code = repo.codeOf(tenantId, patient).orElseGet(() -> create(tenantId, patient));
            String number = repo.whatsappNumber(tenantId);
            return new CodeLink(code, number == null ? null : "https://wa.me/" + number + "?text=REF-" + code);
        });
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's TenantScope.run
    private String create(UUID tenantId, UUID patient) {
        for (int attempt = 0; attempt < 8; attempt++) {
            StringBuilder b = new StringBuilder(CODE_LENGTH);
            for (int i = 0; i < CODE_LENGTH; i++) b.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            if (repo.insertCode(tenantId, patient, b.toString())) return b.toString();
            Optional<String> raced = repo.codeOf(tenantId, patient); // a parallel call made it first
            if (raced.isPresent()) return raced.get();
        }
        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "try-again", "Try again", "Could not make a code just now.");
    }

    /** A new patient arrived with a code: 404 CODE_NOT_FOUND, 422 SELF_REFERRAL (same person, phone or family) or STAFF_NOT_ELIGIBLE or NOT_NEW_PATIENT. Idempotent per referred patient. */
    public UUID attribute(UUID tenantId, String rawCode, String newPatientRef) {
        return scope.run(tenantId, () -> {
            requireOn(tenantId);
            String code = rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.ROOT);
            ReferralProgramRepository.Code c = repo.byCode(tenantId, code).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CODE_NOT_FOUND", "Code not found", "No such referral code.", Map.of("code", "CODE_NOT_FOUND")));
            UUID referred = refs.patientIdFor(newPatientRef).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "Unknown patient."));
            Optional<UUID> existing = repo.attributionOf(tenantId, referred);
            if (existing.isPresent()) return existing.get(); // a repeated call, or the patient was already referred: the first attribution stands
            String why = ineligible(c.patientId(), referred);
            if (why != null) {
                audit.record(tenantId, "system", null, "Referral", "System", null, "referral.attribution_rejected", "referral_code", c.id(), null, Map.of("reason", why));
                throw unprocessable(why, why.equals("SELF_REFERRAL") ? "Self-referral" : why.equals("STAFF_NOT_ELIGIBLE") ? "Staff not eligible" : "Not a new patient",
                        why.equals("SELF_REFERRAL") ? "A patient cannot refer themselves or their own family." : why.equals("STAFF_NOT_ELIGIBLE") ? "Staff do not take part in the referral programme." : "Only a new patient can be referred.");
            }
            UUID id = repo.insertAttribution(tenantId, c.id(), referred).orElseGet(() -> repo.attributionOf(tenantId, referred).orElseThrow());
            audit.record(tenantId, "system", null, "Referral", "System", null, "referral.attributed", "referral_attribution", id, null, Map.of("codeId", c.id().toString()));
            return id;
        });
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's TenantScope.run
    private String ineligible(UUID referrer, UUID referred) {
        if (referrer.equals(referred) || families.linked(referrer, referred)) return "SELF_REFERRAL";
        Optional<String> a = families.contactPhone(referrer);
        Optional<String> b = families.contactPhone(referred);
        if (a.isPresent() && a.equals(b)) return "SELF_REFERRAL";
        if (a.filter(staff::isStaffPhone).isPresent() || b.filter(staff::isStaffPhone).isPresent()) return "STAFF_NOT_ELIGIBLE";
        if (repo.hasCompletedVisit(tenant.current(), referred)) return "NOT_NEW_PATIENT";
        return null;
    }

    // ---- the first visit and the reward decision ------------------------------------------------------------------------------

    /** visit.completed.v1: remember the referred patient's first completed visit. Whether it is paid is billing's to say (ReferralRewards.waiting). */
    @Override
    @Transactional
    public void onVisitCompleted(UUID entryId) {
        UUID t = tenant.current();
        repo.completedVisitPatient(t, entryId).ifPresent(p -> repo.setFirstVisit(t, p, entryId));
    }

    @Override
    @Transactional(readOnly = true)
    public List<Waiting> waiting(int limit) {
        UUID t = tenant.current();
        if (!repo.settings(t).enabled()) return List.of();
        return repo.waiting(t, Math.max(1, Math.min(limit, 500))).stream().map(w -> new Waiting(w[0], w[1])).toList();
    }

    @Override
    @Transactional
    public Optional<Reward> qualify(UUID attributionId) {
        UUID t = tenant.current();
        ReferralProgramRepository.Settings s = repo.settings(t);
        if (!s.enabled() || s.rewardType() == null) return Optional.empty();
        Optional<ReferralProgramRepository.Attribution> found = repo.lock(t, attributionId);
        if (found.isEmpty() || !"pending".equals(found.get().status())) return Optional.empty(); // decided already: a repeated sweep does nothing
        ReferralProgramRepository.Attribution a = found.get();
        LocalDate first = clock.today(t).withDayOfMonth(1);
        int decided = repo.decidedBetween(t, a.referrerPatientId(), clock.dayStart(t, first), clock.dayStart(t, first.plusMonths(1)));
        if (decided >= s.monthlyCap()) {
            repo.capped(a.id());
            audit.record(t, "system", null, "Referral", "System", null, "referral.capped", "referral_attribution", a.id(), null, Map.of("monthlyCap", s.monthlyCap()));
            return Optional.empty();
        }
        Instant now = clock.now();
        repo.qualified(a.id(), now);
        Instant expires = now.plus(Duration.ofDays(s.expiryDays()));
        Map<String, Object> data = new HashMap<>();
        data.put("attributionId", a.id().toString());
        data.put("referrerPatientId", a.referrerPatientId().toString());
        data.put("rewardType", s.rewardType());
        if (s.amountMinor() != null) data.put("amountMinor", s.amountMinor());
        if (s.addonChargeCode() != null) data.put("addonChargeCode", s.addonChargeCode());
        data.put("expiresAt", expires.toString());
        events.publish(t, DomainEventType.ENGAGEMENT_REFERRAL_QUALIFIED, a.id(), data);
        audit.record(t, "system", null, "Referral", "System", null, "referral.qualified", "referral_attribution", a.id(), null, Map.of("rewardType", s.rewardType()));
        return Optional.of(new Reward(a.id(), a.referrerPatientId(), s.rewardType(), s.amountMinor(), s.addonChargeCode(), expires));
    }

    @Override
    @Transactional
    public void rewarded(UUID attributionId, UUID rewardRef) {
        UUID t = tenant.current();
        if (repo.rewarded(t, attributionId, rewardRef, clock.now())) {
            audit.record(t, "system", null, "Referral", "System", null, "referral.rewarded", "referral_attribution", attributionId, null, Map.of("rewardRef", rewardRef.toString()));
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------------

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's TenantScope.run
    private void requireOn(UUID tenantId) {
        if (!repo.settings(tenantId).enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PROGRAMME_OFF", "Referral programme is off", "This clinic does not run a referral programme.", Map.of("code", "PROGRAMME_OFF"));
        }
    }

    private boolean ksa(UUID tenantId) { // the region's own flag (regions.advertising_permit_required), never a region code
        String code = clock.region(tenantId);
        return regions.region(code == null ? "IN" : code).advertisingPermitRequired();
    }

    private ReferralProgramSettingsResponse view(UUID t, ReferralProgramRepository.Settings s) {
        RegionRules.Region region = regions.region(clock.region(t) == null ? "IN" : clock.region(t));
        return new ReferralProgramSettingsResponse(s.enabled(), s.rewardType(), s.amountMinor(), s.addonChargeCode(), s.monthlyCap(), s.expiryDays(), ksa(t), s.permitAckAt(), REWARD_TYPE_LIST,
                region.currency(), region.minorUnits());
    }

    private static ApiException unprocessable(String code, String title, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code, title, detail, Map.of("code", code));
    }
}
