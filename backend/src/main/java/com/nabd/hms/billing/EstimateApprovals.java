package com.nabd.hms.billing;

import com.nabd.hms.billing.api.ApprovedEstimates;
import com.nabd.hms.billing.dto.EstimateDtos.Item;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** CLN-051: {@link ApprovedEstimates} over the FIN-030 tables. RLS scopes the rows to the caller's tenant. */
@Component
class EstimateApprovals implements ApprovedEstimates {

    private final EstimateRepository repo;

    EstimateApprovals(EstimateRepository repo) {
        this.repo = repo;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Approved> approved(UUID tenantId, UUID estimateId) {
        return repo.find(estimateId).filter(e -> Set.of("approved", "partially_approved", "converted").contains(e.status()))
                .map(e -> {
                    List<String> items = repo.items(estimateId).stream().filter(Item::approved).map(Item::description).toList();
                    return new Approved(e.patientId(), items);
                }).filter(a -> !a.itemDescriptions().isEmpty());
    }
}
