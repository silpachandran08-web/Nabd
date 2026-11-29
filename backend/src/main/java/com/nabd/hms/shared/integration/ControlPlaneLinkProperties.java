package com.nabd.hms.shared.integration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** PLT-063: where the Control Plane lives and the service token this cell presents to it. Blank baseUrl = no Control Plane (single-cell dev). */
@ConfigurationProperties(prefix = "app.control-plane")
public record ControlPlaneLinkProperties(String baseUrl, String token) {
}
