package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.EstimateDtos.CheckoutItem;
import com.nabd.hms.billing.dto.EstimateDtos.CreateRequest;
import com.nabd.hms.billing.dto.EstimateDtos.Estimate;
import com.nabd.hms.billing.dto.EstimateDtos.NewVersionRequest;
import com.nabd.hms.billing.dto.EstimateDtos.SendResponse;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** FIN-030: staff side of treatment estimates. The patient's approval arrives through {@link InternalEstimateController}. */
@RestController
@RequestMapping("/v1/billing")
class EstimateController {

    private final EstimateService service;

    EstimateController(EstimateService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/estimates")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('billing:create')")
    Estimate create(@CurrentStaff UUID staffId, HttpServletRequest http, @Valid @RequestBody CreateRequest req) {
        return service.create(staffId, RequestMeta.clientIp(http), req.patientId(), req.visitId(), req.lines(), req.validDays());
    }

    @Idempotent
    @PostMapping("/estimates/{id}/send")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('billing:create')")
    SendResponse send(@CurrentStaff UUID staffId, HttpServletRequest http, @PathVariable UUID id) {
        return service.send(staffId, RequestMeta.clientIp(http), id);
    }

    /** Edit an estimate: the full new line list becomes version n+1; version n is untouched. */
    @Idempotent
    @PostMapping("/estimates/{id}/versions")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('billing:create')")
    Estimate newVersion(@CurrentStaff UUID staffId, HttpServletRequest http, @PathVariable UUID id, @Valid @RequestBody NewVersionRequest req) {
        return service.newVersion(staffId, RequestMeta.clientIp(http), id, req.lines(), req.validDays());
    }

    /** The desk re-issues an expired estimate with today's validity and prices. */
    @Idempotent
    @PostMapping("/estimates/{id}/reissue")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('billing:create')")
    Estimate reissue(@CurrentStaff UUID staffId, HttpServletRequest http, @PathVariable UUID id) {
        return service.reissue(staffId, RequestMeta.clientIp(http), id, null);
    }

    @GetMapping("/estimates/{id}")
    @PreAuthorize("hasAuthority('billing:view')")
    Estimate get(@PathVariable UUID id) {
        return service.get(id);
    }

    @GetMapping("/estimates")
    @PreAuthorize("hasAuthority('billing:view')")
    List<Estimate> forPatient(@RequestParam UUID patientId) {
        return service.forPatient(patientId);
    }

    /** Checkout: approved estimate items for the patient of this queue entry ("From estimate EST-0012"), at the estimate price. */
    @GetMapping("/checkout/{queueEntryId}/estimate-items")
    @PreAuthorize("hasAuthority('billing:create')")
    List<CheckoutItem> checkoutItems(@PathVariable UUID queueEntryId) {
        return service.checkoutItemsForEntry(queueEntryId);
    }
}
