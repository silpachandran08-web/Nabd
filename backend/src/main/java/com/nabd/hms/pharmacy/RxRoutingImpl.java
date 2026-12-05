package com.nabd.hms.pharmacy;

import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.pharmacy.api.RxRouting;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional(propagation = Propagation.MANDATORY)
class RxRoutingImpl implements RxRouting {

    private final PharmacyRepository settings;
    private final PharmacyWorklistRepository worklist;
    private final TenantContext tenant;
    private final EventPublisher events;

    RxRoutingImpl(PharmacyRepository settings, PharmacyWorklistRepository worklist, TenantContext tenant, EventPublisher events) {
        this.settings = settings;
        this.worklist = worklist;
        this.tenant = tenant;
        this.events = events;
    }

    @Override
    public String mode() {
        return settings.findMode(tenant.current()).orElse("external");
    }

    @Override
    public Set<String> stockedKeys(Collection<String> drugIds, Collection<String> names) {
        String[] ids = drugIds.stream().filter(java.util.Objects::nonNull).distinct().toArray(String[]::new);
        String[] nm = names.stream().filter(java.util.Objects::nonNull).map(n -> n.strip().toLowerCase()).distinct().toArray(String[]::new);
        Set<String> out = new HashSet<>();
        // PHL-018's rule: a coded drug or the (case-insensitive, trimmed) name; the key is the drug id or the lowered name
        worklist.inHouseItems(tenant.current(), ids, nm).forEach(i -> {
            if (i.drugId() != null) out.add(i.drugId());
            out.add(i.name().strip().toLowerCase());
        });
        return out;
    }

    @Override
    public boolean withdrawFromQueue(UUID prescriptionId) {
        UUID t = tenant.current();
        return worklist.findByPrescription(t, prescriptionId)
                .filter(e -> Arrays.asList(PharmacyWorklistRepository.OPEN).contains(e.status()))
                .map(e -> {
                    worklist.setStatus(t, e.id(), "cancelled");
                    events.publish(t, DomainEventType.PHARMACY_WORKLIST_STATUS_CHANGED, e.id(), Map.of("entryId", e.id(), "status", "cancelled"));
                    return true;
                }).orElse(false);
    }
}
