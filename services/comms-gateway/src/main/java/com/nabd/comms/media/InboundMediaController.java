package com.nabd.comms.media;

import com.nabd.comms.inbox.InboxException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/** COM-033: the Comms side of media. Core is the only caller (it has checked inbox:view / inbox:edit); same internal-token rule as the rest of the inbox. */
@RestController
@RequestMapping("/internal/v1/inbox")
@ConditionalOnProperty("comms.field-key")
public class InboundMediaController {

    record AttachedRequest(UUID encounterId, UUID documentId) {}

    private final InboundMediaService media;
    private final byte[] token;

    InboundMediaController(InboundMediaService media, @Value("${comms.internal-token:}") String token) {
        this.media = media;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/messages/{messageId}/media")
    InboundMediaService.Info info(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader("X-Tenant-Id") UUID tenant, @PathVariable UUID messageId) {
        auth(t);
        return media.infoForMessage(tenant, messageId);
    }

    @GetMapping("/media/{mediaRef}/content")
    ResponseEntity<byte[]> content(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader("X-Tenant-Id") UUID tenant, @PathVariable UUID mediaRef) {
        auth(t);
        InboundMediaService.Content c = media.content(tenant, mediaRef);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(c.mime())).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(c.bytes());
    }

    @PostMapping("/messages/{messageId}/media/attached")
    InboundMediaService.Attached attached(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader("X-Tenant-Id") UUID tenant,
                                         @PathVariable UUID messageId, @RequestBody AttachedRequest body) {
        auth(t);
        if (body.encounterId() == null || body.documentId() == null) throw new InboxException(HttpStatus.BAD_REQUEST, "ENCOUNTER_REQUIRED");
        return media.markAttached(tenant, messageId, body.encounterId(), body.documentId());
    }

    /** COM-047: the Edge hands over one decrypted Flow photo (raw bytes; the type in the mime parameter). Always 200: the outcome says what happened. */
    @PostMapping(value = "/flow-media", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    InboundMediaService.Uploaded flowMedia(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader("X-Tenant-Id") UUID tenant,
                                           @org.springframework.web.bind.annotation.RequestParam String mime, @RequestBody byte[] bytes) {
        auth(t);
        return media.ingestUpload(tenant, bytes, mime);
    }

    private void auth(String presented) {
        if (token.length == 0 || presented == null || !MessageDigest.isEqual(token, presented.getBytes(StandardCharsets.UTF_8))) {
            throw new InboxException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        }
    }
}
