package com.nabd.edge;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

/**
 * Fixed one-minute windows in Valkey. Keys carry only hashes (phone: the contact hash; IP: sha-256 prefix), never raw values.
 * Fails open when Valkey is down (counted in edge_rate_limit_fail_open_total and alerted), same stance as Core.
 */
@Component
public class RateLimiter {

    /** ALLOW within the limit; NOTIFY exactly once per window on the first excess (the caller says "Please wait"); DROP after. */
    public enum Decision { ALLOW, NOTIFY, DROP }

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);
    private final StringRedisTemplate valkey;
    private final EdgeProperties props;
    private final Clock clock;
    private final MeterRegistry meters;

    RateLimiter(StringRedisTemplate valkey, EdgeProperties props, Clock clock, MeterRegistry meters) {
        this.valkey = valkey;
        this.props = props;
        this.clock = clock;
        this.meters = meters;
    }

    public Decision phone(UUID tenantId, String contactHash) {
        return check("phone", "edge:rl:phone:{" + tenantId + "}:" + contactHash, props.phonePerMin());
    }

    public Decision ip(String ipHash) {
        return check("ip", "edge:rl:ip:" + ipHash, props.ipPerMin());
    }

    /** ACC-047: OTP sends per hour. phoneHash is the sha-256 of the phone digits, ipHash a sha-256 prefix; both are counted per clinic page. */
    public Decision otpPhone(UUID tenantId, String phoneHash) {
        return check("otp_phone", "edge:rl:otp:phone:{" + tenantId + "}:" + phoneHash, 5, 3_600_000L);
    }

    public Decision otpIp(String ipHash) {
        return check("otp_ip", "edge:rl:otp:ip:" + ipHash, 20, 3_600_000L);
    }

    private Decision check(String dimension, String key, int limit) {
        return check(dimension, key, limit, 60_000L);
    }

    private Decision check(String dimension, String key, int limit, long windowMs) {
        try {
            String k = key + ":" + clock.millis() / windowMs;
            Long n = valkey.opsForValue().increment(k);
            valkey.expire(k, Duration.ofMillis(windowMs + 30_000L));
            if (n == null || n <= limit) {
                return Decision.ALLOW;
            }
            meters.counter("edge_rate_limited_total", "dimension", dimension).increment();
            return n == limit + 1 ? Decision.NOTIFY : Decision.DROP;
        } catch (RuntimeException e) {
            meters.counter("edge_rate_limit_fail_open_total", "dimension", dimension).increment();
            log.warn("rate limit check failed open, dimension={}", dimension);
            return Decision.ALLOW;
        }
    }
}
