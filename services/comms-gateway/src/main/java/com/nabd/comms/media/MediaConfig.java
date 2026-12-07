package com.nabd.comms.media;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * COM-033 defaults, each replaceable by declaring your own bean.
 * shortcut: the scanner only knows the EICAR test string (same stand-in as Core's EicarVirusScanner), swap for ClamAV with PLT-029's engine;
 * the store is a directory (ciphertext only), swap for the S3/R2 bucket adapter; there is no real Meta download adapter yet (see the story report),
 * so until one is declared every fetch fails as DOWNLOAD_FAILED and staff see "Media unavailable".
 */
@Configuration
@ConditionalOnProperty("comms.field-key")
class MediaConfig {

    @Bean
    @ConditionalOnMissingBean
    MediaPorts.MediaScanner mediaScanner() {
        return d -> new String(d, StandardCharsets.ISO_8859_1).contains("EICAR-STANDARD-ANTIVIRUS-TEST-FILE");
    }

    @Bean
    @ConditionalOnMissingBean
    MediaPorts.MetaMedia metaMedia() {
        return (tenant, sender, id) -> {
            throw new IllegalStateException("no Meta media adapter configured");
        };
    }

    @Bean
    @ConditionalOnMissingBean
    MediaPorts.MediaObjectStore mediaObjectStore(@Value("${comms.media.dir:${java.io.tmpdir}/nabd-comms-media}") String dir) {
        Path root = Path.of(dir).toAbsolutePath().normalize();
        return new MediaPorts.MediaObjectStore() {
            @Override
            public void put(String key, byte[] ciphertext) {
                try {
                    Path p = resolve(key);
                    Files.createDirectories(p.getParent());
                    Files.write(p, ciphertext);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public Optional<byte[]> get(String key) {
                try {
                    Path p = resolve(key);
                    return Files.exists(p) ? Optional.of(Files.readAllBytes(p)) : Optional.empty();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }

            private Path resolve(String key) {
                Path p = root.resolve(key).normalize();
                if (!p.startsWith(root) || !key.matches("tenant/[0-9a-f-]{36}/[0-9a-f-]{36}")) throw new IllegalArgumentException("bad key");
                return p;
            }
        };
    }
}
