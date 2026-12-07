package com.nabd.hms.organization.api;

/**
 * HOS-002: implemented (as a Spring bean) by each hospital module that holds records which must be closed before it stops being the
 * system of record: open admissions, unsigned reports. Counted in the current facility's tenant transaction.
 */
public interface HospitalModuleOpenRecords {

    /** One of {@link HospitalModules#CODES}. */
    String module();

    /** Open records of this module that would be split from the partner system. */
    int openCount();
}
