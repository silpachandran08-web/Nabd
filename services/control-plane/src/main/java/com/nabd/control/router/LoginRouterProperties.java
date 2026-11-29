package com.nabd.control.router;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Map;

/**
 * PLT-063. Keys of both maps are region codes (IN, AE, SA, QA). Peppers and the internal token come from the environment only.
 * shortcut: the pepper is a plain string per region, no rotation scheme; rotating one means re-registering that region's routes.
 */
@ConfigurationProperties("login-router")
public record LoginRouterProperties(
        /** Region code to the secret the region's identifiers are HMACed with. */
        @DefaultValue Map<String, String> peppers,
        /** Region code to the public host the browser is sent to (for example in.nabd.example). */
        @DefaultValue Map<String, String> hosts,
        /** Bearer token the cells present to register a route and to read the fleet view. */
        @DefaultValue("") String internalToken,
        /** Public resolve calls allowed per client IP per minute. */
        @DefaultValue("30") int resolvePerMinute) {
}
