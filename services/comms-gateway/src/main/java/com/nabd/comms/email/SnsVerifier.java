package com.nabd.comms.email;

import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * COM-029.3: the SNS message signature (what SES bounce and complaint notifications ride on). The signing certificate is fetched from the
 * message's SigningCertURL only when that is https on an sns.*.amazonaws.com host; the string to sign is built from the fields SNS documents
 * for the message type; SignatureVersion 1 = SHA1withRSA, 2 = SHA256withRSA. {@code allowedTopics} pins the TopicArn and must not be empty (no topics configured = every message refused);
 * the message Timestamp must lie within {@code maxAge} of now (a small future skew is tolerated) so captured notifications cannot be replayed.
 */
final class SnsVerifier {

    private static final Pattern CERT_URL = Pattern.compile("https://sns\\.[a-z0-9-]+\\.amazonaws\\.com(\\.cn)?/[A-Za-z0-9_./-]+\\.pem");
    private static final List<String> NOTIFICATION = List.of("Message", "MessageId", "Subject", "Timestamp", "TopicArn", "Type");
    private static final List<String> HANDSHAKE = List.of("Message", "MessageId", "SubscribeURL", "Timestamp", "Token", "TopicArn", "Type");

    private final Function<String, X509Certificate> certs;
    private final Set<String> allowedTopics;
    private final Clock clock;
    private final Duration maxAge;

    SnsVerifier(Function<String, X509Certificate> certs, Set<String> allowedTopics, Clock clock, Duration maxAge) {
        this.certs = certs;
        this.allowedTopics = allowedTopics;
        this.clock = clock;
        this.maxAge = maxAge;
    }

    boolean verify(JsonNode m) {
        try {
            String type = m.path("Type").asString("");
            String url = m.path("SigningCertURL").asString("");
            String version = m.path("SignatureVersion").asString("");
            if (!CERT_URL.matcher(url).matches() || !(version.equals("1") || version.equals("2")) || !m.hasNonNull("Signature")) {
                return false;
            }
            if (allowedTopics.isEmpty() || !allowedTopics.contains(m.path("TopicArn").asString(""))) {
                return false;
            }
            Instant sent = Instant.parse(m.path("Timestamp").asString(""));
            Instant now = clock.instant();
            if (sent.isBefore(now.minus(maxAge)) || sent.isAfter(now.plus(Duration.ofMinutes(2)))) {
                return false;
            }
            List<String> fields = type.equals("Notification") ? NOTIFICATION : type.equals("SubscriptionConfirmation") || type.equals("UnsubscribeConfirmation") ? HANDSHAKE : null;
            if (fields == null) {
                return false;
            }
            StringBuilder sb = new StringBuilder();
            for (String f : fields) {
                if (m.hasNonNull(f)) {
                    sb.append(f).append('\n').append(m.path(f).asString()).append('\n');
                }
            }
            Signature s = Signature.getInstance(version.equals("1") ? "SHA1withRSA" : "SHA256withRSA");
            s.initVerify(certs.apply(url));
            s.update(sb.toString().getBytes(StandardCharsets.UTF_8));
            return s.verify(Base64.getDecoder().decode(m.path("Signature").asString()));
        } catch (Exception e) { // an unfetchable certificate or garbage signature is simply "not authentic"
            return false;
        }
    }
}
