package com.nabd.edge;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** W17 QA-B ACC-050: CORS filter edge cases. Never a wildcard, never credentials, exact origin match only. */
class S17QaAcc050CorsTest {

    static MockHttpServletResponse call(PublicCorsFilter f, String method, String uri, String origin, boolean acrm) throws Exception {
        var req = new MockHttpServletRequest(method, uri);
        if (origin != null) req.addHeader("Origin", origin);
        if (acrm) req.addHeader("Access-Control-Request-Method", "POST");
        var res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    void lookalikeOriginsGetNothing() throws Exception {
        var f = new PublicCorsFilter("https://patient.example.test");
        for (String o : new String[]{"https://patient.example.test/", "HTTPS://PATIENT.EXAMPLE.TEST", "http://patient.example.test", "https://patient.example.test.evil.test",
                "https://evil-patient.example.test", "https://patient.example.test:8443", "null", "*", "", " https://patient.example.test"}) {
            assertNull(call(f, "GET", "/public/v1/search", o, false).getHeader("Access-Control-Allow-Origin"), "origin '" + o + "'");
        }
    }

    @Test
    void unconfiguredOrWildcardConfigNeverEchoesAStar() throws Exception {
        assertNull(call(new PublicCorsFilter(""), "GET", "/public/v1/search", "https://patient.example.test", false).getHeader("Access-Control-Allow-Origin"));
        assertNull(call(new PublicCorsFilter(" , ,"), "GET", "/public/v1/search", "https://patient.example.test", false).getHeader("Access-Control-Allow-Origin"));
        var star = new PublicCorsFilter("*");
        assertNull(call(star, "GET", "/public/v1/search", "https://patient.example.test", false).getHeader("Access-Control-Allow-Origin"), "a configured * must not open every origin");
    }

    @Test
    void headersAreMinimal() throws Exception {
        var f = new PublicCorsFilter("https://patient.example.test");
        var pre = call(f, "OPTIONS", "/public/v1/me/appointments/x/cancel", "https://patient.example.test", true);
        assertEquals(204, pre.getStatus());
        assertNull(pre.getHeader("Access-Control-Allow-Credentials"));
        assertFalse(pre.getHeader("Access-Control-Allow-Methods").contains("PUT") || pre.getHeader("Access-Control-Allow-Methods").contains("DELETE"));
        assertEquals("Origin", pre.getHeader("Vary"));
        assertNull(call(f, "OPTIONS", "/internal/v1/tenants/x", "https://patient.example.test", true).getHeader("Access-Control-Allow-Origin"));
        assertNull(call(f, "GET", "/actuator/health", "https://patient.example.test", false).getHeader("Access-Control-Allow-Origin"));
        assertNull(call(f, "GET", "/public/v10/search", "https://patient.example.test", false).getHeader("Access-Control-Allow-Origin"));
    }
}
