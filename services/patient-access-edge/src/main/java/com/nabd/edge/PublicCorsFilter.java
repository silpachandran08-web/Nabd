package com.nabd.edge;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * ACC-050: patient-web (another origin) calls /public/v1/** from the browser. Only the origins listed in EDGE_CORS_ORIGINS (comma separated, exact match)
 * get CORS headers; none listed = no cross-origin access, as before. No credentials: the session is a Bearer header kept in page memory, never a cookie.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PublicCorsFilter extends OncePerRequestFilter {

    private final List<String> origins;

    PublicCorsFilter(@Value("${edge.cors-origins:}") String origins) {
        this.origins = Arrays.stream(origins.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return !req.getRequestURI().startsWith("/public/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String origin = req.getHeader("Origin");
        if (origin != null && origins.contains(origin)) {
            res.setHeader("Access-Control-Allow-Origin", origin);
            res.addHeader("Vary", "Origin");
            if ("OPTIONS".equals(req.getMethod()) && req.getHeader("Access-Control-Request-Method") != null) {
                res.setHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
                res.setHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, Idempotency-Key");
                res.setHeader("Access-Control-Max-Age", "600");
                res.setStatus(204);
                return;
            }
        }
        chain.doFilter(req, res);
    }
}
