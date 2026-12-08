package com.nabd.hms.packages;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.packages.api.SpecialtyPackages;
import com.nabd.hms.packages.dto.PackageItemInput;
import com.nabd.hms.packages.dto.PackageWriteRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** CLN-048: packages.api.SpecialtyPackages on the packages module's own create path. */
@Component
class SpecialtyPackagesImpl implements SpecialtyPackages {

    private final PackageCatalogueService catalogue;
    private final PackageRepository repo;

    SpecialtyPackagesImpl(PackageCatalogueService catalogue, PackageRepository repo) {
        this.catalogue = catalogue;
        this.repo = repo;
    }

    @Override
    @Transactional
    public UUID createTemplate(UUID tenantId, UUID staffId, String name, String speciality, int sessions, BigDecimal unitListPrice,
                               BigDecimal packagePrice, int validityDays, UUID chargeHeadId) {
        var created = catalogue.create(tenantId, staffId, new PackageWriteRequest(name, "session", speciality, null, packagePrice, false,
                validityDays, "purchase_date", null, null, null,
                List.of(new PackageItemInput("procedure", name, sessions, unitListPrice, null, chargeHeadId))), null);
        return UUID.fromString(created.id());
    }

    @Override
    @Transactional
    public void requireItemOfPatient(UUID tenantId, UUID patientId, UUID instanceItemId) {
        UUID instanceId = repo.findInstanceIdForItem(tenantId, instanceItemId).orElseThrow(ApiException::notFound);
        var instance = repo.findInstance(tenantId, instanceId).orElseThrow(ApiException::notFound);
        if (!patientId.equals(instance.patientId())) throw ApiException.notFound();
    }
}
