package com.nabd.hms.shared.files;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Optional;

/** PLT-029: S3-compatible object store port. Two private buckets: quarantine (unscanned) and clean (tenant/{tenantId}/...). */
public interface ObjectStorage {

    enum Bucket { QUARANTINE, CLEAN }

    /** A URL that allows exactly one PUT (at most maxBytes) or GET of exactly this object, until the TTL ends. */
    String presign(boolean put, Bucket bucket, String key, Duration ttl, long maxBytes);

    void put(Bucket bucket, String key, byte[] data);

    Optional<byte[]> get(Bucket bucket, String key);

    /** ADM-015: streams length bytes in (an export can be gigabytes). The default buffers; adapters override it. */
    default void put(Bucket bucket, String key, InputStream in, long length) {
        try {
            put(bucket, key, in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** ADM-015: the object as a stream the caller closes. */
    default Optional<InputStream> open(Bucket bucket, String key) {
        return get(bucket, key).map(ByteArrayInputStream::new);
    }

    void delete(Bucket bucket, String key);
}
