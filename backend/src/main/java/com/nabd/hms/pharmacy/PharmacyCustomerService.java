package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PharmacyCustomers;
import com.nabd.hms.pharmacy.dto.CustomerDtos;
import com.nabd.hms.pharmacy.dto.PrescriberDtos;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * PHL-033: a standalone pharmacy's light customer list (patients registered through the patient module's PharmacyCustomers port;
 * their bills are read here) and its directory of local prescribers. Phones leave this class masked; audit rows carry ids and flags only.
 */
@Service
public class PharmacyCustomerService {

    static final int SEARCH_LIMIT = 8;
    static final int PRESCRIBER_LIMIT = 30;

    private final PharmacyCustomers customers;
    private final PharmacyCustomerRepository purchases;
    private final OutsidePrescriberRepository prescribers;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final TenantContext tenant;

    PharmacyCustomerService(PharmacyCustomers customers, PharmacyCustomerRepository purchases, OutsidePrescriberRepository prescribers,
                            AuditService audit, ActorDirectory actors, TenantContext tenant) {
        this.customers = customers;
        this.purchases = purchases;
        this.prescribers = prescribers;
        this.audit = audit;
        this.actors = actors;
        this.tenant = tenant;
    }

    /** Last 4 digits only: "+91 98765 43210" -> "******3210". */
    static String maskPhone(String phone) {
        if (phone == null) return null;
        String d = phone.replaceAll("\\D", "");
        return d.length() <= 4 ? "****" : "******" + d.substring(d.length() - 4);
    }

    @Transactional(readOnly = true)
    public List<CustomerDtos.Customer> search(String q) {
        UUID t = tenant.current();
        List<PharmacyCustomers.Customer> hits = customers.search(t, q, SEARCH_LIMIT);
        Map<UUID, List<CustomerDtos.Purchase>> last = purchases.lastPurchases(t, hits.stream().map(PharmacyCustomers.Customer::id).toList());
        return hits.stream().map(c -> view(c, last.getOrDefault(c.id(), List.of()))).toList();
    }

    @Transactional
    public CustomerDtos.Created create(UUID staffId, String ip, CustomerDtos.CreateRequest req) {
        if (!Boolean.TRUE.equals(req.noticeShown())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                    "noticeShown: show the customer the privacy notice before adding them.");
        }
        UUID t = tenant.current();
        PharmacyCustomers.Created c = customers.register(t, staffId, req.name(), req.phone(), req.address(), req.consentBasis());
        List<CustomerDtos.Purchase> last = c.created() ? List.of() : purchases.lastPurchases(t, List.of(c.customer().id())).getOrDefault(c.customer().id(), List.of());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("created", c.created());
        after.put("consentBasis", req.consentBasis());
        audit(t, staffId, ip, "pharmacy.customer.added", c.customer().id(), after);
        return new CustomerDtos.Created(view(c.customer(), last), c.created());
    }

    @Transactional
    public CustomerDtos.Customer setAddress(UUID staffId, String ip, UUID customerId, CustomerDtos.AddressRequest req) {
        UUID t = tenant.current();
        PharmacyCustomers.Customer c = customers.setAddress(t, staffId, customerId, req.address());
        audit(t, staffId, ip, "pharmacy.customer.address_set", customerId, Map.of("hasAddress", true));
        return view(c, purchases.lastPurchases(t, List.of(customerId)).getOrDefault(customerId, List.of()));
    }

    @Transactional(readOnly = true)
    public List<PrescriberDtos.Entry> prescribers(String q) {
        return prescribers.search(tenant.current(), q, PRESCRIBER_LIMIT);
    }

    @Transactional
    public PrescriberDtos.Entry patchPrescriber(UUID staffId, String ip, UUID id, PrescriberDtos.PatchRequest req) {
        UUID t = tenant.current();
        prescribers.find(t, id).orElseThrow(ApiException::notFound);
        prescribers.update(t, id, req.name() == null ? null : req.name().strip(), req.council(), req.clinicName(), req.phone());
        audit(t, staffId, ip, "pharmacy.prescriber.updated", id, Map.of("name", req.name() != null, "council", req.council() != null,
                "clinicName", req.clinicName() != null, "phone", req.phone() != null));
        return prescribers.find(t, id).orElseThrow(ApiException::notFound);
    }

    private static CustomerDtos.Customer view(PharmacyCustomers.Customer c, List<CustomerDtos.Purchase> last) {
        return new CustomerDtos.Customer(c.id(), c.name(), maskPhone(c.phone()), c.hasAddress(), last);
    }

    private void audit(UUID t, UUID staffId, String ip, String action, UUID entityId, Map<String, Object> after) {
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, action, action.startsWith("pharmacy.prescriber") ? "outside_prescriber" : "pharmacy_customer",
                entityId, null, after);
    }

    /** The key a paper prescription's registration number is stored under. */
    static String regKey(String regNo) {
        return regNo.strip().toUpperCase(Locale.ROOT);
    }
}
