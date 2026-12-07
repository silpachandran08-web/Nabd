package com.nabd.edge;

import tools.jackson.databind.JsonNode;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * COM-047: a photo picked in the pre-visit Flow arrives as a CDN address plus the keys to open it (AES-256-CBC with a 10-byte HMAC-SHA256
 * tag, both hashes checked). The address is untrusted input: https only, host on the allow-list, no redirects, size capped. The bytes
 * are PHI: never logged, never kept; they go straight to the Comms Gateway's scanner.
 */
class FlowMedia {

    static final int MAX_BYTES = 10 * 1024 * 1024;

    /** The picture could not be fetched or opened; the patient is asked to try another or skip it. */
    static final class Unusable extends Exception {
        Unusable(String reason) {
            super(reason);
        }
    }

    interface Fetcher {
        byte[] get(URI uri) throws IOException;
    }

    private final List<String> hostSuffixes;
    private final Fetcher fetcher;

    FlowMedia(List<String> hostSuffixes, Fetcher fetcher) {
        this.hostSuffixes = hostSuffixes;
        this.fetcher = fetcher;
    }

    static Fetcher httpFetcher() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
        return uri -> {
            try {
                HttpResponse<byte[]> r = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() != 200 || r.body().length > MAX_BYTES + 16 + 10) {
                    throw new IOException("media not served");
                }
                return r.body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        };
    }

    /** The plain bytes of one Flow media item ({cdn_url, file_name, encryption_metadata}). */
    byte[] open(JsonNode item) throws Unusable {
        URI uri;
        try {
            uri = URI.create(item.path("cdn_url").asString(""));
        } catch (IllegalArgumentException e) {
            throw new Unusable("address");
        }
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                || hostSuffixes.stream().noneMatch(s -> host.equals(s) || host.endsWith("." + s))) {
            throw new Unusable("host");
        }
        JsonNode m = item.path("encryption_metadata");
        try {
            byte[] enc = fetcher.get(uri);
            if (enc.length < 26 || enc.length > MAX_BYTES + 26) {
                throw new Unusable("size");
            }
            byte[] key = b64(m, "encryption_key"), hmacKey = b64(m, "hmac_key"), iv = b64(m, "iv");
            if (!MessageDigest.isEqual(sha256(enc), b64(m, "encrypted_hash"))) {
                throw new Unusable("hash");
            }
            byte[] cipherText = Arrays.copyOfRange(enc, 0, enc.length - 10);
            byte[] tag = Arrays.copyOfRange(enc, enc.length - 10, enc.length);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            mac.update(iv);
            if (!MessageDigest.isEqual(Arrays.copyOf(mac.doFinal(cipherText), 10), tag)) {
                throw new Unusable("mac");
            }
            Cipher cbc = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cbc.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            byte[] plain = cbc.doFinal(cipherText);
            if (plain.length > MAX_BYTES || !MessageDigest.isEqual(sha256(plain), b64(m, "plaintext_hash"))) {
                throw new Unusable("plaintext");
            }
            return plain;
        } catch (IOException | GeneralSecurityException | RuntimeException e) { // an Unusable thrown above passes straight through
            throw new Unusable("open");
        }
    }

    private static byte[] b64(JsonNode m, String field) {
        return Base64.getDecoder().decode(m.path(field).asString(""));
    }

    private static byte[] sha256(byte[] b) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(b);
    }
}
