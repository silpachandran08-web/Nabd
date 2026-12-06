package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.PrescriberDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-033: outside_prescribers, one row per registration number per clinic. */
@Repository
class OutsidePrescriberRepository {

    private static final String COLS = "id, name, reg_no, council, clinic_name, phone, seen_count, last_seen_at";
    private static final RowMapper<PrescriberDtos.Entry> ROW = (rs, i) -> new PrescriberDtos.Entry(rs.getObject("id", UUID.class), rs.getString("name"),
            rs.getString("reg_no"), rs.getString("council"), rs.getString("clinic_name"), rs.getString("phone"), rs.getInt("seen_count"),
            rs.getTimestamp("last_seen_at").toInstant());

    private final JdbcTemplate jdbc;

    OutsidePrescriberRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** First sight adds the row; every later paper prescription with that number only counts: an edited name is never overwritten. */
    void capture(UUID tenantId, String name, String regNo) {
        jdbc.update("INSERT INTO outside_prescribers (tenant_id, name, reg_no) VALUES (?,?,?) ON CONFLICT (tenant_id, reg_no) " +
                "DO UPDATE SET seen_count = outside_prescribers.seen_count + 1, last_seen_at = now()", tenantId, name, regNo);
    }

    /** q matches the start of the name or of the registration number (case-insensitive); no q lists the most recently seen. */
    List<PrescriberDtos.Entry> search(UUID tenantId, String q, int limit) {
        if (q == null || q.isBlank()) {
            return jdbc.query("SELECT " + COLS + " FROM outside_prescribers WHERE tenant_id = ? ORDER BY last_seen_at DESC, id LIMIT ?", ROW, tenantId, limit);
        }
        String like = q.strip().toLowerCase(java.util.Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return jdbc.query("SELECT " + COLS + " FROM outside_prescribers WHERE tenant_id = ? AND (lower(name) LIKE ? OR lower(reg_no) LIKE ?) " +
                "ORDER BY last_seen_at DESC, id LIMIT ?", ROW, tenantId, like, like, limit);
    }

    Optional<PrescriberDtos.Entry> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM outside_prescribers WHERE tenant_id = ? AND id = ?", ROW, tenantId, id).stream().findFirst();
    }

    /** Writes only the fields given (null = keep; blank council, clinic or phone = clear). */
    void update(UUID tenantId, UUID id, String name, String council, String clinic, String phone) {
        jdbc.update("UPDATE outside_prescribers SET name = COALESCE(?, name), council = CASE WHEN ?::text IS NULL THEN council ELSE NULLIF(btrim(?::text), '') END, " +
                        "clinic_name = CASE WHEN ?::text IS NULL THEN clinic_name ELSE NULLIF(btrim(?::text), '') END, " +
                        "phone = CASE WHEN ?::text IS NULL THEN phone ELSE NULLIF(btrim(?::text), '') END, updated_at = now() WHERE tenant_id = ? AND id = ?",
                name, council, council, clinic, clinic, phone, phone, tenantId, id);
    }
}
