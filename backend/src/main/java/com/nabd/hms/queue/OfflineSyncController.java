package com.nabd.hms.queue;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.queue.dto.OfflineSyncRequest;
import com.nabd.hms.queue.dto.OfflineSyncResponse;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** ACC-034: the desk's offline operation log, applied under the normal rules. */
@RestController
@RequestMapping("/v1/offline")
public class OfflineSyncController {

    private final OfflineSyncService service;

    OfflineSyncController(OfflineSyncService service) {
        this.service = service;
    }

    @PostMapping("/sync")
    @PreAuthorize("hasAuthority('queue:create')")
    public OfflineSyncResponse sync(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, Authentication auth,
                                    @Valid @RequestBody OfflineSyncRequest req) {
        Set<String> authorities = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
        return service.sync(tenantId, staffId, authorities, req);
    }
}
