package com.nabd.hms.platform.ops;

import com.nabd.hms.shared.integration.ControlPlaneLink;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * PLT-063: the operator console's federated view of every region, from the Control Plane. An unreachable Control Plane is a normal
 * answer (controlPlaneAvailable false), not an error; an unreachable cell is marked unavailable by the Control Plane itself.
 */
@RestController
@PreAuthorize("hasAuthority('territories:view')")
class RegionFleetController {

    private final ControlPlaneLink controlPlane;

    RegionFleetController(ControlPlaneLink controlPlane) {
        this.controlPlane = controlPlane;
    }

    @GetMapping("/v1/platform/territories/fleet")
    Map<String, Object> fleet() {
        Map<String, Object> fleet = controlPlane.fleet();
        return fleet == null ? Map.of("controlPlaneAvailable", false, "regions", List.of())
                : Map.of("controlPlaneAvailable", true, "regions", fleet.getOrDefault("regions", List.of()));
    }
}
