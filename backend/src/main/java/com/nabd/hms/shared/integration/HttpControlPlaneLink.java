package com.nabd.hms.shared.integration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * shortcut: a static bearer token (app.control-plane.token) like the provisioning link in the other direction, and the route call is
 * fire-and-forget with no retry. Upgrade to an outbox event when a missed route becomes a support problem.
 */
@Component
class HttpControlPlaneLink implements ControlPlaneLink {

    static final String PROVIDER = "control-plane";
    private static final Logger log = LoggerFactory.getLogger(HttpControlPlaneLink.class);

    private final RestClient http;
    private final String token;
    private final boolean configured;

    HttpControlPlaneLink(ControlPlaneLinkProperties props, ResilientHttpClient integration) {
        this.configured = props.baseUrl() != null && !props.baseUrl().isBlank();
        RestClient.Builder b = integration.builder(PROVIDER);
        if (configured) b.baseUrl(props.baseUrl());
        this.http = b.build();
        this.token = props.token() == null ? "" : props.token();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> fleet() {
        if (!configured) return null;
        try {
            return http.get().uri("/internal/v1/ops/fleet").headers(h -> h.setBearerAuth(token)).retrieve().body(Map.class);
        } catch (RuntimeException e) {
            log.warn("control plane fleet call failed: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    @Override
    public void registerLoginRoute(String identifier, String region) {
        if (!configured || identifier == null || identifier.isBlank()) return;
        Runnable send = () -> CompletableFuture.runAsync(() -> { // another thread: no transaction is open there (ExternalCallGuard)
            try {
                http.post().uri("/internal/v1/login-routes").headers(h -> h.setBearerAuth(token))
                        .body(Map.of("identifier", identifier, "region", region)).retrieve().toBodilessEntity();
            } catch (RuntimeException e) {
                log.warn("login route registration failed: {}", e.getClass().getSimpleName());
            }
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send.run();
                }
            });
        } else {
            send.run();
        }
    }
}
