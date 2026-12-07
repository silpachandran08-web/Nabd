package com.nabd.hms.identity.integration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** IDC-058 app.abdm.hip.*: the gateway paths (below app.abdm.base-url) of the HIP answers. Blank = not configured: nothing is sent (Needs external action, DEP-05: the sandbox contract). */
@ConfigurationProperties(prefix = "app.abdm.hip")
public record AbdmHipProperties(String onNotifyPath, String onRequestPath, String transferNotifyPath) {

    public AbdmHipProperties {
        onNotifyPath = onNotifyPath == null ? "" : onNotifyPath;
        onRequestPath = onRequestPath == null ? "" : onRequestPath;
        transferNotifyPath = transferNotifyPath == null ? "" : transferNotifyPath;
    }
}
