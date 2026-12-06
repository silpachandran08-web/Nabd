package com.nabd.hms.exchange;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.exchange.dto.ChainDirectoryDtos;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/** IDC-054: the group directory. The same permission as registering a patient; the limits are in ChainDirectoryService and V5250. */
@RestController
class ChainDirectoryController {

    private final ChainDirectoryService service;

    ChainDirectoryController(ChainDirectoryService service) {
        this.service = service;
    }

    /**
     * Search by phone, or by name with dob (ISO date). 200 demographics, masked phone and sibling MRN; 403 chain-directory-off unless the
     * brand profile is DEMOGRAPHICS; 400 for any other combination of parameters; 429 above 30 a minute per user.
     */
    @GetMapping("/v1/exchange/chain-directory/persons")
    @PreAuthorize("hasAuthority('patients:create')")
    ChainDirectoryDtos.Persons persons(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @RequestParam(required = false) String phone,
                                       @RequestParam(required = false) String name,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dob, HttpServletRequest http) {
        return service.search(tenantId, staffId, phone, name, dob, RequestMeta.clientIp(http));
    }
}
