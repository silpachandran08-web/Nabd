package com.nabd.hms.platform.api;

/** Per-market compliance switches the platform operators set (master.market_compliance_flags). */
public interface ComplianceFlags {

    /** True only when the market has the flag and it is on; an unknown region or an absent row is off. */
    boolean enabled(String regionCode, String flag);
}
