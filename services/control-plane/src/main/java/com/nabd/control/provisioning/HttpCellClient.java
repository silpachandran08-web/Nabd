package com.nabd.control.provisioning;

import com.nabd.control.ControlPlaneProperties;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;
import java.util.UUID;

/** The real client: JSON over HTTP to the cell's base URL (control-plane.cells.urls.<cell>) with the service token. */
@Component
public class HttpCellClient implements CellClient {

    private final ControlPlaneProperties props;

    public HttpCellClient(ControlPlaneProperties props) {
        this.props = props;
    }

    @Override
    public Map<String, Object> createTenant(String cell, UUID key, Map<String, Object> body) {
        return post(cell, key, "/internal/v1/tenants", body);
    }

    @Override
    public Map<String, Object> step(String cell, UUID key, UUID tenantId, String step) {
        return post(cell, key, "/internal/v1/tenants/" + tenantId + "/provisioning-steps/" + step, null);
    }

    @Override
    public Map<String, Object> compensate(String cell, UUID key, UUID tenantId, String step) {
        return post(cell, key, "/internal/v1/tenants/" + tenantId + "/compensations/" + step, null);
    }

    @Override
    public Map<String, Object> lifecycle(String cell, UUID key, UUID tenantId, Map<String, Object> body) {
        return post(cell, key, "/internal/v1/tenants/" + tenantId + "/lifecycle", body);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> post(String cell, UUID key, String path, Object body) {
        String base = props.cells().urls().get(cell);
        if (base == null || base.isBlank()) {
            throw new CellException(503, "CELL_NOT_CONFIGURED", "No URL is configured for cell " + cell, false);
        }
        try {
            RestClient.RequestBodySpec req = RestClient.create(base).post().uri(path)
                    .headers(h -> h.setBearerAuth(props.cells().token()))
                    .header("Idempotency-Key", key.toString())
                    .contentType(MediaType.APPLICATION_JSON);
            if (body != null) req.body(body);
            return req.retrieve()
                    .onStatus(s -> s.isError(), (rq, rs) -> {
                        String type = "";
                        try {
                            Object t = new tools.jackson.databind.ObjectMapper().readValue(rs.getBody(), Map.class).get("type");
                            type = String.valueOf(t);
                        } catch (RuntimeException e) {
                            // not a problem document: the status alone decides
                        }
                        String code = type.contains("/") ? type.substring(type.lastIndexOf('/') + 1) : "CELL_ERROR";
                        throw new CellException(rs.getStatusCode().value(), code, "cell answered " + rs.getStatusCode().value() + " " + code,
                                rs.getStatusCode().is5xxServerError());
                    })
                    .body(Map.class);
        } catch (RestClientException e) { // connection reset, timeout: the effect may or may not have run, the key makes a resend safe
            throw new CellException(0, "CELL_UNREACHABLE", "cell call failed: " + e.getClass().getSimpleName(), true);
        }
    }
}
