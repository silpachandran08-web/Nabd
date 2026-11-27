package com.nabd.hms.common;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** COM-017 AC6: no logging WABA gateway in the prod profile (boot check), and the prod gateway refuses without a Comms Gateway. */
class WabaGatewayGuardTest {

    private static MockEnvironment env(String... profiles) {
        MockEnvironment e = new MockEnvironment();
        e.setActiveProfiles(profiles);
        return e;
    }

    @Test
    void prodWithTheLoggingStubFailsTheBoot() {
        assertThatThrownBy(() -> new WabaGatewayGuard(env("prod"), List.of(new LoggingWabaProvisioningGateway())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("logging stand-in");
    }

    @Test
    void prodWithNoGatewayAtAllFailsTheBoot() {
        assertThatThrownBy(() -> new WabaGatewayGuard(env("prod"), List.of())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void prodWithTheSharedNumberGatewayBoots() {
        assertThatCode(() -> new WabaGatewayGuard(env("prod"), List.of(new SharedNumberWabaProvisioningGateway("http://comms.internal")))).doesNotThrowAnyException();
    }

    @Test
    void otherProfilesMayUseTheLoggingStub() {
        assertThatCode(() -> new WabaGatewayGuard(env("dev"), List.of(new LoggingWabaProvisioningGateway()))).doesNotThrowAnyException();
        assertThatCode(() -> new WabaGatewayGuard(env(), List.of())).doesNotThrowAnyException();
    }

    @Test
    void theProdGatewayFailsTheStepWhenNoCommsGatewayIsConfigured() {
        SharedNumberWabaProvisioningGateway g = new SharedNumberWabaProvisioningGateway(" ");
        assertThatThrownBy(() -> g.provisionNumber("acme")).isInstanceOf(IllegalStateException.class);
    }
}
