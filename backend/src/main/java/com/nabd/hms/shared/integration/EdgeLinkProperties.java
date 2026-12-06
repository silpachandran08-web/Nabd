package com.nabd.hms.shared.integration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** ACC-054: where this cell's Patient Access Edge lives and the service token (edge.demand-token on the Edge side). Blank baseUrl = no Edge. */
@ConfigurationProperties(prefix = "app.edge")
public record EdgeLinkProperties(String baseUrl, String token) {
}
