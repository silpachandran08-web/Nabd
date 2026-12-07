package com.nabd.hms.exchange.abdm;

import com.nabd.hms.shared.integration.ResilientHttpClient;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.URI;
import java.util.Map;

/**
 * IDC-058: the real push. Through ResilientHttpClient (provider "abdm-push": timeouts, circuit breaker, never inside a DB transaction). A POST is never
 * redirected, so a 3xx is a failure, not a hop to another host. shortcut: the host is resolved at check time and again by the connection (a DNS answer
 * that changes in between is not caught); upgrade when the HIU list is allow-listed by NHA.
 */
@Component
class HttpHiuDataPush implements HiuDataPush {

    private final RestClient http;

    HttpHiuDataPush(ResilientHttpClient integration) {
        this.http = integration.builder("abdm-push").build();
    }

    @Override
    public boolean acceptable(String url) {
        try {
            URI u = URI.create(url);
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null || u.getUserInfo() != null || (u.getPort() != -1 && u.getPort() != 443) || u.getFragment() != null) {
                return false;
            }
            for (InetAddress a : InetAddress.getAllByName(u.getHost())) {
                if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress() || a.isMulticastAddress()
                        || (a.getAddress().length == 16 && (a.getAddress()[0] & 0xfe) == 0xfc)) { // fc00::/7 unique local
                    return false;
                }
            }
            return true;
        } catch (java.io.IOException | RuntimeException e) {
            return false;
        }
    }

    @Override
    public void push(String url, Map<String, Object> payload) {
        if (!acceptable(url)) throw new IllegalStateException("data push url not acceptable");
        http.post().uri(URI.create(url)).contentType(MediaType.APPLICATION_JSON).body(payload).retrieve().toBodilessEntity();
    }
}
