package com.nabd.hms.identity.link;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.InternalCaller;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * IDC-033: the Patient Access Edge's read of "my Nabd identities" (the spec's GET /v1/me/persons: core has no patient session, the Edge
 * holds it, so the Edge asks here for the patient it authenticated). Facility names only, never record contents.
 */
@RestController
class InternalPersonController {

    @Schema(name = "MePersonFacility")
    record Facility(String name) {
    }

    @Schema(name = "MePerson")
    record Person(String personRef, String name, String relation, List<Facility> facilities) {
    }

    private final TenantScope tenantScope;
    private final PersonLinkService service;

    InternalPersonController(TenantScope tenantScope, PersonLinkService service) {
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @GetMapping("/internal/v1/tenants/{tid}/identity/me/persons")
    List<Person> persons(@PathVariable UUID tid, @RequestParam String patientRef) {
        if (!InternalCaller.current().mayAct(tid)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
        return tenantScope.run(tid, () -> service.myPersons(patientRef)).stream()
                .map(m -> new Person(m.personRef(), m.name(), m.relation(), m.facilities().stream().map(Facility::new).toList())).toList();
    }
}
