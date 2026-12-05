package com.nabd.comms.email;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** COM-029.3: the public webhook proves itself (401 BAD_SIGNATURE), is persist-then-ack, and the internal API wants the service token. */
class EmailControllerTest {

    final EmailService service = Mockito.mock(EmailService.class);
    final EmailProvider provider = Mockito.mock(EmailProvider.class);
    final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(provider.name()).thenReturn("ses");
        when(service.provider()).thenReturn(provider);
        mvc = MockMvcBuilders.standaloneSetup(new EmailController(service, "test-token", new SimpleMeterRegistry())).build();
    }

    @Test
    void aBadSignatureIs401AndStoresNothing() throws Exception {
        when(provider.authentic(body)).thenReturn(false);
        mvc.perform(post("/v1/webhooks/email/ses").content(body).contentType("application/json")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("BAD_SIGNATURE"));
        verify(service, never()).storeEvents(anyList());
    }

    @Test
    void anAuthenticReportIsStoredThenAcked() throws Exception {
        when(provider.authentic(body)).thenReturn(true);
        var ev = List.of(new EmailProvider.Event("ses-1", "hard_bounce", "a@b.co"));
        when(provider.parseEvents(body)).thenReturn(ev);
        mvc.perform(post("/v1/webhooks/email/ses").content(body).contentType("application/json")).andExpect(status().isOk());
        verify(service).storeEvents(ev);
    }

    @Test
    void anAuthenticButUnreadableBodyIs400AndAnotherProviderIs404() throws Exception {
        when(provider.authentic(body)).thenReturn(true);
        when(provider.parseEvents(body)).thenThrow(new IllegalArgumentException("x"));
        mvc.perform(post("/v1/webhooks/email/ses").content(body).contentType("application/json")).andExpect(status().isBadRequest());
        mvc.perform(post("/v1/webhooks/email/other").content(body).contentType("application/json")).andExpect(status().isNotFound());
    }

    @Test
    void theInternalApiNeedsTheServiceToken() throws Exception {
        mvc.perform(post("/internal/v1/email/suppressions:check").contentType("application/json").content("{\"address\":\"a@b.co\"}")).andExpect(status().isUnauthorized());
        when(service.suppression("a@b.co")).thenReturn(java.util.Optional.of("hard_bounce"));
        mvc.perform(post("/internal/v1/email/suppressions:check").header("X-Internal-Token", "test-token").contentType("application/json").content("{\"address\":\"a@b.co\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.undeliverable").value(true)).andExpect(jsonPath("$.reason").value("hard_bounce"));
    }
}
