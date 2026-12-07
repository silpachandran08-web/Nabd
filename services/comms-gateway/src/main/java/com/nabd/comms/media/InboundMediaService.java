package com.nabd.comms.media;

import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.inbox.InboxException;
import com.nabd.comms.events.StreamEventPublisher;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * COM-033: downloads what a patient sent, checks it, scans it and stores it encrypted; staff read it only through {@link #content}.
 * Media is PHI: nothing here logs bytes, a Meta URL or a media id, and the object key holds only the tenant and row ids.
 * shortcut: one platform field key encrypts every tenant's media (the per-tenant key is PLT-034's); upgrade when tenant data keys reach Comms.
 */
@Service
@ConditionalOnProperty("comms.field-key")
public class InboundMediaService {

    public static final long MAX_BYTES = 16L * 1024 * 1024; // Meta's audio limit
    public static final Set<String> TYPES = Set.of("audio/ogg", "audio/mpeg", "audio/mp4", "audio/aac", "audio/amr", "image/jpeg", "image/png", "image/webp");

    public enum Outcome { STORED, UNSUPPORTED, QUARANTINED, UNAVAILABLE }

    public record Info(UUID mediaRef, String status, String mime, Long sizeBytes, UUID patientRef, java.time.Instant receivedAt, UUID attachedEncounterId, UUID attachedDocumentId) {}

    public record Attached(UUID mediaRef, UUID encounterId, UUID documentId) {}

    public record Content(String mime, byte[] bytes) {}

    /** COM-047: the id to hand to Core when the outcome is STORED (null otherwise). */
    public record Uploaded(Outcome outcome, UUID mediaRef) {}

    /** The file types a Flow photo picker can send. */
    public static final Set<String> FLOW_TYPES = Set.of("image/jpeg", "image/png", "image/webp");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FieldCrypto crypto;
    private final MediaPorts.MetaMedia meta;
    private final MediaPorts.MediaScanner scanner;
    private final MediaPorts.MediaObjectStore store;
    private final StreamEventPublisher events;
    private final Clock clock;

    public InboundMediaService(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, MediaPorts.MetaMedia meta, MediaPorts.MediaScanner scanner,
                               MediaPorts.MediaObjectStore store, StreamEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.crypto = crypto;
        this.meta = meta;
        this.scanner = scanner;
        this.store = store;
        this.events = events;
        this.clock = clock;
    }

    /**
     * Processes the media of a stored inbound message (the row whose media_ref is mediaRef). Idempotent: a clean row is not fetched again;
     * a failed row is retried. The caller sends the polite reply for UNSUPPORTED and QUARANTINED ("We could not open that file").
     */
    public Outcome ingest(UUID tenantId, UUID senderAccountId, UUID mediaRef, String metaMediaId, String declaredMime) {
        String mime = normalise(declaredMime);
        UUID messageId = tx.execute(s -> {
            bind(tenantId);
            List<String> st = jdbc.query("SELECT scan_status FROM inbound_media WHERE id = ?", (rs, i) -> rs.getString(1), mediaRef);
            if (!st.isEmpty() && "clean".equals(st.get(0))) return null;
            List<UUID> m = jdbc.query("SELECT id FROM inbound_messages WHERE media_ref = ?", (rs, i) -> rs.getObject(1, UUID.class), mediaRef);
            if (m.isEmpty()) throw new InboxException(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND");
            jdbc.update("""
                    INSERT INTO inbound_media (id, tenant_id, inbound_message_id, meta_media_id, mime) VALUES (?,?,?,?,?)
                    ON CONFLICT (id) DO UPDATE SET scan_status = 'pending', failure_reason = NULL, meta_media_id = EXCLUDED.meta_media_id""",
                    mediaRef, tenantId, m.get(0), metaMediaId, mime == null ? "application/octet-stream" : mime);
            return m.get(0);
        });
        if (messageId == null) return Outcome.STORED;
        if (mime == null || !TYPES.contains(mime)) return fail(tenantId, mediaRef, "failed", "UNSUPPORTED_TYPE", Outcome.UNSUPPORTED);
        MediaPorts.Downloaded d;
        try {
            d = meta.fetch(tenantId, senderAccountId, metaMediaId);
        } catch (MediaPorts.Expired e) {
            return fail(tenantId, mediaRef, "failed", "MEDIA_EXPIRED", Outcome.UNAVAILABLE);
        } catch (RuntimeException e) {
            return fail(tenantId, mediaRef, "failed", "DOWNLOAD_FAILED", Outcome.UNAVAILABLE);
        }
        if (d.bytes().length == 0 || d.bytes().length > MAX_BYTES) return fail(tenantId, mediaRef, "failed", "TOO_LARGE", Outcome.UNSUPPORTED);
        if (!sniffs(mime, d.bytes())) return fail(tenantId, mediaRef, "failed", "TYPE_MISMATCH", Outcome.UNSUPPORTED);
        if (scanner.infected(d.bytes())) return fail(tenantId, mediaRef, "infected", null, Outcome.QUARANTINED); // bytes are dropped, never stored
        String key = "tenant/" + tenantId + "/" + mediaRef;
        store.put(key, crypto.encrypt(d.bytes()));
        tx.executeWithoutResult(s -> {
            bind(tenantId);
            jdbc.update("UPDATE inbound_media SET scan_status = 'clean', object_key = ?, size_bytes = ?, downloaded_at = ? WHERE id = ?",
                    key, (long) d.bytes().length, Timestamp.from(clock.instant()), mediaRef);
        });
        return Outcome.STORED;
    }

    /**
     * COM-047: a photo the patient attached in the pre-visit Flow, already downloaded and decrypted by the Edge. The same checks as
     * {@link #ingest}: type allow-list, size, magic bytes, antivirus; clean bytes are stored encrypted, anything else is dropped.
     */
    public Uploaded ingestUpload(UUID tenantId, byte[] bytes, String declaredMime) {
        String mime = normalise(declaredMime);
        if (mime == null || !FLOW_TYPES.contains(mime) || bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES || !sniffs(mime, bytes)) {
            return new Uploaded(Outcome.UNSUPPORTED, null);
        }
        if (scanner.infected(bytes)) {
            return new Uploaded(Outcome.QUARANTINED, null); // bytes are dropped, never stored
        }
        UUID ref = UUID.randomUUID();
        String key = "tenant/" + tenantId + "/" + ref;
        store.put(key, crypto.encrypt(bytes));
        tx.executeWithoutResult(s -> {
            bind(tenantId);
            jdbc.update("INSERT INTO inbound_media (id, tenant_id, mime, size_bytes, object_key, scan_status, downloaded_at, source) VALUES (?,?,?,?,?,'clean',?,'flow')",
                    ref, tenantId, mime, (long) bytes.length, key, Timestamp.from(clock.instant()));
        });
        return new Uploaded(Outcome.STORED, ref);
    }

    /** The message's media for Core (which has checked inbox:view or inbox:edit); empty fields when there is none. */
    public Info infoForMessage(UUID tenantId, UUID messageId) {
        return tx.execute(s -> {
            bind(tenantId);
            List<Info> r = jdbc.query("""
                    SELECT im.id, im.scan_status, im.mime, im.size_bytes, t.patient_ref, m.received_at, im.attached_encounter_id, im.attached_document_id
                    FROM inbound_messages m JOIN inbound_media im ON im.id = m.media_ref JOIN inbox_threads t ON t.id = m.thread_id WHERE m.id = ?""",
                    (rs, i) -> new Info(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), (Long) rs.getObject(4), rs.getObject(5, UUID.class),
                            rs.getTimestamp(6).toInstant(), rs.getObject(7, UUID.class), rs.getObject(8, UUID.class)), messageId);
            if (r.isEmpty()) throw new InboxException(HttpStatus.CONFLICT, "NO_MEDIA");
            return r.get(0);
        });
    }

    /** Plain bytes of a clean item. Anything else (pending, scanned out, expired) is the same 409, so staff see "Media unavailable". */
    public Content content(UUID tenantId, UUID mediaRef) {
        String[] row = tx.execute(s -> {
            bind(tenantId);
            return jdbc.query("SELECT object_key, mime FROM inbound_media WHERE id = ? AND scan_status = 'clean'",
                    (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, mediaRef).stream().findFirst().orElse(null);
        });
        if (row == null) throw new InboxException(HttpStatus.CONFLICT, "MEDIA_UNAVAILABLE");
        byte[] enc = store.get(row[0]).orElseThrow(() -> new InboxException(HttpStatus.CONFLICT, "MEDIA_UNAVAILABLE"));
        return new Content(row[1], crypto.decryptBytes(enc));
    }

    /** Core attached the media to a visit: remember it (first writer wins) and publish comms.media.attached.v1. */
    public Attached markAttached(UUID tenantId, UUID messageId, UUID encounterId, UUID documentId) {
        return tx.execute(s -> {
            bind(tenantId);
            List<UUID> ref = jdbc.query("SELECT media_ref FROM inbound_messages WHERE id = ? AND media_ref IS NOT NULL", (rs, i) -> rs.getObject(1, UUID.class), messageId);
            if (ref.isEmpty()) throw new InboxException(HttpStatus.CONFLICT, "NO_MEDIA");
            int n = jdbc.update("UPDATE inbound_media SET attached_encounter_id = ?, attached_document_id = ?, attached_at = ? WHERE id = ? AND scan_status = 'clean' AND attached_encounter_id IS NULL",
                    encounterId, documentId, Timestamp.from(clock.instant()), ref.get(0));
            if (n == 1) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("tenantId", tenantId.toString());
                d.put("encounterId", encounterId.toString());
                d.put("mediaRef", ref.get(0).toString());
                d.put("version", clock.instant().toEpochMilli());
                events.publish("media-attached-" + ref.get(0), "comms.media.attached.v1", tenantId, d); // ids only, never the media
            }
            List<UUID[]> row = jdbc.query("SELECT attached_encounter_id, attached_document_id FROM inbound_media WHERE id = ?",
                    (rs, i) -> new UUID[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)}, ref.get(0));
            UUID[] won = row.isEmpty() ? new UUID[]{null, null} : row.get(0); // no row yet = never downloaded
            if (won[0] == null) throw new InboxException(HttpStatus.CONFLICT, "MEDIA_UNAVAILABLE");
            return new Attached(ref.get(0), won[0], won[1]);
        });
    }

    private Outcome fail(UUID tenantId, UUID mediaRef, String status, String reason, Outcome out) {
        tx.executeWithoutResult(s -> {
            bind(tenantId);
            jdbc.update("UPDATE inbound_media SET scan_status = ?, failure_reason = ?, object_key = NULL WHERE id = ?", status, reason, mediaRef);
        });
        return out;
    }

    static String normalise(String mime) {
        return mime == null ? null : mime.split(";")[0].trim().toLowerCase();
    }

    /** The first bytes must look like the declared type: a renamed executable or script is refused before the scan. */
    static boolean sniffs(String mime, byte[] b) {
        if (b.length < 12) return false;
        return switch (mime) {
            case "audio/ogg" -> starts(b, 0, "OggS");
            case "image/jpeg" -> (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
            case "image/png" -> (b[0] & 0xFF) == 0x89 && starts(b, 1, "PNG");
            case "image/webp" -> starts(b, 0, "RIFF") && starts(b, 8, "WEBP");
            case "audio/mp4" -> starts(b, 4, "ftyp");
            case "audio/amr" -> starts(b, 0, "#!AMR");
            case "audio/mpeg" -> starts(b, 0, "ID3") || ((b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0);
            case "audio/aac" -> (b[0] & 0xFF) == 0xFF && (b[1] & 0xF0) == 0xF0;
            default -> false;
        };
    }

    private static boolean starts(byte[] b, int at, String s) {
        for (int i = 0; i < s.length(); i++) if (b[at + i] != (byte) s.charAt(i)) return false;
        return true;
    }

    private void bind(UUID tenantId) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
    }
}
