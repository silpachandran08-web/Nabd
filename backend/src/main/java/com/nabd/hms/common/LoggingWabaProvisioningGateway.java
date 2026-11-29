package com.nabd.hms.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Dev and test only (COM-017): the prod profile uses {@link SharedNumberWabaProvisioningGateway}, and {@link WabaGatewayGuard} refuses to boot with this one. */
@Profile("!prod")
@Component
public class LoggingWabaProvisioningGateway implements WabaProvisioningGateway {

    private static final Logger log = LoggerFactory.getLogger(LoggingWabaProvisioningGateway.class);

    @Override
    public void provisionNumber(String tenantSlug) {
        log.info("[MOCK WABA] would provision a WhatsApp Business number for tenant {}", tenantSlug);
    }
}
