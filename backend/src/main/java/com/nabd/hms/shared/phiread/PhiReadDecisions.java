package com.nabd.hms.shared.phiread;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * IDC-027 AC3: the policy decision behind a read, carried from the PEP (ClinicalReadScope) to the phi_read_log row that
 * {@link PhiReadCapture} writes for the same request. Request-scoped, in memory. Only permits are recorded: a denied read
 * serves nothing, so it has no row (gap: denials are not in phi_read_log; the app log keeps them as 404/403 only).
 */
public final class PhiReadDecisions {

    static final String ATTR = PhiReadDecisions.class.getName();

    /** What a request's permitted decisions add up to: one bundle version and the union of the determining policy ids. */
    record Noted(String version, TreeSet<String> policyIds) {
    }

    private PhiReadDecisions() {
    }

    /** Called by the PEP after every permit; a no-op outside a web request (jobs, tests without a request). */
    public static void note(String bundleVersion, Collection<String> policyIds) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
            return;
        }
        HttpServletRequest req = attrs.getRequest();
        Noted n = (Noted) req.getAttribute(ATTR);
        if (n == null) {
            n = new Noted(bundleVersion, new TreeSet<>());
            req.setAttribute(ATTR, n);
        }
        n.policyIds().addAll(policyIds);
    }

    static Noted of(HttpServletRequest req) {
        return (Noted) req.getAttribute(ATTR);
    }

    static List<String> ids(Noted n) {
        return n == null ? null : List.copyOf(n.policyIds());
    }
}
