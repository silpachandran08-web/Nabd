package com.nabd.hms.specialty;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.Date;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-056: pregnancy episodes and ANC schedule items (tenant RLS). */
@Repository
class GynRepository {

    record Episode(UUID id, UUID patientId, LocalDate lmp, int cycleDays, LocalDate eddLmp, LocalDate eddScan, LocalDate workingEdd, String eddSource,
                   Integer gravida, Integer para, List<String> riskFlags, String status, String outcome, LocalDate outcomeOn) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "GynItem")
    record Item(UUID id, UUID episodeId, String code, LocalDate dueFrom, LocalDate dueTo, String status, LocalDate completedOn, UUID appointmentId) {
    }

    record OverdueRow(UUID itemId, UUID episodeId, UUID patientId, String patientName, String code, LocalDate dueTo) {
    }

    record UltrasoundRow(UUID mediaId, UUID patientId, String patientName, UUID queueEntryId, java.time.Instant attachedAt) {
    }

    private static final String EP = "id, patient_id, lmp, cycle_days, edd_lmp, edd_scan, working_edd, edd_source, gravida, para, risk_flags, status, outcome, outcome_on";

    private final JdbcTemplate jdbc;

    GynRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static LocalDate d(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        Date x = rs.getDate(col);
        return x == null ? null : x.toLocalDate();
    }

    private static Episode episode(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Array flags = rs.getArray("risk_flags");
        return new Episode(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), d(rs, "lmp"), rs.getInt("cycle_days"), d(rs, "edd_lmp"),
                d(rs, "edd_scan"), d(rs, "working_edd"), rs.getString("edd_source"), (Integer) rs.getObject("gravida"), (Integer) rs.getObject("para"),
                flags == null ? List.of() : Arrays.asList((String[]) flags.getArray()), rs.getString("status"), rs.getString("outcome"), d(rs, "outcome_on"));
    }

    boolean hasActive(UUID tenantId, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pregnancy_episodes WHERE tenant_id = ? AND patient_id = ? AND status = 'active')",
                Boolean.class, tenantId, patientId));
    }

    UUID insertEpisode(UUID tenantId, UUID patientId, LocalDate lmp, int cycleDays, LocalDate eddLmp, LocalDate eddScan, LocalDate working, String source,
                       Integer gravida, Integer para, List<String> flags, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO pregnancy_episodes (tenant_id, patient_id, lmp, cycle_days, edd_lmp, edd_scan, working_edd, edd_source, gravida, para, risk_flags, created_by) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, patientId, Date.valueOf(lmp), cycleDays, Date.valueOf(eddLmp),
                eddScan == null ? null : Date.valueOf(eddScan), Date.valueOf(working), source, gravida, para, flags.toArray(new String[0]), staffId);
    }

    void insertItem(UUID tenantId, UUID episodeId, String code, String version, LocalDate from, LocalDate to, String status) {
        jdbc.update("INSERT INTO anc_schedule_items (tenant_id, episode_id, code, schedule_version, due_from, due_to, status) VALUES (?,?,?,?,?,?,?)",
                tenantId, episodeId, code, version, Date.valueOf(from), Date.valueOf(to), status);
    }

    /** Locks the episode so two edits serialise. */
    Optional<Episode> lockEpisode(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + EP + " FROM pregnancy_episodes WHERE tenant_id = ? AND id = ? FOR UPDATE", GynRepository::episode, tenantId, id).stream().findFirst();
    }

    List<Episode> episodes(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT " + EP + " FROM pregnancy_episodes WHERE tenant_id = ? AND patient_id = ? ORDER BY created_at DESC, id", GynRepository::episode, tenantId, patientId);
    }

    List<Episode> activeFor(UUID tenantId, Collection<UUID> patientIds) {
        if (patientIds.isEmpty()) return List.of();
        String marks = String.join(",", java.util.Collections.nCopies(patientIds.size(), "?"));
        Object[] args = new Object[patientIds.size() + 1];
        args[0] = tenantId;
        int k = 1;
        for (UUID p : patientIds) args[k++] = p;
        return jdbc.query("SELECT " + EP + " FROM pregnancy_episodes WHERE tenant_id = ? AND status = 'active' AND patient_id IN (" + marks + ")", GynRepository::episode, args);
    }

    List<Item> items(UUID tenantId, UUID episodeId) {
        return jdbc.query("SELECT id, episode_id, code, due_from, due_to, status, completed_on, appointment_id FROM anc_schedule_items WHERE tenant_id = ? AND episode_id = ? ORDER BY due_from, code",
                (rs, i) -> new Item(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), d(rs, "due_from"), d(rs, "due_to"), rs.getString(6),
                        d(rs, "completed_on"), rs.getObject(8, UUID.class)), tenantId, episodeId);
    }

    void updateWorking(UUID tenantId, UUID episodeId, LocalDate working, String source) {
        jdbc.update("UPDATE pregnancy_episodes SET working_edd = ?, edd_source = ? WHERE tenant_id = ? AND id = ?", Date.valueOf(working), source, tenantId, episodeId);
    }

    /** Moves the windows of the visits still due (completed and past-window items keep what was recorded). */
    void moveItem(UUID tenantId, UUID episodeId, String code, LocalDate from, LocalDate to) {
        jdbc.update("UPDATE anc_schedule_items SET due_from = ?, due_to = ? WHERE tenant_id = ? AND episode_id = ? AND code = ? AND status = 'due'",
                Date.valueOf(from), Date.valueOf(to), tenantId, episodeId, code);
    }

    void updateFlags(UUID tenantId, UUID episodeId, List<String> flags) {
        jdbc.update("UPDATE pregnancy_episodes SET risk_flags = ? WHERE tenant_id = ? AND id = ?", flags.toArray(new String[0]), tenantId, episodeId);
    }

    void close(UUID tenantId, UUID episodeId, String outcome, LocalDate on) {
        jdbc.update("UPDATE pregnancy_episodes SET status = 'closed', outcome = ?, outcome_on = ? WHERE tenant_id = ? AND id = ?", outcome, Date.valueOf(on), tenantId, episodeId);
    }

    /** The item's episode id and patient while the episode is active and the item still due; locks the item. */
    Optional<UUID[]> dueItem(UUID tenantId, UUID itemId) {
        return jdbc.query("SELECT i.episode_id, e.patient_id FROM anc_schedule_items i JOIN pregnancy_episodes e ON e.tenant_id = i.tenant_id AND e.id = i.episode_id "
                + "WHERE i.tenant_id = ? AND i.id = ? AND i.status IN ('due', 'past_window') AND e.status = 'active' FOR UPDATE OF i",
                (rs, i) -> new UUID[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)}, tenantId, itemId).stream().findFirst();
    }

    boolean itemExists(UUID tenantId, UUID itemId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM anc_schedule_items WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, itemId));
    }

    void completeItem(UUID tenantId, UUID itemId, LocalDate on) {
        jdbc.update("UPDATE anc_schedule_items SET status = 'completed', completed_on = ? WHERE tenant_id = ? AND id = ?", Date.valueOf(on), tenantId, itemId);
    }

    List<OverdueRow> overdue(UUID tenantId, LocalDate dueToOnOrBefore) {
        return jdbc.query("SELECT i.id, e.id, e.patient_id, p.name, i.code, i.due_to FROM anc_schedule_items i "
                + "JOIN pregnancy_episodes e ON e.tenant_id = i.tenant_id AND e.id = i.episode_id "
                + "JOIN patients p ON p.tenant_id = e.tenant_id AND p.id = e.patient_id "
                + "WHERE i.tenant_id = ? AND i.status = 'due' AND e.status = 'active' AND i.due_to <= ? ORDER BY i.due_to, i.id LIMIT 500",
                (rs, i) -> new OverdueRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),
                        rs.getDate(6).toLocalDate()), tenantId, Date.valueOf(dueToOnOrBefore));
    }

    List<UltrasoundRow> pendingUltrasounds(UUID tenantId) {
        return jdbc.query("SELECT m.id, m.patient_id, p.name, m.queue_entry_id, m.created_at FROM visit_media m JOIN patients p ON p.tenant_id = m.tenant_id AND p.id = m.patient_id "
                + "WHERE m.tenant_id = ? AND m.kind = 'ultrasound' AND m.reviewed_at IS NULL ORDER BY m.created_at, m.id LIMIT 200",
                (rs, i) -> new UltrasoundRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getObject(4, UUID.class),
                        rs.getTimestamp(5).toInstant()), tenantId);
    }
}
