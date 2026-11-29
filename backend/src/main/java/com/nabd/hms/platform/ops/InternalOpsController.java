package com.nabd.hms.platform.ops;

import com.nabd.hms.iam.api.InternalCaller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PLT-063: the Control Plane reads this cell's aggregate here. Service identity with the ops:read scope only. */
@RestController
class InternalOpsController {

    private final OpsSummaryService service;

    InternalOpsController(OpsSummaryService service) {
        this.service = service;
    }

    @GetMapping("/internal/v1/ops/summary")
    OpsSummaryService.Summary summary() {
        InternalCaller.opsReader();
        return service.summary();
    }
}
