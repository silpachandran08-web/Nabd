package com.nabd.hms.identity.link;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.identity.api.ChainDirectoryPeers;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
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

    /** IDC-054: the patient's HIE preferences as the Edge forwards them (the spec's PUT /v1/me/hie-preferences). */
    @Schema(name = "MeHiePreferences")
    record HiePreferences(@NotNull Boolean chainDirectoryOptOut) {
    }

    private final TenantScope tenantScope;
    private final PersonLinkService service;
    private final ChainDirectoryPeers chainDirectory;

    InternalPersonController(TenantScope tenantScope, PersonLinkService service, ChainDirectoryPeers chainDirectory) {
        this.tenantScope = tenantScope;
        this.service = service;
        this.chainDirectory = chainDirectory;
    }

    /** 404 when the patient is not linked to a Nabd Person yet (nothing to opt out of: she cannot be found through the Person graph). */
    @PutMapping("/internal/v1/tenants/{tid}/identity/me/hie-preferences")
    void hiePreferences(@PathVariable UUID tid, @RequestParam String patientRef, @Valid @RequestBody HiePreferences body) {
        if (!InternalCaller.current().mayAct(tid)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
        if (!tenantScope.run(tid, () -> chainDirectory.setOptOut(patientRef, body.chainDirectoryOptOut()))) {
            throw ApiException.notFound();
        }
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
