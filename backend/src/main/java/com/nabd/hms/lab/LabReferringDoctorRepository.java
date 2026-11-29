package com.nabd.hms.lab;

import com.nabd.hms.lab.LabWalkInDtos.ReferrerHit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** PHL-057: lab_referring_doctors. Every query names the tenant; RLS is the second wall. */
@Repository
class LabReferringDoctorRepository {

    private static final RowMapper<ReferrerHit> HIT = (rs, i) -> new ReferrerHit(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("reg_no"));

    private final JdbcTemplate jdbc;

    LabReferringDoctorRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Case, spacing and a leading "Dr" do not tell two typings of one name apart. */
    static String nameKey(String name) {
        return name.strip().toLowerCase(Locale.ROOT).replaceAll("^dr\\b\\.?\\s*", "").replaceAll("\\s+", " ").strip();
    }

    static String regKey(String regNo) {
        return regNo == null || regNo.isBlank() ? null : regNo.strip().toUpperCase(Locale.ROOT);
    }

    Optional<ReferrerHit> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, name, reg_no FROM lab_referring_doctors WHERE tenant_id = ? AND id = ?", HIT, tenantId, id).stream().findFirst();
    }

    /** The doctor with this registration number, else a doctor of this name with none on file (it gets the number), else a new one. Race-safe. */
    Match matchOrCreate(UUID tenantId, UUID staffId, String name, String regNo) {
        String key = nameKey(name);
        String reg = regKey(regNo);
        for (int attempt = 0; attempt < 2; attempt++) {
            Optional<ReferrerHit> hit = reg == null ? byName(tenantId, key, false) : byReg(tenantId, reg);
            if (hit.isEmpty() && reg != null) {
                hit = byName(tenantId, key, true);
                hit.ifPresent(h -> jdbc.update("UPDATE lab_referring_doctors SET reg_no = ? WHERE tenant_id = ? AND id = ?", reg, tenantId, h.id()));
            }
            if (hit.isPresent()) return new Match(hit.get().id(), false);
            List<UUID> made = jdbc.query("INSERT INTO lab_referring_doctors (tenant_id, name, name_key, reg_no, created_by) VALUES (?,?,?,?,?) "
                    + "ON CONFLICT DO NOTHING RETURNING id", (rs, i) -> rs.getObject(1, UUID.class), tenantId, name.strip().replaceAll("\\s+", " "), key, reg, staffId);
            if (!made.isEmpty()) return new Match(made.get(0), true);
        }
        throw new IllegalStateException("referring doctor neither found nor created");
    }

    List<ReferrerHit> search(UUID tenantId, String q, int limit) {
        String key = nameKey(q).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return jdbc.query("SELECT id, name, reg_no FROM lab_referring_doctors WHERE tenant_id = ? AND (name_key LIKE ? OR reg_no LIKE ?) "
                + "ORDER BY name_key LIMIT ?", HIT, tenantId, key + "%", key.toUpperCase(Locale.ROOT) + "%", limit);
    }

    private Optional<ReferrerHit> byReg(UUID tenantId, String reg) {
        return jdbc.query("SELECT id, name, reg_no FROM lab_referring_doctors WHERE tenant_id = ? AND reg_no = ?", HIT, tenantId, reg).stream().findFirst();
    }

    /** nullRegOnly: only a doctor with no registration number on file. Otherwise any of that name, one without a number first. */
    private Optional<ReferrerHit> byName(UUID tenantId, String key, boolean nullRegOnly) {
        return jdbc.query("SELECT id, name, reg_no FROM lab_referring_doctors WHERE tenant_id = ? AND name_key = ?" + (nullRegOnly ? " AND reg_no IS NULL" : "")
                + " ORDER BY (reg_no IS NULL) DESC, created_at LIMIT 1", HIT, tenantId, key).stream().findFirst();
    }

    record Match(UUID id, boolean created) {
    }
}
