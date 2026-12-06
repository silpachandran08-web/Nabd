package com.nabd.hms.engagement;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.engagement.dto.RecallRuleRequest;
import com.nabd.hms.engagement.dto.RecallRuleResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** COM-053: recall rules per treatment, chronic register or vaccine. */
@RestController
public class RecallRuleController {

    private static final String PATH = "/v1/setup/recall-rules";

    private final RecallRuleService service;

    RecallRuleController(RecallRuleService service) {
        this.service = service;
    }

    @GetMapping(PATH)
    @PreAuthorize("hasAuthority('setup:view')")
    public List<RecallRuleResponse> list(@CurrentTenant UUID tenantId) {
        return service.list(tenantId);
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping(PATH)
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('setup:edit')")
    public RecallRuleResponse create(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @jakarta.validation.Valid @RequestBody RecallRuleRequest req) {
        return service.create(tenantId, staffId, req);
    }

    @PatchMapping(PATH + "/{id}")
    @PreAuthorize("hasAuthority('setup:edit')")
    public RecallRuleResponse update(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody RecallRuleRequest req) {
        return service.update(tenantId, staffId, id, req);
    }
}
