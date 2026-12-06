package com.nabd.hms.shared.integration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.util.Map;

/** shortcut: a static bearer token, like the Control Plane link. An unreachable Edge is a normal answer (null), never an error. */
@Component
class HttpEdgeDemandLink implements EdgeDemandLink {

    static final String PROVIDER = "edge";
    private static final Logger log = LoggerFactory.getLogger(HttpEdgeDemandLink.class);

    private final RestClient http;
    private final String token;
    private final boolean configured;

    HttpEdgeDemandLink(EdgeLinkProperties props, ResilientHttpClient integration) {
        this.configured = props.baseUrl() != null && !props.baseUrl().isBlank();
        RestClient.Builder b = integration.builder(PROVIDER);
        if (configured) b.baseUrl(props.baseUrl());
        this.http = b.build();
        this.token = props.token() == null ? "" : props.token();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> demand(LocalDate from, LocalDate to) {
        if (!configured) return null;
        try {
            return http.get().uri("/internal/v1/aggregator/demand?from={f}&to={t}", from.toString(), to.toString())
                    .headers(h -> h.setBearerAuth(token)).retrieve().body(Map.class);
        } catch (RuntimeException e) {
            log.warn("edge demand call failed: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name
            return null;
        }
    }
}
