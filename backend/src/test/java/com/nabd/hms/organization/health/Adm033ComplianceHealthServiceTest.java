package com.nabd.hms.organization.health;

import com.nabd.hms.common.TenantScope;
import com.nabd.hms.organization.api.ComplianceLightProvider;
import com.nabd.hms.organization.api.ComplianceLightProvider.Light;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-033 resilience (no Docker): a source that throws or is late shows 'unknown' and the other eight still render, in the card's order; a clean card is cached for 5 minutes. */
class Adm033ComplianceHealthServiceTest {

    private static final UUID TENANT = UUID.randomUUID();

    private static class Fake implements ComplianceLightProvider {
        final String code;
        final java.util.function.Supplier<Light> body;
        final AtomicInteger calls = new AtomicInteger();

        Fake(String code, java.util.function.Supplier<Light> body) {
            this.code = code;
            this.body = body;
        }

        public String code() { return code; }
        public String fixUrl() { return "/fix/" + code; }

        public Light light() {
            calls.incrementAndGet();
            return body.get();
        }
    }

    private static Fake ok(String code) {
        return new Fake(code, () -> new Light(code, "green", "fine", "/fix/" + code));
    }

    private static TenantScope scope() {
        TenantScope s = Mockito.mock(TenantScope.class);
        Mockito.when(s.run(Mockito.any(UUID.class), Mockito.<Supplier<Object>>any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        return s;
    }

    private static List<ComplianceLightProvider> nine(Fake... replace) {
        List<ComplianceLightProvider> all = new ArrayList<>();
        for (String code : ComplianceHealthService.ORDER) {
            Fake r = null;
            for (Fake f : replace) if (f.code.equals(code)) r = f;
            all.add(r != null ? r : ok(code));
        }
        java.util.Collections.reverse(all); // the service sorts them
        return all;
    }

    @Test
    void nineLightsComeInTheCardsOrderWhateverOrderTheBeansAreInjectedIn() {
        ComplianceHealthService s = new ComplianceHealthService(nine(), scope(), Clock.systemUTC(), 500);
        assertThat(s.card(TENANT).lights()).extracting(Light::code).containsExactlyElementsOf(ComplianceHealthService.ORDER);
        assertThat(s.card(TENANT).lights()).allMatch(l -> l.status().equals("green"));
    }

    @Test
    void aSourceThatThrowsShowsUnknownAndTheOthersStillRender() {
        Fake down = new Fake("licences", () -> { throw new IllegalStateException("source module down"); });
        ComplianceHealthService s = new ComplianceHealthService(nine(down), scope(), Clock.systemUTC(), 500);
        List<Light> lights = s.card(TENANT).lights();
        assertThat(lights).hasSize(9);
        assertThat(lights.get(0)).extracting(Light::code, Light::status, Light::fixUrl).containsExactly("licences", "unknown", "/fix/licences");
        assertThat(lights.get(0).summary()).doesNotContain("source module down");
        assertThat(lights.subList(1, 9)).allMatch(l -> l.status().equals("green"));
    }

    @Test
    void aSourceThatIsLateIsGivenUpAfterTheBudgetNotWaitedFor() {
        Fake slow = new Fake("dpa", () -> { try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } return new Light("dpa", "green", "late", null); });
        ComplianceHealthService s = new ComplianceHealthService(nine(slow), scope(), Clock.systemUTC(), 200);
        long t0 = System.nanoTime();
        List<Light> lights = s.card(TENANT).lights();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(1500));
        assertThat(lights.stream().filter(l -> l.code().equals("dpa")).findFirst().orElseThrow().status()).isEqualTo("unknown");
        assertThat(lights.stream().filter(l -> !l.code().equals("dpa"))).hasSize(8).allMatch(l -> l.status().equals("green"));
    }

    @Test
    void aCleanCardIsCachedFiveMinutesPerClinicAndACardWithAnUnknownLightIsNot() {
        Fake counted = ok("retention");
        Instant[] now = {Instant.parse("2026-12-01T10:00:00Z")};
        Clock clock = new Clock() {
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(java.time.ZoneId z) { return this; }
            public Instant instant() { return now[0]; }
        };
        ComplianceHealthService s = new ComplianceHealthService(nine(counted), scope(), clock, 500);
        s.card(TENANT);
        now[0] = now[0].plus(Duration.ofMinutes(4));
        s.card(TENANT);
        assertThat(counted.calls.get()).as("served from the cache inside 5 minutes").isEqualTo(1);
        s.card(UUID.randomUUID());
        assertThat(counted.calls.get()).as("another clinic has its own card").isEqualTo(2);
        now[0] = now[0].plus(Duration.ofMinutes(2));
        s.card(TENANT);
        assertThat(counted.calls.get()).as("expired after 5 minutes").isEqualTo(3);
        Fake down = new Fake("breach_drill", () -> { throw new IllegalStateException("x"); });
        ComplianceHealthService u = new ComplianceHealthService(nine(down, counted), scope(), clock, 500);
        int before = counted.calls.get();
        u.card(TENANT);
        u.card(TENANT);
        assertThat(counted.calls.get() - before).as("an unknown light is retried at the next load").isEqualTo(2);
    }

    @Test
    void evictForgetsTheCachedCard() {
        Fake counted = ok("dpa");
        ComplianceHealthService s = new ComplianceHealthService(nine(counted), scope(), Clock.systemUTC(), 500);
        s.card(TENANT);
        s.evict(TENANT);
        s.card(TENANT);
        assertThat(counted.calls.get()).isEqualTo(2);
    }
}
