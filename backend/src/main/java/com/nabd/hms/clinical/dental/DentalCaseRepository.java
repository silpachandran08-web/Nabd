package com.nabd.hms.clinical.dental;

import com.nabd.hms.clinical.dental.dto.DentalCaseDtos.ChairNoteItem;
import com.nabd.hms.clinical.dental.dto.DentalCaseDtos.ImageItem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** CLN-050: dental_settings, dental_preset_overrides, dental_images, dental_chair_notes. */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
class DentalCaseRepository {

    record SettingsRow(String numbering, String presetsJson) {
    }

    private final JdbcTemplate jdbc;

    DentalCaseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<SettingsRow> settings(UUID tenantId) {
        return jdbc.query("SELECT numbering, presets::text FROM dental_settings WHERE tenant_id = ?",
                (rs, i) -> new SettingsRow(rs.getString(1), rs.getString(2)), tenantId).stream().findFirst();
    }

    /** presetsJson null keeps the stored clinic list. */
    void upsertSettings(UUID tenantId, String numbering, String presetsJson, UUID by) {
        jdbc.update("INSERT INTO dental_settings (tenant_id, numbering, presets, updated_by) VALUES (?,?,?::jsonb,?) "
                + "ON CONFLICT (tenant_id) DO UPDATE SET numbering = EXCLUDED.numbering, "
                + "presets = COALESCE(EXCLUDED.presets, dental_settings.presets), updated_by = EXCLUDED.updated_by, updated_at = now()",
                tenantId, numbering, presetsJson, by);
    }

    Optional<String> myPresets(UUID tenantId, UUID staffId) {
        return jdbc.query("SELECT presets::text FROM dental_preset_overrides WHERE tenant_id = ? AND staff_id = ?",
                (rs, i) -> rs.getString(1), tenantId, staffId).stream().findFirst();
    }

    void saveMyPresets(UUID tenantId, UUID staffId, String presetsJson) {
        jdbc.update("INSERT INTO dental_preset_overrides (tenant_id, staff_id, presets) VALUES (?,?,?::jsonb) "
                + "ON CONFLICT (tenant_id, staff_id) DO UPDATE SET presets = EXCLUDED.presets, updated_at = now()", tenantId, staffId, presetsJson);
    }

    void clearMyPresets(UUID tenantId, UUID staffId) {
        jdbc.update("DELETE FROM dental_preset_overrides WHERE tenant_id = ? AND staff_id = ?", tenantId, staffId);
    }

    boolean visitOfPatient(UUID tenantId, UUID queueEntryId, UUID patientId) {
        return !jdbc.queryForList("SELECT 1 FROM queue_entries WHERE tenant_id = ? AND id = ? AND patient_id = ?",
                tenantId, queueEntryId, patientId).isEmpty();
    }

    /** Empty when this upload is already in the library (the caller returns the existing row: the attach is idempotent). */
    Optional<UUID> insertImage(UUID tenantId, UUID patientId, UUID queueEntryId, UUID uploadId, String kind, List<Integer> teeth, UUID by) {
        return jdbc.query("INSERT INTO dental_images (tenant_id, patient_id, queue_entry_id, upload_id, kind, teeth, created_by) "
                        + "VALUES (?,?,?,?,?,?::int[],?) ON CONFLICT (tenant_id, upload_id) DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, patientId, queueEntryId, uploadId, kind, pgArray(teeth), by).stream().findFirst();
    }

    Optional<UUID> imageByUpload(UUID tenantId, UUID patientId, UUID uploadId) {
        return jdbc.query("SELECT id FROM dental_images WHERE tenant_id = ? AND patient_id = ? AND upload_id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, patientId, uploadId).stream().findFirst();
    }

    /** tooth null = every image (tooth-linked and whole-case); else only images linked to that FDI tooth. */
    List<ImageItem> images(UUID tenantId, UUID patientId, Integer tooth) {
        List<Object> args = new ArrayList<>(List.of(tenantId, patientId));
        if (tooth != null) args.add(tooth);
        return jdbc.query("SELECT id, patient_id, upload_id, queue_entry_id, kind, teeth, created_at FROM dental_images "
                        + "WHERE tenant_id = ? AND patient_id = ?" + (tooth != null ? " AND teeth @> ARRAY[?::int]" : "") + " ORDER BY created_at DESC, id",
                (rs, i) -> new ImageItem(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), rs.getString(5), Arrays.asList((Integer[]) rs.getArray(6).getArray()),
                        rs.getTimestamp(7).toInstant()),
                args.toArray());
    }

    UUID insertNote(UUID tenantId, UUID patientId, UUID queueEntryId, int tooth, String presetCode, String text, UUID laDrugId,
                    String laLot, UUID by) {
        return jdbc.queryForObject("INSERT INTO dental_chair_notes (tenant_id, patient_id, queue_entry_id, tooth, preset_code, text, la_drug_id, la_lot, created_by) "
                + "VALUES (?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, patientId, queueEntryId, tooth, presetCode, text, laDrugId, laLot, by);
    }

    List<ChairNoteItem> notes(UUID tenantId, UUID patientId, Integer tooth) {
        List<Object> args = new ArrayList<>(List.of(tenantId, patientId));
        if (tooth != null) args.add(tooth);
        return jdbc.query("SELECT id, patient_id, queue_entry_id, tooth, preset_code, text, la_drug_id, la_lot, created_by, created_at "
                        + "FROM dental_chair_notes WHERE tenant_id = ? AND patient_id = ?" + (tooth != null ? " AND tooth = ?" : "")
                        + " ORDER BY created_at DESC, id",
                (rs, i) -> new ChairNoteItem(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getInt(4), rs.getString(5), rs.getString(6), rs.getObject(7, UUID.class), rs.getString(8),
                        rs.getObject(9, UUID.class), rs.getTimestamp(10).toInstant()),
                args.toArray());
    }

    private static String pgArray(List<Integer> teeth) {
        return teeth.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
    }
}
