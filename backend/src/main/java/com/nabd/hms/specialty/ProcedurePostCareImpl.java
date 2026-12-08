package com.nabd.hms.specialty;

import com.nabd.hms.specialty.api.ProcedurePostCare;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** CLN-048: see {@link ProcedurePostCare}. Joins the caller's transaction (TenancyRulesTest). */
@Service
@Transactional
class ProcedurePostCareImpl implements ProcedurePostCare {

    private final ProcedureRepository repo;

    ProcedurePostCareImpl(ProcedureRepository repo) {
        this.repo = repo;
    }

    @Override
    public Optional<Text> forSession(UUID tenantId, UUID sessionId) {
        return repo.postCare(tenantId, sessionId).filter(r -> r.postCare() != null && !r.postCare().isBlank())
                .map(r -> new Text(r.patientId(), r.queueEntryId(), r.name(), r.postCare()));
    }
}
