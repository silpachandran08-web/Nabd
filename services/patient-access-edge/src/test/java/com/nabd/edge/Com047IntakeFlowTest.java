package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * COM-047: the pre-visit Flow endpoint against Meta's documented crypto (RSA-OAEP SHA-256 wrapped AES key, AES-GCM body, flipped-IV answer,
 * HMAC-SHA256 request signature, AES-CBC+HMAC media). No Docker: the Core and Comms clients are mocks, the keys are generated here.
 */
class Com047IntakeFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final UUID TENANT = UUID.randomUUID();
    static final String TOKEN = TENANT + ".c29tZXJhbmRvbXRva2Vu";
    static final String SECRET = "test-app-secret";
    static final SecureRandom RNG = new SecureRandom();

    KeyPair rsa;
    CoreClient core;
    CommsClient comms;
    FlowMedia.Fetcher cdn;
    FlowEndpoint endpoint;
    byte[] cdnBody;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        rsa = g.generateKeyPair();
        core = mock(CoreClient.class);
        comms = mock(CommsClient.class);
        cdn = uri -> cdnBody;
        FlowCrypto crypto = new FlowCrypto(Base64.getEncoder().encodeToString(rsa.getPrivate().getEncoded()), JSON);
        VisitIntakeFlow flow = new VisitIntakeFlow(core, comms, new FlowMedia(List.of("whatsapp.net"), cdn));
        endpoint = new FlowEndpoint(crypto, flow, JSON, SECRET);
    }

    /** What Meta sends: a sealed body plus the wrapped key and IV; also returns the AES key and IV to open the answer. */
    record Sent(byte[] body, byte[] aes, byte[] iv) {
    }

    Sent meta(String json) throws Exception {
        byte[] aes = new byte[16], iv = new byte[16];
        RNG.nextBytes(aes);
        RNG.nextBytes(iv);
        Cipher o = Cipher.getInstance("RSA/ECB/OAEPPadding");
        o.init(Cipher.ENCRYPT_MODE, rsa.getPublic(), new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
        gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aes, "AES"), new GCMParameterSpec(128, iv));
        Map<String, String> m = Map.of("encrypted_flow_data", Base64.getEncoder().encodeToString(gcm.doFinal(json.getBytes(StandardCharsets.UTF_8))),
                "encrypted_aes_key", Base64.getEncoder().encodeToString(o.doFinal(aes)), "initial_vector", Base64.getEncoder().encodeToString(iv));
        return new Sent(JSON.writeValueAsBytes(m), aes, iv);
    }

    static String sign(byte[] body, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    JsonNode answer(Sent s, String base64) throws Exception {
        byte[] flipped = new byte[16];
        for (int i = 0; i < 16; i++) flipped[i] = (byte) ~s.iv()[i];
        Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
        gcm.init(Cipher.DECRYPT_MODE, new SecretKeySpec(s.aes(), "AES"), new GCMParameterSpec(128, flipped));
        return JSON.readTree(gcm.doFinal(Base64.getDecoder().decode(base64)));
    }

    JsonNode call(String requestJson) throws Exception {
        Sent s = meta(requestJson);
        var r = endpoint.receive(s.body(), sign(s.body(), SECRET));
        assertEquals(200, r.getStatusCode().value());
        return answer(s, r.getBody());
    }

    String exchange(String data) {
        return "{\"version\":\"3.0\",\"action\":\"data_exchange\",\"screen\":\"INTAKE\",\"flow_token\":\"" + TOKEN + "\",\"data\":" + data + "}";
    }

    // ---- crypto and signature (AC4)

    @Test
    void pingIsAnsweredWithTheSameKeyAndTheFlippedIv() throws Exception {
        JsonNode a = call("{\"version\":\"3.0\",\"action\":\"ping\"}");
        assertEquals("active", a.path("data").path("status").asString());
        assertEquals("3.0", a.path("version").asString());
    }

    @Test
    void invalidOrMissingSignatureIsRejectedBeforeAnythingIsDecrypted() throws Exception {
        Sent s = meta("{\"action\":\"ping\"}");
        assertEquals(432, endpoint.receive(s.body(), sign(s.body(), "another-secret")).getStatusCode().value());
        assertEquals(432, endpoint.receive(s.body(), null).getStatusCode().value());
        assertEquals(432, endpoint.receive(s.body(), "sha256=00").getStatusCode().value());
        byte[] tampered = Arrays.copyOf(s.body(), s.body().length);
        assertEquals(432, endpoint.receive(tampered, sign(new byte[]{1}, SECRET)).getStatusCode().value());
    }

    @Test
    void aSignedBodyThatCannotBeDecryptedGets421SoMetaRefetchesTheKey() throws Exception {
        byte[] junk = JSON.writeValueAsBytes(Map.of("encrypted_flow_data", "AAAA", "encrypted_aes_key", "AAAA", "initial_vector", "AAAA"));
        assertEquals(421, endpoint.receive(junk, sign(junk, SECRET)).getStatusCode().value());
        Sent s = meta("{\"action\":\"ping\"}"); // the right body sealed for a different key
        byte[] other = new String(s.body(), StandardCharsets.UTF_8).replaceFirst("\"encrypted_flow_data\":\"[^\"]{4}", "\"encrypted_flow_data\":\"AAAA").getBytes(StandardCharsets.UTF_8);
        assertEquals(421, endpoint.receive(other, sign(other, SECRET)).getStatusCode().value());
        assertThrows(IllegalStateException.class, () -> new FlowCrypto("not a key", JSON));
    }

    // ---- the form steps

    @Test
    void initShowsTheFormForAnOpenTokenAndTheClosedScreenOtherwise() throws Exception {
        when(core.intakeOpen(TENANT, TOKEN)).thenReturn(true);
        assertEquals("INTAKE", call("{\"action\":\"INIT\",\"flow_token\":\"" + TOKEN + "\"}").path("screen").asString());
        when(core.intakeOpen(TENANT, TOKEN)).thenReturn(false);
        assertEquals("UNAVAILABLE", call("{\"action\":\"INIT\",\"flow_token\":\"" + TOKEN + "\"}").path("screen").asString());
        assertEquals("UNAVAILABLE", call("{\"action\":\"INIT\",\"flow_token\":\"not-a-token\"}").path("screen").asString());
        assertEquals("UNAVAILABLE", call("{\"action\":\"INIT\"}").path("screen").asString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void submitCleansTheAnswersAndHandsThemToCoreAsTheyWere() throws Exception {
        when(core.submitIntake(eq(TENANT), eq(TOKEN), anyMap(), anyList())).thenReturn(true);
        JsonNode a = call(exchange("{\"reason_chips\":[\"check_up\",\"bogus\",\"check_up\",\"other\"],\"reason_text\":\"  routine  \",\"has_allergies\":\"yes\","
                + "\"allergies_text\":\"Penicillin, peanuts\\nPENICILLIN;;  \",\"medicines\":\"metformin\",\"card\":[]}"));
        assertEquals("SUCCESS", a.path("screen").asString());
        assertEquals(TOKEN, a.path("data").path("extension_message_response").path("params").path("flow_token").asString());
        ArgumentCaptor<Map<String, Object>> m = ArgumentCaptor.forClass(Map.class);
        verify(core).submitIntake(eq(TENANT), eq(TOKEN), m.capture(), eq(List.of()));
        assertEquals(List.of("check_up", "other"), m.getValue().get("reasonChips"));
        assertEquals("routine", m.getValue().get("reasonText"));
        assertEquals(true, m.getValue().get("hasAllergies"));
        assertEquals(List.of("Penicillin", "peanuts"), m.getValue().get("allergies"));
        assertEquals("metformin", m.getValue().get("medicines"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void noAllergiesDropsAnyListAndAMissingAnswerStaysOnTheForm() throws Exception {
        when(core.submitIntake(any(), any(), anyMap(), anyList())).thenReturn(true);
        call(exchange("{\"has_allergies\":\"no\",\"allergies_text\":\"penicillin\"}"));
        ArgumentCaptor<Map<String, Object>> m = ArgumentCaptor.forClass(Map.class);
        verify(core).submitIntake(any(), any(), m.capture(), anyList());
        assertEquals(List.of(), m.getValue().get("allergies"));
        assertEquals(false, m.getValue().get("hasAllergies"));
        JsonNode stay = call(exchange("{\"allergies_text\":\"x\"}"));
        assertEquals("INTAKE", stay.path("screen").asString());
        assertEquals(VisitIntakeFlow.ANSWER, stay.path("data").path("error_message").asString());
    }

    @Test
    void aUsedTokenShowsTheClosedScreenAndAnOutageKeepsThePatientOnTheForm() throws Exception {
        when(core.submitIntake(any(), any(), anyMap(), anyList())).thenReturn(false);
        assertEquals("UNAVAILABLE", call(exchange("{\"has_allergies\":\"no\"}")).path("screen").asString());
        when(core.submitIntake(any(), any(), anyMap(), anyList())).thenThrow(new Http.UpstreamDown("down", null));
        JsonNode a = call(exchange("{\"has_allergies\":\"no\"}"));
        assertEquals("INTAKE", a.path("screen").asString());
        assertEquals(VisitIntakeFlow.RETRY, a.path("data").path("error_message").asString());
    }

    @Test
    void tooManyAllergiesAreCappedAndNothingIsInterpreted() {
        String many = String.join(",", java.util.stream.IntStream.range(0, 15).mapToObj(i -> "a" + i).toList());
        assertEquals(VisitIntakeFlow.MAX_ALLERGIES, VisitIntakeFlow.allergies(many).size());
        assertEquals(100, VisitIntakeFlow.allergies("x".repeat(300)).get(0).length());
    }

    // ---- the card photo

    static final byte[] JPEG = new byte[64];

    static {
        JPEG[0] = (byte) 0xFF;
        JPEG[1] = (byte) 0xD8;
        JPEG[2] = (byte) 0xFF;
    }

    /** One media item as Meta describes it, with the CDN body (ciphertext + 10-byte tag) stored in cdnBody. */
    String photoItem(byte[] plain, String url, boolean tamper) throws Exception {
        byte[] key = new byte[32], hmacKey = new byte[32], iv = new byte[16];
        RNG.nextBytes(key);
        RNG.nextBytes(hmacKey);
        RNG.nextBytes(iv);
        Cipher cbc = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cbc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] ct = cbc.doFinal(plain);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
        mac.update(iv);
        byte[] tag = Arrays.copyOf(mac.doFinal(ct), 10);
        byte[] enc = new byte[ct.length + 10];
        System.arraycopy(ct, 0, enc, 0, ct.length);
        System.arraycopy(tag, 0, enc, ct.length, 10);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        String encHash = Base64.getEncoder().encodeToString(sha.digest(enc));
        String plainHash = Base64.getEncoder().encodeToString(sha.digest(plain));
        if (tamper) enc[0] ^= 1;
        cdnBody = enc;
        Base64.Encoder b = Base64.getEncoder();
        return "{\"cdn_url\":\"" + url + "\",\"file_name\":\"card.jpg\",\"encryption_metadata\":{\"encryption_key\":\"" + b.encodeToString(key) + "\",\"hmac_key\":\""
                + b.encodeToString(hmacKey) + "\",\"iv\":\"" + b.encodeToString(iv) + "\",\"plaintext_hash\":\"" + plainHash + "\",\"encrypted_hash\":\"" + encHash + "\"}}";
    }

    @Test
    void aCardPhotoIsDecryptedScannedByCommsAndItsRefIsPassedToCore() throws Exception {
        String ref = UUID.randomUUID().toString();
        when(comms.uploadFlowMedia(eq(TENANT), any(), eq("image/jpeg"))).thenReturn(new CommsClient.FlowUpload("STORED", ref));
        when(core.submitIntake(any(), any(), anyMap(), anyList())).thenReturn(true);
        String item = photoItem(JPEG, "https://scontent.whatsapp.net/v/x", false);
        assertEquals("SUCCESS", call(exchange("{\"has_allergies\":\"no\",\"card\":[" + item + "]}")).path("screen").asString());
        ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
        verify(comms).uploadFlowMedia(eq(TENANT), sent.capture(), eq("image/jpeg"));
        assertTrue(Arrays.equals(JPEG, sent.getValue()), "Comms gets the plain bytes");
        verify(core).submitIntake(any(), any(), anyMap(), eq(List.of(ref)));
    }

    @Test
    void anInfectedOrTamperedOrForeignPhotoIsRefusedAndNothingIsSaved() throws Exception {
        when(comms.uploadFlowMedia(any(), any(), any())).thenReturn(new CommsClient.FlowUpload("QUARANTINED", null));
        for (String item : List.of(photoItem(JPEG, "https://scontent.whatsapp.net/v/x", false), photoItem(JPEG, "https://scontent.whatsapp.net/v/x", true),
                photoItem(JPEG, "https://evil.example.test/x", false), photoItem(JPEG, "http://scontent.whatsapp.net/x", false),
                photoItem(JPEG, "https://whatsapp.net.evil.test/x", false), photoItem(JPEG, "https://user@scontent.whatsapp.net/x", false))) {
            JsonNode a = call(exchange("{\"has_allergies\":\"no\",\"card\":[" + item + "]}"));
            assertEquals("INTAKE", a.path("screen").asString());
            assertEquals(VisitIntakeFlow.PHOTO, a.path("data").path("error_message").asString());
        }
        verify(core, never()).submitIntake(any(), any(), anyMap(), anyList());
    }

    @Test
    void mediaOpensOnlyForTheListedHostsOverHttps() throws Exception {
        FlowMedia m = new FlowMedia(List.of("whatsapp.net"), uri -> cdnBody);
        String ok = photoItem(JPEG, "https://mmg.whatsapp.net/a", false);
        assertEquals(64, m.open(JSON.readTree(ok)).length);
        for (String bad : List.of("https://127.0.0.1/a", "https://whatsapp.net:8443/a", "file:///etc/passwd", "https://notwhatsapp.net/a")) {
            assertThrows(FlowMedia.Unusable.class, () -> m.open(JSON.readTree(ok.replace("https://mmg.whatsapp.net/a", bad))), bad);
        }
    }

    // ---- the Flow definition

    @Test
    void theFlowDefinitionMatchesWhatTheEndpointReads() throws Exception {
        JsonNode def = JSON.readTree(getClass().getResourceAsStream("/flows/visit_intake.json"));
        assertEquals("3.0", def.path("data_api_version").asString());
        JsonNode intake = def.path("screens").get(0);
        assertEquals("INTAKE", intake.path("id").asString());
        JsonNode children = intake.path("layout").path("children");
        JsonNode form = null;
        for (JsonNode c : children) if ("Form".equals(c.path("type").asString())) form = c;
        assertFalse(form == null);
        java.util.Set<String> chipIds = new java.util.HashSet<>();
        java.util.Set<String> payload = new java.util.HashSet<>();
        for (JsonNode f : form.path("children")) {
            if ("ChipsSelector".equals(f.path("type").asString())) f.path("data-source").forEach(o -> chipIds.add(o.path("id").asString()));
            if ("Footer".equals(f.path("type").asString())) f.path("on-click-action").path("payload").propertyNames().forEach(payload::add);
        }
        assertEquals(VisitIntakeFlow.REASONS, chipIds);
        assertEquals(java.util.Set.of("reason_chips", "reason_text", "has_allergies", "allergies_text", "medicines", "card"), payload);
        assertEquals(java.util.Set.of("INTAKE", "SUCCESS", "UNAVAILABLE"), new java.util.HashSet<>(def.path("screens").valueStream().map(s -> s.path("id").asString()).toList()));
    }
}
