package com.nabd.hms.common;

/**
 * PLG-LIVE: the hard go-live gate. Where the clinic's region asks for it, a self-serve clinic cannot switch on controlled-drug
 * registers or the national health-exchange link until a Nabd operator has verified the registration behind them (its own
 * format-valid claim is not enough). Clinics onboarded by an operator, and regions that do not ask, always pass. Implemented by
 * platform (master.tenant_verifications is its table); runs in the caller's tenant transaction.
 */
public interface OperatorVerification {

    /** What is being switched on; each needs its own verified registration. */
    enum Need {
        /** controlled-drug registers: a verified drug licence */
        CONTROLLED_DRUGS,
        /** the national health-exchange link: a verified clinician or establishment registration */
        HEALTH_EXCHANGE
    }

    /** @throws ApiException 403 VERIFICATION_REQUIRED until an operator has verified the registration */
    void require(Need need);

    /** IN4-O10: the same check without throwing, for a caller that records the finding instead of refusing (an offline sale already handed over). */
    boolean isVerified(Need need);
}
