package com.nabd.hms.patient.api;

/** PLT-049: other modules ask whether the calling clinic has any unreleased legal hold (tenant, patient or case) before destroying data. */
public interface LegalHolds {

    boolean anyActive();
}
