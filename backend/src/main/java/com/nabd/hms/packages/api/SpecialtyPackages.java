package com.nabd.hms.packages.api;

import java.math.BigDecimal;
import java.util.UUID;

/** CLN-048: how the specialty catalogue sells a procedure as a package and checks a package item before a session redeems it. Runs in the caller's tenant transaction. */
public interface SpecialtyPackages {

    /**
     * A draft package template of {@code sessions} sessions of one procedure item linked to the price-list head {@code chargeHeadId},
     * so the package uses the procedure's charge code and tax class. The price floor and activation rules of the packages module apply.
     */
    UUID createTemplate(UUID tenantId, UUID staffId, String name, String speciality, int sessions, BigDecimal unitListPrice,
                        BigDecimal packagePrice, int validityDays, UUID chargeHeadId);

    /** 404 unless the item belongs to a package of this patient. */
    void requireItemOfPatient(UUID tenantId, UUID patientId, UUID instanceItemId);
}
