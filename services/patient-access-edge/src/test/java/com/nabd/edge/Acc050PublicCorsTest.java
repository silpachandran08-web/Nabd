package com.nabd.edge;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** ACC-050: CORS only for the listed origins, only on /public/v1/**, no credentials. */
class Acc050PublicCorsTest {

    final PublicCorsFilter f = new PublicCorsFilter("https://patient.example.test, https://other.example.test");

    MockHttpServletResponse call(String method, String uri, String origin) throws Exception {
        var req = new MockHttpServletRequest(method, uri);
        if (origin != null) req.addHeader("Origin", origin);
        if ("OPTIONS".equals(method)) req.addHeader("Access-Control-Request-Method", "POST");
        var res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    void listedOriginGetsHeadersAndPreflightIsAnswered() throws Exception {
        var res = call("GET", "/public/v1/search", "https://patient.example.test");
        assertEquals("https://patient.example.test", res.getHeader("Access-Control-Allow-Origin"));
        assertNull(res.getHeader("Access-Control-Allow-Credentials"));
        var pre = call("OPTIONS", "/public/v1/bookings", "https://other.example.test");
        assertEquals(204, pre.getStatus());
        assertEquals("Authorization, Content-Type, Idempotency-Key", pre.getHeader("Access-Control-Allow-Headers"));
    }

    @Test
    void unlistedOriginAndOtherPathsGetNothing() throws Exception {
        assertNull(call("GET", "/public/v1/search", "https://evil.example.test").getHeader("Access-Control-Allow-Origin"));
        assertNull(call("GET", "/internal/v1/x", "https://patient.example.test").getHeader("Access-Control-Allow-Origin"));
        assertNull(call("GET", "/public/v1/search", null).getHeader("Access-Control-Allow-Origin"));
    }
}
