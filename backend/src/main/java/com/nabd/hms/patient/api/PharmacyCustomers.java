package com.nabd.hms.patient.api;

import java.util.List;
import java.util.UUID;

/**
 * PHL-033: what a standalone pharmacy may ask of the patient register: find a customer by phone or name, add a light customer
 * (name and phone), and set the address the H1 register needs. Runs inside the caller's tenant transaction.
 */
public interface PharmacyCustomers {

    /** phone is the stored E.164 number (the caller masks it before it leaves the API); hasAddress says whether an H1 sale can proceed. */
    record Customer(UUID id, String name, String phone, boolean hasAddress) {
    }

    /** Active, consent-gated customers matching a phone fragment (at least 3 digits) or a name fragment (at least 3 letters); empty otherwise. At most limit. */
    List<Customer> search(UUID tenantId, String q, int limit);

    /**
     * Adds a light customer. consentBasis: consent | contract | legal_obligation, stated after the notice was shown.
     * Same phone and same name as an active customer answers that customer (created=false) instead of a second row.
     */
    record Created(Customer customer, boolean created) {
    }

    Created register(UUID tenantId, UUID staffId, String name, String phone, String address, String consentBasis);

    /** 404 when the customer is not an active light pharmacy customer of this clinic. */
    Customer setAddress(UUID tenantId, UUID staffId, UUID customerId, String address);
}
