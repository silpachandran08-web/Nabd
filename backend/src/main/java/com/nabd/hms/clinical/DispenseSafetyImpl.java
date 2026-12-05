package com.nabd.hms.clinical;

import com.nabd.hms.clinical.api.DispenseSafety;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** PHL-017: DispenseSafety over RxSafetyService, RxInteractionChecker and the region's alert tiers: one rule set for the doctor and the pharmacist. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class DispenseSafetyImpl implements DispenseSafety {

    private final AllergyRepository allergies;
    private final PrescriptionRepository repo;
    private final SafetyDictionaryService dictionaries;
    private final DrugCoding coding;
    private final RxSafetyService safety;
    private final RxInteractionChecker interactions;
    private final AlertTierService alertTiers;
    private final ClinicClock clock;
    private final TenantContext tenant;

    DispenseSafetyImpl(AllergyRepository allergies, PrescriptionRepository repo, SafetyDictionaryService dictionaries, DrugCoding coding,
                       RxSafetyService safety, RxInteractionChecker interactions, AlertTierService alertTiers, ClinicClock clock, TenantContext tenant) {
        this.allergies = allergies;
        this.repo = repo;
        this.dictionaries = dictionaries;
        this.coding = coding;
        this.safety = safety;
        this.interactions = interactions;
        this.alertTiers = alertTiers;
        this.clock = clock;
        this.tenant = tenant;
    }

    @Override
    public List<Alert> check(UUID patientId, UUID prescriptionId, List<Item> items) {
        UUID t = tenant.current();
        SafetyDictionary dict = dictionaries.forTenantRegion(repo.findTenantRegion(t).orElse("IN"));
        List<AllergyModels.AllergyRow> active = allergies.findActiveByPatient(t, patientId);
        PrescriptionRepository.PatientProfile profile = repo.findPatientProfile(t, patientId).orElse(null);
        LocalDate today = clock.today(t);
        AlertTierService.Tiers tiers = alertTiers.forRegion(dict.region());
        List<List<RxSafetyService.Finding>> cross = interactions.check(t, patientId, prescriptionId, items.stream()
                .map(i -> new RxInteractionChecker.Line(i.drugId(), i.drugName(), null)).toList(), today, null).findings();
        List<Alert> out = new ArrayList<>();
        for (int n = 0; n < items.size(); n++) {
            Item i = items.get(n);
            DrugCoding.Codes codes = i.drugId() == null ? null : coding.codes(i.drugId()).orElse(null);
            List<RxSafetyService.Finding> findings = new ArrayList<>(safety.checkLine(i.drugName(), null, codes, active, profile, dict, today));
            findings.addAll(cross.get(n));
            for (RxSafetyService.Finding f : findings.stream().map(tiers::apply).toList()) {
                String code = f.kind() + ":" + f.severity() + (f.matched() == null ? "" : ":" + f.matched().trim().toLowerCase(Locale.ROOT));
                out.add(new Alert(i.ref(), code, f.kind(), f.severity(), f.message(), f.requiresDecision()));
            }
        }
        return out;
    }
}
