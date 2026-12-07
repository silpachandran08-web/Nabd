package com.nabd.hms.clinical;

import com.nabd.hms.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CLN-059: picks the adapter from {@code nabd.tele.provider} (mock | daily | 100ms; default mock). The partner choice and its pricing are a
 * founder decision (DECISIONS_PENDING), so no partner key is read here: "daily" and "100ms" select an adapter that refuses every call with
 * 503 VIDEO_PARTNER_NOT_CONFIGURED until the real adapter is written against a signed partner contract. The mock makes no network call.
 */
@Configuration
class TeleVideoProviders {

    @Bean
    TeleVideoProvider teleVideoProvider(@Value("${nabd.tele.provider:mock}") String choice) {
        return switch (choice) {
            case "mock" -> new Mock();
            case "daily", "100ms" -> new NotConfigured(choice);
            default -> throw new IllegalStateException("nabd.tele.provider must be mock, daily or 100ms");
        };
    }

    /** No network: links point at a reserved .invalid host. Remembers what each room was asked for, so tests can check recording and region. */
    static final class Mock implements TeleVideoProvider {
        record Asked(String region, boolean recording) {
        }

        private static final SecureRandom RANDOM = new SecureRandom();
        private final Map<String, Asked> rooms = new ConcurrentHashMap<>();

        @Override
        public String name() {
            return "mock";
        }

        @Override
        public Room createRoom(UUID tenantId, UUID sessionId, String region, boolean recording) {
            String ref = "mock-" + sessionId;
            rooms.putIfAbsent(ref, new Asked(region, recording));
            return new Room(name(), ref);
        }

        @Override
        public String joinUrl(Room room, String role, Instant expiresAt) {
            byte[] raw = new byte[16];
            RANDOM.nextBytes(raw);
            return "https://video.mock.invalid/r/" + room.ref() + "?role=" + role + "&exp=" + expiresAt.getEpochSecond() + "&t=" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        }

        Asked asked(String ref) {
            return rooms.get(ref);
        }
    }

    static final class NotConfigured implements TeleVideoProvider {
        private final String partner;

        NotConfigured(String partner) {
            this.partner = partner;
        }

        @Override
        public String name() {
            return partner;
        }

        @Override
        public Room createRoom(UUID tenantId, UUID sessionId, String region, boolean recording) {
            throw unavailable();
        }

        @Override
        public String joinUrl(Room room, String role, Instant expiresAt) {
            throw unavailable();
        }

        private static ApiException unavailable() {
            return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "VIDEO_PARTNER_NOT_CONFIGURED", "Video partner not configured",
                    "No video partner is connected for this clinic's region yet.");
        }
    }
}
