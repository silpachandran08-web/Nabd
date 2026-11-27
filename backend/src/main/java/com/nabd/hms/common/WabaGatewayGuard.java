package com.nabd.hms.common;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.List;

/** COM-017 boot check: the prod profile refuses to start with a logging stand-in as the WhatsApp provisioning gateway, or with none. */
@Component
class WabaGatewayGuard {

    WabaGatewayGuard(Environment env, List<WabaProvisioningGateway> gateways) {
        if (!env.acceptsProfiles(Profiles.of("prod"))) return;
        if (gateways.isEmpty() || gateways.stream().anyMatch(g -> g instanceof LoggingWabaProvisioningGateway)) {
            throw new IllegalStateException("the prod profile needs a real WabaProvisioningGateway (not the logging stand-in)");
        }
    }
}
