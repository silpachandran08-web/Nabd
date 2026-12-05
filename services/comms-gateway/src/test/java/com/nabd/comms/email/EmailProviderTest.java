package com.nabd.comms.email;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** COM-029.1/.3: the SNS signature check and the SES notification parser (no network: the signing certificate is a stub). */
class EmailProviderTest {

    static final ObjectMapper JSON = JsonMapper.builder().build();
    static final String CERT_URL = "https://sns.ap-south-1.amazonaws.com/SimpleNotificationService-test.pem";
    static final java.time.Clock CLOCK = java.time.Clock.fixed(java.time.Instant.parse("2026-12-05T05:00:00Z"), java.time.ZoneOffset.UTC);
    static final String TOPIC = "arn:aws:sns:ap-south-1:111122223333:nabd-ses-events";

    static KeyPair keys;
    static X509Certificate cert;

    static {
        try {
            keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        cert = Mockito.mock(X509Certificate.class);
        Mockito.when(cert.getPublicKey()).thenReturn(keys.getPublic());
    }

    static HttpEmailProvider provider(Set<String> topics) {
        return new HttpEmailProvider("ses", "http://127.0.0.1:9", "k", JSON, topics, url -> cert, CLOCK, java.time.Duration.ofMinutes(15));
    }

    static byte[] sns(String message, String certUrl, boolean tamper) throws Exception {
        String unsigned = "Message\n" + message + "\nMessageId\nm-1\nTimestamp\n2026-12-05T05:00:00.000Z\nTopicArn\n" + TOPIC + "\nType\nNotification\n";
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(keys.getPrivate());
        s.update(unsigned.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("Type", "Notification");
        m.put("MessageId", "m-1");
        m.put("TopicArn", TOPIC);
        m.put("Message", tamper ? message + " " : message);
        m.put("Timestamp", "2026-12-05T05:00:00.000Z");
        m.put("SignatureVersion", "2");
        m.put("Signature", Base64.getEncoder().encodeToString(s.sign()));
        m.put("SigningCertURL", certUrl);
        return JSON.writeValueAsBytes(m);
    }

    static final String BOUNCE = "{\"notificationType\":\"Bounce\",\"mail\":{\"messageId\":\"ses-1\"},\"bounce\":{\"bounceType\":\"Permanent\","
            + "\"bouncedRecipients\":[{\"emailAddress\":\"Gone@Example.com\"}]}}";

    @Test
    void aValidSignatureIsAuthenticAndATamperedBodyIsNot() throws Exception {
        assertThat(provider(Set.of(TOPIC)).authentic(sns(BOUNCE, CERT_URL, false))).isTrue();
        assertThat(provider(Set.of(TOPIC)).authentic(sns(BOUNCE, CERT_URL, true))).isFalse();
    }

    @Test
    void noConfiguredTopicsRefusesEveryMessage() throws Exception {
        assertThat(provider(Set.of()).authentic(sns(BOUNCE, CERT_URL, false))).isFalse();
    }

    @Test
    void aMessageOutsideTheAgeWindowIsRefused() throws Exception {
        var late = new HttpEmailProvider("ses", "http://127.0.0.1:9", "k", JSON, Set.of(TOPIC), url -> cert,
                java.time.Clock.fixed(java.time.Instant.parse("2026-12-05T05:20:00Z"), java.time.ZoneOffset.UTC), java.time.Duration.ofMinutes(15));
        assertThat(late.authentic(sns(BOUNCE, CERT_URL, false))).isFalse();
        var early = new HttpEmailProvider("ses", "http://127.0.0.1:9", "k", JSON, Set.of(TOPIC), url -> cert,
                java.time.Clock.fixed(java.time.Instant.parse("2026-12-05T04:00:00Z"), java.time.ZoneOffset.UTC), java.time.Duration.ofMinutes(15));
        assertThat(early.authentic(sns(BOUNCE, CERT_URL, false))).isFalse();
    }

    @Test
    void aCertificateUrlOutsideAmazonSnsOrATopicOutsideTheAllowListIsRefused() throws Exception {
        assertThat(provider(Set.of(TOPIC)).authentic(sns(BOUNCE, "https://evil.example.com/cert.pem", false))).isFalse();
        assertThat(provider(Set.of(TOPIC)).authentic(sns(BOUNCE, "http://sns.ap-south-1.amazonaws.com/c.pem", false))).isFalse();
        assertThat(provider(Set.of("arn:aws:sns:ap-south-1:999:other")).authentic(sns(BOUNCE, CERT_URL, false))).isFalse();
        assertThat(provider(Set.of(TOPIC)).authentic(sns(BOUNCE, CERT_URL, false))).isTrue();
        assertThat(provider(Set.of(TOPIC)).authentic("not json".getBytes(StandardCharsets.UTF_8))).isFalse();
    }

    @Test
    void permanentBounceAndComplaintBecomeEventsTransientBounceAndHandshakeDoNot() throws Exception {
        var p = provider(Set.of(TOPIC));
        assertThat(p.parseEvents(sns(BOUNCE, CERT_URL, false))).containsExactly(new EmailProvider.Event("ses-1", "hard_bounce", "Gone@Example.com"));
        String soft = BOUNCE.replace("Permanent", "Transient");
        assertThat(p.parseEvents(sns(soft, CERT_URL, false))).isEmpty();
        String complaint = "{\"notificationType\":\"Complaint\",\"mail\":{\"messageId\":\"ses-2\"},\"complaint\":{\"complainedRecipients\":[{\"emailAddress\":\"a@b.co\"}]}}";
        assertThat(p.parseEvents(sns(complaint, CERT_URL, false))).containsExactly(new EmailProvider.Event("ses-2", "complaint", "a@b.co"));
        String delivery = "{\"notificationType\":\"Delivery\",\"mail\":{\"messageId\":\"ses-3\"},\"delivery\":{}}";
        assertThat(p.parseEvents(sns(delivery, CERT_URL, false))).containsExactly(new EmailProvider.Event("ses-3", "delivered", null));
        assertThat(p.parseEvents("{\"Type\":\"SubscriptionConfirmation\"}".getBytes(StandardCharsets.UTF_8))).isEmpty();
        assertThatThrownBy(() -> p.parseEvents("{\"x\":1}".getBytes(StandardCharsets.UTF_8))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> p.parseEvents("zzz".getBytes(StandardCharsets.UTF_8))).isInstanceOf(IllegalArgumentException.class);
        assertThat(List.of()).isEmpty();
    }
}
