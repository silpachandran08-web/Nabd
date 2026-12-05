package com.nabd.comms.media;

import java.util.Optional;
import java.util.UUID;

/** COM-033: the three things the media pipeline needs from outside. Each is a port so tests (and a later real adapter) plug in. */
public final class MediaPorts {

    private MediaPorts() {}

    public record Downloaded(byte[] bytes, String mime) {}

    /** Meta's media endpoint (id -> short-lived URL -> bytes), already authenticated for the sender account. Never logs a URL or a body. */
    public interface MetaMedia {
        /** @throws Expired when Meta no longer serves the id (its URL validity window passed); any other failure is a RuntimeException. */
        Downloaded fetch(UUID tenantId, UUID senderAccountId, String metaMediaId) throws Expired;
    }

    public static class Expired extends Exception {
        public Expired() {
            super("media expired");
        }
    }

    /** The antivirus engine. */
    public interface MediaScanner {
        boolean infected(byte[] data);
    }

    /** Encrypted object storage: the service hands over ciphertext only, under a key that starts with the tenant id. */
    public interface MediaObjectStore {
        void put(String objectKey, byte[] ciphertext);

        Optional<byte[]> get(String objectKey);
    }
}
