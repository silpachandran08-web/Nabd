package com.nabd.control.ops;

import com.nabd.control.ControlPlaneProperties;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Map;

/** Reuses the provisioning service token and cell URLs. Short timeouts: a slow cell must not hold up the other regions. */
@Component
public class HttpCellOpsClient implements CellOpsClient {

    private final ControlPlaneProperties props;

    public HttpCellOpsClient(ControlPlaneProperties props) {
        this.props = props;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> summary(String cell) {
        String base = props.cells().urls().get(cell);
        if (base == null || base.isBlank()) throw new IllegalStateException("no URL for cell " + cell);
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(1));
        factory.setReadTimeout(Duration.ofSeconds(2));
        return RestClient.builder().baseUrl(base).requestFactory(factory).build().get().uri("/internal/v1/ops/summary")
                .headers(h -> h.setBearerAuth(props.cells().token())).retrieve().body(Map.class);
    }
}
