package com.nabd.hms.organization.api;

import java.util.List;

/**
 * HOS-002: the mode of each hospital module for the calling facility: "off" (no row), "native" (Nabd tables are the record) or
 * "partner" (an external HIS/RIS/PACS is the record). Every hospital module reads it through this port; entitlement code of a module is
 * {@code hospital_<module>} (see {@link #entitlementCode}).
 */
public interface HospitalModules {

    List<String> CODES = List.of("ipd", "ot", "er", "radiology", "bloodbank", "cssd", "dietary", "stores", "mrd", "roster", "ambulance");
    String OFF = "off";
    String NATIVE = "native";
    String PARTNER = "partner";

    /** The plan entitlement code of a hospital module, for example hospital_ipd. */
    static String entitlementCode(String module) {
        return "hospital_" + module;
    }

    /** True for a plan entitlement code of a hospital module (the plan screen may list it; PlanService accepts it). */
    static boolean isEntitlementCode(String code) {
        return code != null && code.startsWith("hospital_") && CODES.contains(code.substring("hospital_".length()));
    }

    /** off, native or partner for the current request's facility; an unknown module code is off. */
    String mode(String module);
}
