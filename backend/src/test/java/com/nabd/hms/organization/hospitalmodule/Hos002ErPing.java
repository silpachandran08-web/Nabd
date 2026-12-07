package com.nabd.hms.organization.hospitalmodule;

import com.nabd.hms.organization.api.RequiresHospitalModule;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Test-only stand-in for an ER controller (HOS-002): the gate is the annotation, not the path. */
@RestController
@RequiresHospitalModule("er")
public class Hos002ErPing {
    @GetMapping("/v1/emergency/ping")
    public Map<String, Object> ping() {
        return Map.of("ok", true);
    }
}
