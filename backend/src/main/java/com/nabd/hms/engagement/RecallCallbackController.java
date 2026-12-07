package com.nabd.hms.engagement;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.engagement.dto.CallOutcomeRequest;
import com.nabd.hms.engagement.dto.CallOutcomeResponse;
import com.nabd.hms.engagement.dto.CallbackPage;
import com.nabd.hms.engagement.dto.RecallReportResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** COM-055: the desk callback list and call log (queue module permissions, the repo's scheduling module) and the owner's recall results (reports:view). */
@RestController
public class RecallCallbackController {

    private final RecallCallbackService service;

    RecallCallbackController(RecallCallbackService service) {
        this.service = service;
    }

    @GetMapping("/v1/recalls/callbacks")
    @PreAuthorize("hasAuthority('queue:view')")
    public CallbackPage callbacks(@CurrentTenant UUID tenantId, @RequestParam(required = false) UUID doctorId, @RequestParam(required = false) String cursor) {
        return service.callbacks(tenantId, doctorId, cursor);
    }

    @PostMapping("/v1/recalls/{recallId}/call-outcomes")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('queue:edit')")
    public CallOutcomeResponse logOutcome(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID recallId,
                                          @Valid @RequestBody CallOutcomeRequest req) {
        return service.logOutcome(tenantId, staffId, recallId, req);
    }

    @GetMapping("/v1/owner/reports/recalls")
    @PreAuthorize("hasAuthority('reports:view')")
    public RecallReportResponse report(@CurrentTenant UUID tenantId, @RequestParam(required = false) String month, @RequestParam(required = false) String groupBy) {
        return service.report(tenantId, month, groupBy);
    }
}
