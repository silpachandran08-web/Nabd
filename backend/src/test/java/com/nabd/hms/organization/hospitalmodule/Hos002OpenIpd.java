package com.nabd.hms.organization.hospitalmodule;

import com.nabd.hms.organization.api.HospitalModuleOpenRecords;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/** Test-only stand-in for the IPD module's open admissions (HOS-002). */
@Component
public class Hos002OpenIpd implements HospitalModuleOpenRecords {
    static final AtomicInteger OPEN = new AtomicInteger();

    @Override
    public String module() {
        return "ipd";
    }

    @Override
    public int openCount() {
        return OPEN.get();
    }
}
