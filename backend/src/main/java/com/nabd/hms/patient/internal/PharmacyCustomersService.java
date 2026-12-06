package com.nabd.hms.patient.internal;

import com.nabd.hms.patient.PatientService;
import com.nabd.hms.patient.api.PharmacyCustomers;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** PHL-033: patient.api.PharmacyCustomers over PatientService, so a counter customer passes the same gates as the registration desk. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class PharmacyCustomersService implements PharmacyCustomers {

    private final PatientService patients;

    PharmacyCustomersService(PatientService patients) {
        this.patients = patients;
    }

    @Override
    public List<Customer> search(UUID tenantId, String q, int limit) {
        return patients.pharmacyCustomerSearch(tenantId, q, limit);
    }

    @Override
    public Created register(UUID tenantId, UUID staffId, String name, String phone, String address, String consentBasis) {
        return patients.registerPharmacyCustomer(tenantId, staffId, name, phone, address, consentBasis);
    }

    @Override
    public Customer setAddress(UUID tenantId, UUID staffId, UUID customerId, String address) {
        return patients.setPharmacyCustomerAddress(tenantId, staffId, customerId, address);
    }
}
