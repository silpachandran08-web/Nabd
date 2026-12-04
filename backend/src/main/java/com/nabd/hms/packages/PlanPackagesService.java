package com.nabd.hms.packages;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.packages.PackageModels.InstanceItemRow;
import com.nabd.hms.packages.api.PlanPackages;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** CLN-051: {@link PlanPackages}. Price 0 and no invoice: the plan's estimate carries the money. */
@Service
class PlanPackagesService implements PlanPackages {

    /** shortcut: a plan package is valid 45 days per session (the missed-adjustment window), not configurable; revisit if clinics ask. */
    private static final int DAYS_PER_SESSION = 45;
    private static final int GRACE_DAYS = 7;

    private final PackageRepository repo;
    private final ClinicClock clock;

    PlanPackagesService(PackageRepository repo, ClinicClock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    @Override
    @Transactional
    public Created createBookable(UUID tenantId, UUID staffId, UUID patientId, String packageName, List<String> itemNames) {
        int days = itemNames.size() * DAYS_PER_SESSION;
        UUID packageId = repo.insertPackage(tenantId, staffId, packageName, "session", "dental", null, BigDecimal.ZERO, false, days,
                "purchase_date", GRACE_DAYS, null);
        LocalDate today = clock.today(tenantId);
        UUID instanceId = UUID.randomUUID();
        repo.insertInstance(instanceId, tenantId, packageId, patientId, null, packageName, BigDecimal.ZERO, BigDecimal.ZERO, "purchase_date",
                days, today, today.plusDays(days), GRACE_DAYS, staffId, false);
        List<UUID> ids = new ArrayList<>();
        for (String name : itemNames) {
            UUID id = UUID.randomUUID();
            repo.insertInstanceItem(id, tenantId, instanceId, "service_session", name, 1, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    null, null, null, null);
            ids.add(id);
        }
        repo.insertEvent(tenantId, instanceId, "sold", packageName + " · treatment plan", null, staffId);
        return new Created(instanceId, ids);
    }

    @Override
    @Transactional(readOnly = true)
    public List<UUID> itemIds(UUID tenantId, UUID patientId, UUID instanceId) {
        if (!repo.findInstance(tenantId, instanceId).filter(i -> i.patientId().equals(patientId)).isPresent()) throw ApiException.notFound();
        return repo.listInstanceItems(tenantId, instanceId).stream().filter(i -> !"take_home_product".equals(i.itemType()))
                .sorted(Comparator.comparing(InstanceItemRow::name).thenComparing(InstanceItemRow::id)).map(InstanceItemRow::id).toList();
    }
}
