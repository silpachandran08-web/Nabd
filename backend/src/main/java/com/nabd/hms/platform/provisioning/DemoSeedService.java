package com.nabd.hms.platform.provisioning;

import com.nabd.hms.organization.api.RegionRules;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** ADM-003 seed_demo. Runs inside the step's tenant-bound transaction (ProvisioningStepRunner wraps it in TenantScope). */
@Service
class DemoSeedService {

    private final DemoSeedRepository repo;

    DemoSeedService(DemoSeedRepository repo) {
        this.repo = repo;
    }

    @Transactional
    void seed(UUID tenantId, RegionRules.Region region, String specialty) {
        if (repo.seeded(tenantId)) {
            return;
        }
        List<UUID> doctors = repo.insertDoctors(tenantId, repo.doctorRole(tenantId), specialty == null ? "demo" : specialty.replace('_', ' '));
        repo.insertPatients(tenantId, "+" + region.phoneCountryCode() + "9", region.phoneNsnLength().get(0));
        repo.insertQueue(tenantId, doctors);
    }

    @Transactional
    void delete(UUID tenantId) {
        repo.delete(tenantId);
    }
}
