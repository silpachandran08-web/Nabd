package com.nabd.hms.shared.integration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.client.HttpStatusCodeException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * shortcut: a static bearer token (app.control-plane.token) like the provisioning link in the other direction. The route call is
 * fire-and-forget but retried after 2 s, 10 s and 60 s when the Control Plane is unreachable or answers 5xx/429 (a 4xx is final:
 * it would only fail again). The retries live in this process, so a restart inside that minute loses the route: upgrade to an
 * outbox event if that ever shows up.
 */
@Component
class HttpControlPlaneLink implements ControlPlaneLink {

    static final String PROVIDER = "control-plane";
    private static final Logger log = LoggerFactory.getLogger(HttpControlPlaneLink.class);

    private final RestClient http;
    private final String token;
    private final boolean configured;

    private static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(60));

    private final List<Duration> backoff;

    @Autowired
    HttpControlPlaneLink(ControlPlaneLinkProperties props, ResilientHttpClient integration) {
        this(props, integration, BACKOFF);
    }

    HttpControlPlaneLink(ControlPlaneLinkProperties props, ResilientHttpClient integration, List<Duration> backoff) {
        this.backoff = backoff;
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
            log.warn("control plane fleet call failed: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name
            return null;
        }
    }

    @Override
    public void registerLoginRoute(String identifier, String region) {
        if (!configured || identifier == null || identifier.isBlank()) return;
        Runnable send = () -> attempt(identifier, region, 0);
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

    /** Another thread: no transaction is open there (ExternalCallGuard). Only the failure kind is logged, never the identifier. */
    private void attempt(String identifier, String region, int n) {
        CompletableFuture.runAsync(() -> {
            try {
                http.post().uri("/internal/v1/login-routes").headers(h -> h.setBearerAuth(token))
                        .body(Map.of("identifier", identifier, "region", region)).retrieve().toBodilessEntity();
            } catch (RuntimeException e) {
                boolean final4xx = e instanceof HttpStatusCodeException h && h.getStatusCode().is4xxClientError() && h.getStatusCode().value() != 429;
                if (final4xx || n >= backoff.size()) {
                    log.warn("login route registration failed: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name
                    return;
                }
                log.info("login route registration will be retried: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name
                CompletableFuture.delayedExecutor(backoff.get(n).toMillis(), TimeUnit.MILLISECONDS).execute(() -> attempt(identifier, region, n + 1));
            }
        });
    }
}
