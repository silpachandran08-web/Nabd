package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.EstimateDtos.ApproveRequest;
import com.nabd.hms.billing.dto.EstimateDtos.ApproveResponse;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.shared.Idempotent;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * FIN-030: the patient-edge relay for an approval. The patient is proven by the phone hash the Edge verified, never by an id.
 * Spec path /v1/billing/estimates/{id}/approve is served here as /internal/v1/tenants/{tid}/estimates/{number}/approve
 * (the patient has no staff token; the Edge speaks to Core on /internal paths only).
 */
@RestController
class InternalEstimateController {

    private final EstimateService service;

    InternalEstimateController(EstimateService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/internal/v1/tenants/{tid}/estimates/{number}/approve")
    ApproveResponse approve(@PathVariable UUID tid, @PathVariable String number, @Valid @RequestBody ApproveRequest req) {
        if (!InternalCaller.current().mayAct(tid)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
        if (!number.matches("EST-\\d{4,9}")) {
            throw ApiException.notFound();
        }
        return service.approve(tid, number, req);
    }
}
