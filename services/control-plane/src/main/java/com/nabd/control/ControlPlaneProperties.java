package com.nabd.control;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;
import java.util.Map;

@ConfigurationProperties("control-plane")
public record ControlPlaneProperties(
        /** Cell codes (in, ae, sa, qa) whose organization stream this instance reads. */
        @DefaultValue("in") List<String> regions,
        @DefaultValue("control-plane-1") String consumerName,
        @DefaultValue Copy copy,
        @DefaultValue Cells cells) {

    /**
     * PLT-062: where each regional cell's internal API lives (cell code -> base URL) and the service token the saga presents.
     * shortcut: a static bearer token from the environment, no mTLS and no token minting yet; the cell's own filter still
     * enforces the provisioner scope. Replace with the platform's service-identity issuer when it exists.
     */
    public record Cells(@DefaultValue Map<String, String> urls, @DefaultValue("") String token) {
    }

    /** The one-off cut-over job (MasterCopyJob). Credentials come from the environment, never from a file. */
    public record Copy(@DefaultValue("") String mode, @DefaultValue("") String sourceUrl, @DefaultValue("") String sourceUser,
                       @DefaultValue("") String sourcePassword) {
    }
}
