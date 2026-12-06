package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.PharmacyReportDtos;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/** PHL-030: owner pharmacy reports. pharmacy:report is derived from pharmacy approve (the owner); External-mode clinics get 403. */
@RestController
@RequestMapping("/v1/reports/pharmacy")
public class PharmacyReportController {

    private final PharmacyReportService service;

    PharmacyReportController(PharmacyReportService service) {
        this.service = service;
    }

    @GetMapping("/valuation")
    @PreAuthorize("hasAuthority('pharmacy:report')")
    public PharmacyReportDtos.Valuation valuation(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
                                                  @RequestParam(required = false) String groupBy) {
        return service.valuation(asOf, groupBy);
    }

    @GetMapping("/sales")
    @PreAuthorize("hasAuthority('pharmacy:report')")
    public PharmacyReportDtos.Sales sales(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                          @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                          @RequestParam(required = false) String groupBy) {
        return service.sales(from, to, groupBy);
    }

    @GetMapping("/attach-rate")
    @PreAuthorize("hasAuthority('pharmacy:report')")
    public PharmacyReportDtos.AttachRate attachRate(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return service.attachRate(from, to);
    }
}
