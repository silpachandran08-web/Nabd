package com.nabd.hms.auth.api;

/** IDC-025: how many ended break-glass grants still wait for the owner's review (PLT-013), for the privacy health metrics. */
public interface BreakGlassBacklog {

    /** The bound tenant's count; call inside a tenant transaction. */
    int pendingReviews();
}
