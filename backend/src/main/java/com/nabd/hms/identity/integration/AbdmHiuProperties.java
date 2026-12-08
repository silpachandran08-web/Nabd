package com.nabd.hms.identity.integration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * IDC-059 app.abdm.hiu.*: the gateway paths (below app.abdm.base-url) of the HIU calls and the public URL the HIPs push the encrypted data to. Blank = not
 * configured: nothing is sent (Needs external action, DEP-05: the sandbox contract).
 */
@ConfigurationProperties(prefix = "app.abdm.hiu")
public record AbdmHiuProperties(String consentInitPath, String consentFetchPath, String healthInformationRequestPath, String onNotifyPath, String dataPushUrl) {

    public AbdmHiuProperties {
        consentInitPath = consentInitPath == null ? "" : consentInitPath;
        consentFetchPath = consentFetchPath == null ? "" : consentFetchPath;
        healthInformationRequestPath = healthInformationRequestPath == null ? "" : healthInformationRequestPath;
        onNotifyPath = onNotifyPath == null ? "" : onNotifyPath;
        dataPushUrl = dataPushUrl == null ? "" : dataPushUrl;
    }
}
