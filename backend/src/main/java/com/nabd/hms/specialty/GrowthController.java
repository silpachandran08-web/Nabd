package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** CLN-053: a child's growth chart series with z-scores, the faltering alerts, and the growth-watch list. Reads pass the IDC-001 gate. */
@RestController
@RequestMapping("/v1/specialty/ped")
public class GrowthController {

    private final GrowthService service;
    private final ClinicalReadScope scopes;

    GrowthController(GrowthService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @GetMapping("/patients/{patientId}/growth")
    @PreAuthorize("hasAnyAuthority('specialty_ped:view','nursing:view')")
    public GrowthService.Growth growth(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId, @RequestParam(defaultValue = "wfa") String chart) {
        scopes.requirePatient(scopes.resolve(jwt), patientId);
        return service.growth(patientId, chart);
    }

    @GetMapping("/growth-watch")
    @PreAuthorize("hasAuthority('specialty_ped:view')")
    public List<GrowthService.WatchEntry> watch(@AuthenticationPrincipal Jwt jwt) {
        scopes.resolve(jwt);
        return service.watchList();
    }
}
