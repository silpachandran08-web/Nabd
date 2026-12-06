package com.nabd.hms.clinical;

import com.nabd.hms.shared.persistence.PrimaryOnly;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.nabd.hms.clinical.AllergyModels.AllergyRow;

/**
 * CLN-035 / ADR-13: the RxSafetyService callers get. Asks the Clinical Intelligence service for a line's findings within
 * the budget and falls back to {@link LocalRulesRxSafetyService} on any failure, so a check is never skipped. A line whose
 * allergies include one without a coded id is checked locally (the remote contract matches ids, not free text, and would miss it).
 * Drug interactions (CLN-032) stay local: the remote contract has no interaction kind yet.
 */
@PrimaryOnly // OPS-011: safety read, never from the replica
@Primary
@Component
class CdsRxSafetyService implements RxSafetyService {

    private final LocalRulesRxSafetyService local;
    private final ClinicalIntelligenceClient client;

    CdsRxSafetyService(LocalRulesRxSafetyService local, ClinicalIntelligenceClient client) {
        this.local = local;
        this.client = client;
    }

    @Override
    public List<Finding> checkLine(String drugName, String brandName, DrugCoding.Codes codes, List<AllergyRow> allergies,
                                   PrescriptionRepository.PatientProfile profile, SafetyDictionary dict, LocalDate today) {
        CdsRun run = CdsRun.current();
        boolean tried = false;
        if (client.enabled() && (run == null || !run.remoteFailed()) && allergies.stream().allMatch(CdsRxSafetyService::coded)) {
            tried = true;
            List<String> texts = new ArrayList<>(List.of(drugName));
            if (brandName != null && !brandName.isBlank() && !brandName.trim().equalsIgnoreCase(drugName.trim())) {
                texts.add(brandName.trim());
            }
            Optional<ClinicalIntelligenceClient.Result> r = client.check(texts, codes, allergies, profile, today);
            if (r.isPresent()) {
                if (run != null) {
                    run.remote(r.get().ruleVersions(), r.get().requestHash());
                }
                // remote knowledge can have gaps (unknown drug, older KB): the in-process local rules always run too, so a local
                // allergy, pregnancy or controlled-drug finding never disappears because the remote answered empty (CLN-035 gate #1)
                if (run != null) {
                    run.local(dict.label(), false);
                }
                List<Finding> merged = new ArrayList<>(r.get().findings());
                for (Finding f : local.checkLine(drugName, brandName, codes, allergies, profile, dict, today)) {
                    if (merged.stream().noneMatch(x -> x.kind().equals(f.kind()) && RxSafetyService.sameMatch(x.matched(), f.matched()))) {
                        merged.add(f);
                    }
                }
                return merged;
            }
        }
        if (run != null) {
            run.local(dict.label(), tried);
        }
        return local.checkLine(drugName, brandName, codes, allergies, profile, dict, today);
    }

    @Override
    public List<List<Finding>> checkInteractions(List<RxInteractionRules.Med> draft, List<RxInteractionRules.Med> active, RxInteractionRules.Kb kb) {
        return local.checkInteractions(draft, active, kb);
    }

    private static boolean coded(AllergyRow a) {
        return a.allergenIngredientId() != null || a.allergenClassId() != null;
    }
}
