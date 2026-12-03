package com.nabd.hms.clinical.templates;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** CLN-011: smart phrases. Reads clinical:view; writes clinical:edit, and a clinic phrase also clinical:approve. */
@RestController
@RequestMapping("/v1/clinical/smart-phrases")
public class SmartPhraseController {

    public record PutRequest(String text, String scope) {
    }

    private final SmartPhraseService service;

    SmartPhraseController(SmartPhraseService service) {
        this.service = service;
    }

    @GetMapping
    @com.nabd.hms.clinical.ClinicalReadScope.NoPatientData
    @PreAuthorize("hasAuthority('clinical:view')")
    public Map<String, Object> list(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId) {
        return SmartPhraseService.items(service.list(tenantId, staffId));
    }

    /** Upsert: idempotent by nature (same body, same row), so no Idempotency-Key is needed. */
    @PutMapping("/{code}")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public SmartPhraseService.Phrase put(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, Authentication auth,
                                         @PathVariable String code, @jakarta.validation.Valid @RequestBody PutRequest req) {
        return service.put(tenantId, staffId, NoteTemplateController.approver(auth), code, req.text(), req.scope());
    }
}
