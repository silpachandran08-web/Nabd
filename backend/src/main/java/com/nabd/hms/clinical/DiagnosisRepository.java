package com.nabd.hms.clinical;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-012: Spring JDBC over icd10_lists / icd10_codes (regional reference, no tenant), visit_diagnoses and doctor_icd10_favourites. */
@Repository
class DiagnosisRepository {

    record ActiveList(String version, String source) {
    }

    record CodeRow(String code, String title, boolean favourite) {
    }

    record DxRow(String code, String title, boolean primary, String qualifier, String listVersion) {
    }

    private final JdbcTemplate jdbc;

    DiagnosisRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** AM list licensed for the region first, else the WHO list that applies to every region. */
    Optional<ActiveList> activeList(String region) {
        return jdbc.query("SELECT list_version, source FROM icd10_lists WHERE active AND (cardinality(regions) = 0 OR ? = ANY(regions)) " +
                        "ORDER BY (source = 'AM') DESC, loaded_at DESC LIMIT 1",
                (rs, i) -> new ActiveList(rs.getString("list_version"), rs.getString("source")), region).stream().findFirst();
    }

    /** Every token must appear in code or title; favourites first, then exact code, code prefix, word prefix, similarity. */
    List<CodeRow> search(UUID tenantId, UUID doctorId, String version, String q, List<String> likeTokens, int limit) {
        StringBuilder where = new StringBuilder();
        java.util.ArrayList<Object> args = new java.util.ArrayList<>();
        args.add(tenantId);
        args.add(doctorId);
        args.add(version);
        for (String t : likeTokens) {
            where.append(" AND c.search_text LIKE ? ESCAPE '\\'");
            args.add("%" + t + "%");
        }
        args.add(q);
        args.add(q);
        args.add(q);
        args.add(limit);
        return jdbc.query("SELECT c.code, c.title, (f.code IS NOT NULL) AS fav FROM icd10_codes c " +
                        "LEFT JOIN doctor_icd10_favourites f ON f.tenant_id = ? AND f.doctor_id = ? AND f.code = c.code " +
                        "WHERE c.list_version = ?" + where + " ORDER BY (f.code IS NOT NULL) DESC, " +
                        "CASE WHEN lower(c.code) = ? THEN 0 WHEN starts_with(lower(c.code), ?) THEN 1 ELSE 2 END, " +
                        "word_similarity(?, c.search_text) DESC, c.code LIMIT ?",
                (rs, i) -> new CodeRow(rs.getString("code"), rs.getString("title"), rs.getBoolean("fav")), args.toArray());
    }

    List<CodeRow> titles(String version, List<String> codes) {
        return jdbc.query("SELECT code, title FROM icd10_codes WHERE list_version = ? AND code = ANY (?::text[])",
                (rs, i) -> new CodeRow(rs.getString("code"), rs.getString("title"), false),
                version, codes.toArray(new String[0]));
    }

    boolean codeExists(String version, String code) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM icd10_codes WHERE list_version = ? AND code = ?)", Boolean.class, version, code));
    }

    List<DxRow> visitRows(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT code, title, is_primary, qualifier, list_version FROM visit_diagnoses " +
                        "WHERE tenant_id = ? AND queue_entry_id = ? ORDER BY is_primary DESC, position",
                (rs, i) -> new DxRow(rs.getString("code"), rs.getString("title"), rs.getBoolean("is_primary"),
                        rs.getString("qualifier"), rs.getString("list_version")), tenantId, queueEntryId);
    }

    void replace(UUID tenantId, UUID queueEntryId, UUID patientId, UUID staffId, String version, List<DxRow> rows) {
        jdbc.update("DELETE FROM visit_diagnoses WHERE tenant_id = ? AND queue_entry_id = ?", tenantId, queueEntryId);
        int pos = 0;
        for (DxRow r : rows) {
            jdbc.update("INSERT INTO visit_diagnoses (tenant_id, queue_entry_id, patient_id, code, list_version, title, is_primary, qualifier, position, created_by) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?)", tenantId, queueEntryId, patientId, r.code(), version, r.title(), r.primary(), r.qualifier(), pos++, staffId);
        }
    }

    /** Only a draft note takes the summary; 0 rows = no note yet or already signed (the caller checked which). */
    int writeDraftSummary(UUID tenantId, UUID queueEntryId, String summary) {
        return jdbc.update("UPDATE clinical_notes SET diagnosis = ? WHERE tenant_id = ? AND queue_entry_id = ? AND status = 'draft'",
                summary, tenantId, queueEntryId);
    }

    void bumpFavourites(UUID tenantId, UUID doctorId, List<String> codes) {
        jdbc.update("UPDATE doctor_icd10_favourites SET uses = uses + 1, last_used_at = now() WHERE tenant_id = ? AND doctor_id = ? AND code = ANY (?::text[])",
                tenantId, doctorId, codes.toArray(new String[0]));
    }

    void star(UUID tenantId, UUID doctorId, String code) {
        jdbc.update("INSERT INTO doctor_icd10_favourites (tenant_id, doctor_id, code) VALUES (?,?,?) ON CONFLICT DO NOTHING", tenantId, doctorId, code);
    }

    void unstar(UUID tenantId, UUID doctorId, String code) {
        jdbc.update("DELETE FROM doctor_icd10_favourites WHERE tenant_id = ? AND doctor_id = ? AND code = ?", tenantId, doctorId, code);
    }
}
