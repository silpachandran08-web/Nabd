package com.nabd.hms.iam.api;

import com.nabd.hms.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** PLT-009: the service identity of the current /internal/v1 request. */
public final class InternalCaller {

    private InternalCaller() {
    }

    /** @throws ApiException 401 when the caller is not an aud=internal service (staff and operator tokens are refused here). */
    public static ServiceIdentity current() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a != null && a.getPrincipal() instanceof Jwt jwt && "internal".equals(jwt.getClaimAsString("typ")) && jwt.getSubject() != null) {
            return from(jwt);
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthenticated", "Unauthenticated", "A service identity is required.");
    }

    /** PLT-062: the scope of the Control Plane's token that lets it create clinics and move them through their lifecycle in this cell. */
    public static final String PROVISIONER_SCOPE = "tenants:provision";

    public static boolean isProvisioner(Jwt jwt) {
        List<String> scopes = jwt.getClaimAsStringList("scp");
        return scopes != null && scopes.contains(PROVISIONER_SCOPE);
    }

    /** @throws ApiException 403 unless the caller is a service whose token carries the provisioner scope (an Edge or Comms token never does). */
    public static ServiceIdentity provisioner() {
        ServiceIdentity id = current();
        if (!(SecurityContextHolder.getContext().getAuthentication().getPrincipal() instanceof Jwt jwt) || !isProvisioner(jwt)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not provision clinics.");
        }
        return id;
    }

    /** PLT-063: the scope of the Control Plane's token that lets it read this cell's regional aggregate. */
    public static final String OPS_SCOPE = "ops:read";

    /** @throws ApiException 403 unless the caller is a service whose token carries the ops:read scope. */
    public static ServiceIdentity opsReader() {
        ServiceIdentity id = current();
        List<String> scopes = ((Jwt) SecurityContextHolder.getContext().getAuthentication().getPrincipal()).getClaimAsStringList("scp");
        if (scopes == null || !scopes.contains(OPS_SCOPE)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not read the regional summary.");
        }
        return id;
    }

    public static ServiceIdentity from(Jwt jwt) {
        List<String> raw = jwt.getClaimAsStringList("tenants");
        Set<UUID> tenants = raw == null ? Set.of() : raw.stream().map(InternalCaller::uuidOrNull).filter(java.util.Objects::nonNull).collect(Collectors.toUnmodifiableSet());
        return new ServiceIdentity(jwt.getSubject(), tenants);
    }

    private static UUID uuidOrNull(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
