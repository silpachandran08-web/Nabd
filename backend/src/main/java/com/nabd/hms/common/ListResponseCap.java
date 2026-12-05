package com.nabd.hms.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.lang.reflect.Parameter;
import java.util.List;
import java.util.Set;

/**
 * PLT-027: backstop for the list endpoints that still return a bare JSON array. Every such GET under /v1 now takes the
 * optional {@code limit} (1..100, 400 otherwise) and {@code offset} (>= 0); without {@code limit} it returns at most
 * {@link #LEGACY_CAP} rows so no request can dump a table. A cut list carries {@code X-Total-Count} and
 * {@code X-Result-Truncated: true}. Endpoints with their own paging params (limit, offset, cursor, page, size) and
 * export-style endpoints are left alone, as are bodies that are not arrays (those page through PageRequest).
 * shortcut: the cut happens after the query (payload bound, not DB bound); move the LIMIT into the SQL of the
 * high-volume lists when one shows up in a slow-query report. Row order is whatever the endpoint's query already gives.
 */
@ControllerAdvice
@Order(0)
class ListResponseCap implements ResponseBodyAdvice<Object> {

    /** Default ceiling for a bare array when the caller sends no limit: above any picker/roster, far below a table dump. */
    static final int LEGACY_CAP = 500;
    private static final Set<String> OWN_PAGING = Set.of("limit", "offset", "cursor", "page", "size", "pageSize", "max");

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
                                  Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request, ServerHttpResponse response) {
        if (!(body instanceof List<?> list) || !(request instanceof ServletServerHttpRequest req)
                || !HttpMethod.GET.equals(request.getMethod())) return body;
        HttpServletRequest http = req.getServletRequest();
        String path = http.getRequestURI();
        if (!path.startsWith("/v1/") || path.contains("export") || path.contains("payroll") || hasOwnPaging(returnType)) return body;
        String rawLimit = http.getParameter("limit");
        int limit = rawLimit == null ? LEGACY_CAP : PageRequest.limit(parse(rawLimit, "limit"), PageRequest.MAX);
        int offset = 0;
        if (http.getParameter("offset") != null) {
            offset = parse(http.getParameter("offset"), "offset");
            if (offset < 0) throw invalid("offset");
        }
        int total = list.size();
        if (offset == 0 && total <= limit) return body;
        response.getHeaders().set("X-Total-Count", Integer.toString(total));
        response.getHeaders().set("X-Result-Truncated", "true");
        int from = Math.min(offset, total);
        return list.subList(from, (int) Math.min((long) from + limit, total));
    }

    private static boolean hasOwnPaging(MethodParameter returnType) {
        if (returnType.getMethod() == null) return false;
        for (Parameter p : returnType.getMethod().getParameters()) {
            RequestParam rp = p.getAnnotation(RequestParam.class);
            String name = rp == null ? p.getName() : (!rp.name().isEmpty() ? rp.name() : !rp.value().isEmpty() ? rp.value() : p.getName());
            if (OWN_PAGING.contains(name)) return true;
        }
        return false;
    }

    private static int parse(String raw, String field) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw invalid(field);
        }
    }

    private static ApiException invalid(String field) {
        return new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "validation", "Validation failed", field + ": must be a whole number",
                java.util.Map.of("errors", List.of(java.util.Map.of("field", field, "message", "must be a whole number")), "code", "INVALID_" + field.toUpperCase()));
    }
}
