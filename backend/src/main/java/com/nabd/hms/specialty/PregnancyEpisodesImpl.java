package com.nabd.hms.specialty;

import com.nabd.hms.clinical.api.PregnancyEpisodes;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** CLN-056: answers clinical's question "is an episode active" from the episode table (kept apart from GynService, which calls clinical). */
@Component
class PregnancyEpisodesImpl implements PregnancyEpisodes {

    private final GynRepository repo;

    PregnancyEpisodesImpl(GynRepository repo) {
        this.repo = repo;
    }

    @Override
    @Transactional(readOnly = true) // joins the caller's transaction; opens one when called bare (TenancyRulesTest)
    public boolean hasActive(UUID tenantId, UUID patientId) {
        return repo.hasActive(tenantId, patientId);
    }
}
