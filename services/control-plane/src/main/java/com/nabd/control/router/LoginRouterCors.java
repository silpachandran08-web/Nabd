package com.nabd.control.router;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Arrays;

/**
 * PLT-063: the global sign-in page calls the resolve endpoint cross-origin. Only the origins listed in LOGIN_ROUTER_ALLOWED_ORIGINS
 * (comma separated) may, only for POST on that one path, and without credentials. Empty means no cross-origin call is allowed.
 */
@Configuration
public class LoginRouterCors implements WebMvcConfigurer {

    private final String[] origins;

    public LoginRouterCors(@Value("${login-router.allowed-origins:}") String allowed) {
        this.origins = Arrays.stream(allowed.split(",")).map(String::trim).filter(s -> !s.isEmpty() && !s.equals("*")).toArray(String[]::new);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        if (origins.length == 0) return;
        registry.addMapping("/v1/login-router/resolve").allowedOrigins(origins).allowedMethods("POST").allowedHeaders("Content-Type")
                .allowCredentials(false).maxAge(600);
    }
}
