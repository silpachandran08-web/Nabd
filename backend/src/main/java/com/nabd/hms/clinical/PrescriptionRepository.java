package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.PrescriptionItemRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.clinical.NoteModels.QueueEntryOwner;
import static com.nabd.hms.clinical.PrescriptionModels.DrugSuggestionRow;
import static com.nabd.hms.clinical.PrescriptionModels.FavouriteSetItemRow;
import static com.nabd.hms.clinical.PrescriptionModels.FavouriteSetRow;
import static com.nabd.hms.clinical.PrescriptionModels.PrescriptionItemRow;
import static com.nabd.hms.clinical.PrescriptionModels.PrescriptionRow;

@Repository
class PrescriptionRepository {

    private final JdbcTemplate jdbc;

    PrescriptionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<QueueEntryOwner> findQueueEntryOwner(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT patient_id, doctor_id FROM queue_entries WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new QueueEntryOwner(UUID.fromString(rs.getString("patient_id")), UUID.fromString(rs.getString("doctor_id"))),
                tenantId, queueEntryId).stream().findFirst();
    }

    /** CLN-060: what the tele-Rx rules need about the visit: queue_entries.class (teleconsult = booked as a video visit, CLN-058),
     * the modality the doctor declared and the consult type stamped at signing (null until then). */
    record TeleFacts(boolean teleconsult, String modality, String consultType) {
    }

    Optional<TeleFacts> teleFacts(UUID tenantId, UUID prescriptionId) {
        // Opus #1: the declared modality, else the one CLN-059 recorded for the session; neither = null (unknown, treated as audio)
        return jdbc.query("SELECT q.class, COALESCE(p.tele_modality, (SELECT s.modality FROM teleconsult_sessions s WHERE s.tenant_id = q.tenant_id "
                        + "AND s.queue_entry_id = q.id)) AS modality, p.tele_consult_type FROM prescriptions p JOIN queue_entries q "
                        + "ON q.tenant_id = p.tenant_id AND q.id = p.queue_entry_id WHERE p.tenant_id = ? AND p.id = ?",
                (rs, i) -> new TeleFacts("teleconsult".equals(rs.getString("class")), rs.getString("modality"), rs.getString("tele_consult_type")),
                tenantId, prescriptionId).stream().findFirst();
    }

    /** CLN-060 (TPG 2020, Opus #2): a follow-up = this doctor already signed a prescription for this patient since {@code since} at a prior
     * IN-PERSON consult (queue class other than teleconsult), so a chain of teleconsults cannot unlock List B. */
    boolean hasSignedBySameDoctorSince(UUID tenantId, UUID patientId, UUID doctorId, UUID exceptPrescriptionId, java.time.Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM prescriptions p JOIN queue_entries q ON q.tenant_id = p.tenant_id AND q.id = p.queue_entry_id "
                        + "WHERE p.tenant_id = ? AND p.patient_id = ? AND p.doctor_id = ? AND p.status = 'signed' AND p.signed_at >= ? AND p.id <> ? "
                        + "AND q.class <> 'teleconsult')", Boolean.class,
                tenantId, patientId, doctorId, java.sql.Timestamp.from(since), exceptPrescriptionId));
    }

    /** Draft only (the V51 trigger freezes a signed row): the declared modality, and at signing the consult type it was written under. */
    void setTeleContext(UUID tenantId, UUID prescriptionId, String modality, String consultType) {
        jdbc.update("UPDATE prescriptions SET tele_modality = COALESCE(?, tele_modality), tele_consult_type = COALESCE(?, tele_consult_type) "
                + "WHERE tenant_id = ? AND id = ? AND status = 'draft'", modality, consultType, tenantId, prescriptionId);
    }

    /** pregnancyStatus: the recorded DOC-021 status (pregnant | lactating | not_pregnant | unknown) or null when nobody has documented it. */
    record PatientProfile(String gender, java.time.LocalDate dob, String pregnancyStatus) {
    }

    /** NB-113: pregnancy/lactation warning needs sex + age; NB-111/NB-112 reuse dob for age too. */
    Optional<PatientProfile> findPatientProfile(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT p.gender, p.dob, ps.status AS pregnancy_status FROM patients p " +
                        "LEFT JOIN patient_pregnancy_status ps ON ps.tenant_id = p.tenant_id AND ps.patient_id = p.id " +
                        "WHERE p.tenant_id = ? AND p.id = ?",
                (rs, i) -> new PatientProfile(rs.getString("gender"), rs.getDate("dob").toLocalDate(), rs.getString("pregnancy_status")),
                tenantId, patientId).stream().findFirst();
    }

    /** NB-111: Controlled-substance rules apply by tenant region_code (OPS-061). */
    Optional<String> findTenantRegion(UUID tenantId) {
        return jdbc.query("SELECT region_code FROM tenants WHERE id = ?", (rs, i) -> rs.getString("region_code"), tenantId)
                .stream().findFirst();
    }

    /** CLN-023: revoked_at comes from this module's prescription_rx_tokens (null = never issued or not revoked). */
    private static final String COLS = "id, tenant_id, queue_entry_id, patient_id, doctor_id, status, created_at, signed_at, allergy_snapshot, "
            + "safety_dictionary_version, signed_by, signed_by_registration_no, allergy_snapshot::text AS allergy_snapshot_json, "
            + "cds_source, cds_rule_versions::text AS cds_rule_versions_json, "
            + "(SELECT t.revoked_at FROM prescription_rx_tokens t WHERE t.tenant_id = prescriptions.tenant_id "
            + "AND t.prescription_id = prescriptions.id) AS revoked_at";

    Optional<PrescriptionRow> findByQueueEntry(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT " + COLS + " FROM prescriptions WHERE tenant_id = ? AND queue_entry_id = ?",
                prescriptionMapper(), tenantId, queueEntryId).stream().findFirst();
    }

    /** V1-004: row lock (held to the end of the transaction) that serialises upsert/sign on one prescription. */
    Optional<PrescriptionRow> lockByQueueEntry(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT " + COLS + " FROM prescriptions WHERE tenant_id = ? AND queue_entry_id = ? FOR UPDATE",
                prescriptionMapper(), tenantId, queueEntryId).stream().findFirst();
    }

    /** NB-105: previous medicines, most recent first — signed only, a draft isn't a real prescription yet. */
    List<PrescriptionRow> findSignedByPatient(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT " + COLS + " FROM prescriptions WHERE tenant_id = ? AND patient_id = ? AND status = 'signed' " +
                        "ORDER BY signed_at DESC",
                prescriptionMapper(), tenantId, patientId);
    }

    List<PrescriptionItemRow> findItems(UUID tenantId, UUID prescriptionId) {
        return jdbc.query("SELECT id, tenant_id, prescription_id, drug_name, dosage, frequency, duration, instructions, allergy_override_reason, display_order, overrides, brand_name, sig_pattern, route, quantity, quantity_unit, drug_id, generic_name_snapshot, validity_days, refills_allowed, no_substitution, line_kind, remedy::text AS remedy_json, herbal::text AS herbal_json, overrides::text AS overrides_json FROM prescription_items WHERE tenant_id = ? AND prescription_id = ? " +
                        "ORDER BY display_order",
                itemMapper(), tenantId, prescriptionId);
    }

    UUID ensureDraft(UUID tenantId, UUID queueEntryId, UUID patientId, UUID doctorId) {
        UUID id = com.nabd.hms.shared.UuidV7.next();
        jdbc.update("INSERT INTO prescriptions (id, tenant_id, queue_entry_id, patient_id, doctor_id) " +
                        "VALUES (?,?,?,?,?) ON CONFLICT (queue_entry_id) DO NOTHING",
                id, tenantId, queueEntryId, patientId, doctorId);
        return findByQueueEntry(tenantId, queueEntryId).orElseThrow().id();
    }

    /** CLN-021: the generic name of a coded line, taken from the drug master when the row is written (snapshot). */
    private static final String GENERIC_OF = "(SELECT string_agg(g.name, ' + ' ORDER BY g.name) FROM drug_ingredients d " +
            "JOIN ingredients g ON g.id = d.ingredient_id WHERE d.drug_id = ?)";

    /** Free-text pad: full replace on every save is simpler and just as correct as diffing line items. */
    void replaceItems(UUID tenantId, UUID prescriptionId, List<PrescriptionItemRow> items) {
        jdbc.update("DELETE FROM prescription_items WHERE tenant_id = ? AND prescription_id = ?", tenantId, prescriptionId);
        int order = 0;
        for (PrescriptionItemRow item : items) {
            jdbc.update("INSERT INTO prescription_items (tenant_id, prescription_id, drug_name, dosage, frequency, " +
                            "  duration, instructions, allergy_override_reason, display_order, overrides, brand_name, sig_pattern, " +
                            "  route, quantity, quantity_unit, drug_id, generic_name_snapshot, validity_days, refills_allowed, no_substitution, line_kind, remedy, herbal) " +
                            "VALUES (?,?,?,?,?,?,?,?,?,?::jsonb,?,?,?,?,?,?, " + GENERIC_OF + ", ?, ?, ?, ?, ?::jsonb, ?::jsonb)",
                    tenantId, prescriptionId, item.drugName(), item.dosage(), item.frequency(), item.duration(),
                    item.instructions(), item.allergyOverrideReason(), order++,
                    item.overridesJson() == null ? "[]" : item.overridesJson(),
                    item.brandName(), item.sigPattern(), item.route(), item.quantity(), item.quantityUnit(), item.drugId(), item.drugId(),
                    item.validityDays(), item.refillsAllowed(), item.noSubstitution(), item.lineKind() == null ? "allopathic" : item.lineKind(),
                    item.remedyJson(), item.herbalJson());
        }
    }

    /** CLN-024: the validity and refills applied at signing, written while the prescription is still a draft (V51 locks it after). */
    void applyValidity(UUID tenantId, UUID itemId, Integer validityDays, int refillsAllowed) {
        jdbc.update("UPDATE prescription_items SET validity_days = ?, refills_allowed = ? WHERE tenant_id = ? AND id = ?",
                validityDays, refillsAllowed, tenantId, itemId);
    }

    /** CLN-033: replaces the stored decisions of one line (the decision endpoint; a save re-inserts whole lines instead). */
    int updateOverrides(UUID tenantId, UUID itemId, String overridesJson, String allergyOverrideReason) {
        return jdbc.update("UPDATE prescription_items SET overrides = ?::jsonb, allergy_override_reason = ? WHERE tenant_id = ? AND id = ?",
                overridesJson, allergyOverrideReason, tenantId, itemId);
    }

    // ── CLN-033: rx_alert_events (one row per warning shown on a line; see V3880) ──

    /** A warning on a line as the prescriber sees it; lineKey and warningKey are the row's identity. */
    record AlertShown(String lineKey, String warningKey, String ruleId, String kind, String severity, String tier) {
    }

    /** A row that was just closed: what the CLN-033 event carries. */
    record AlertClosed(String ruleId, String tier, String decision, String reasonCode) {
    }

    /** Opens a row per warning not seen before; a row closed by a change or removal reopens when the warning is back.
     * The tier follows the current version; an overridden or ignored row is left as it is. */
    void openAlerts(UUID tenantId, UUID prescriptionId, List<AlertShown> shown, String kbVersion, String dictionaryVersion) {
        jdbc.batchUpdate("INSERT INTO rx_alert_events (tenant_id, prescription_id, line_key, warning_key, rule_id, kind, severity, tier, "
                        + "kb_version, dictionary_version) VALUES (?,?,?,?,?,?,?,?,?,?) "
                        + "ON CONFLICT (tenant_id, prescription_id, line_key, warning_key) DO UPDATE SET tier = EXCLUDED.tier, "
                        + "shown_at = now(), decision = NULL, reason_code = NULL, decided_by = NULL, decided_at = NULL, "
                        + "kb_version = EXCLUDED.kb_version, dictionary_version = EXCLUDED.dictionary_version "
                        + "WHERE rx_alert_events.decision IN ('line_removed', 'line_changed')",
                shown.stream().map(a -> new Object[]{tenantId, prescriptionId, a.lineKey(), a.warningKey(), a.ruleId(), a.kind(),
                        a.severity(), a.tier(), kbVersion, dictionaryVersion}).toList());
    }

    /** The doctor's decision (overridden), whether or not the row was opened first. */
    void recordAlertDecision(UUID tenantId, UUID prescriptionId, UUID itemId, AlertShown a, String reasonCode, UUID by,
                             String kbVersion, String dictionaryVersion) {
        jdbc.update("INSERT INTO rx_alert_events (tenant_id, prescription_id, item_id, line_key, warning_key, rule_id, kind, severity, tier, "
                        + "decision, reason_code, decided_by, decided_at, kb_version, dictionary_version) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,'overridden',?,?,now(),?,?) "
                        + "ON CONFLICT (tenant_id, prescription_id, line_key, warning_key) DO UPDATE SET item_id = EXCLUDED.item_id, "
                        + "tier = EXCLUDED.tier, decision = 'overridden', reason_code = EXCLUDED.reason_code, decided_by = EXCLUDED.decided_by, "
                        + "decided_at = now(), kb_version = EXCLUDED.kb_version, dictionary_version = EXCLUDED.dictionary_version",
                tenantId, prescriptionId, itemId, a.lineKey(), a.warningKey(), a.ruleId(), a.kind(), a.severity(), a.tier(),
                reasonCode, by, kbVersion, dictionaryVersion);
    }

    /** Closes the rows whose warning is gone from the saved prescription: line_changed when its line is still there,
     * line_removed when not (an overridden row whose decision was withdrawn closes the same way). live = "line_key US warning_key". */
    List<AlertClosed> closeGoneAlerts(UUID tenantId, UUID prescriptionId, String[] liveKeys, String[] liveLines, UUID by) {
        return jdbc.query("UPDATE rx_alert_events SET decision = CASE WHEN line_key = ANY(?::text[]) THEN 'line_changed' ELSE 'line_removed' END, "
                        + "reason_code = NULL, decided_by = ?, decided_at = now() WHERE tenant_id = ? AND prescription_id = ? "
                        + "AND (decision IS NULL OR decision = 'overridden') "
                        + "AND NOT ((line_key || chr(31) || warning_key) = ANY(?::text[])) RETURNING rule_id, tier, decision, reason_code",
                (rs, i) -> new AlertClosed(rs.getString("rule_id"), rs.getString("tier"), rs.getString("decision"), rs.getString("reason_code")),
                liveLines, by, tenantId, prescriptionId, liveKeys);
    }

    /** At signing: an advisory warning still open was shown and signed past. */
    List<AlertClosed> ignoreAdvisories(UUID tenantId, UUID prescriptionId, UUID by) {
        return jdbc.query("UPDATE rx_alert_events SET decision = 'ignored_advisory', decided_by = ?, decided_at = now() "
                        + "WHERE tenant_id = ? AND prescription_id = ? AND decision IS NULL AND tier = 'advisory' RETURNING rule_id, tier, decision, reason_code",
                (rs, i) -> new AlertClosed(rs.getString("rule_id"), rs.getString("tier"), rs.getString("decision"), rs.getString("reason_code")),
                by, tenantId, prescriptionId);
    }

    /** Returns affected rows (0 = it was not a draft); the caller audits only when a row actually changed.
     * DOC-R3: the allergy snapshot is written in the same UPDATE as the status flip. V51's trigger refuses any later
     * UPDATE of a signed row, so this is the only moment it can be written. */
    int sign(UUID tenantId, UUID prescriptionId, String allergySnapshotJson, String safetyDictionaryVersion,
             UUID signedBy, String signedByRegistrationNo, String cdsSource, String cdsRuleVersionsJson) {
        // CLN-035: cds_source / cds_rule_versions are written with the status flip, like the snapshot (V51 freezes the row after).
        // CLN-005: signer and the licence number it signed under are stored with the status flip (V1221 CHECK).
        return jdbc.update("UPDATE prescriptions SET status = 'signed', signed_at = now(), allergy_snapshot = ?::jsonb, " +
                "safety_dictionary_version = ?, signed_by = ?, signed_by_registration_no = ?, cds_source = ?, cds_rule_versions = ?::jsonb " +
                "WHERE tenant_id = ? AND id = ? AND status = 'draft'",
                allergySnapshotJson, safetyDictionaryVersion, signedBy, signedByRegistrationNo, cdsSource, cdsRuleVersionsJson, tenantId, prescriptionId);
    }

    /** CLN-020 type-ahead. Three sources in one statement, in this order: (0) the regional drug master (prefix on every word
     * or the brand, trigram for 3+ characters), boosted by this clinic's and this doctor's usage (drug_usage, a small table:
     * no scan of prescription history); (1) pharmacy items not linked to a drug; (2) names this tenant prescribed before
     * that are free text (prefix only, V53 index). `like` is the brand pattern, `legacyLike`/`prefix` are already-escaped
     * lower-cased patterns. CLN-026: in_stock is read live from active, unexpired stock_batches (FEFO-usable), NULL for external-mode tenants, never cached. Names and drug ids only: no patient, doctor or prescription identifiers leave this query. */
    List<DrugSuggestionRow> searchDrugs(UUID tenantId, UUID doctorId, String region, String tsQuery, String brandLike,
                                        String legacyLike, String prefix, int limit) {
        return jdbc.query(
                "SELECT name, source, code, in_stock, rx_only, drug_id, brand, strength, form, generic, schedule FROM (" +
                        " SELECT name, source, code, in_stock, rx_only, drug_id, brand, strength, form, generic, schedule, src_rank, boost, pfx FROM (" +
                        "  SELECT m.brand AS name, 'master' AS source, NULL::text AS code, " +
                        "   CASE WHEN EXISTS (SELECT 1 FROM pharmacy_settings ps WHERE ps.tenant_id = ? AND ps.mode <> 'external') THEN EXISTS (SELECT 1 FROM charge_catalogue c WHERE c.tenant_id = ? AND c.drug_id = m.id AND c.active AND " +
                        "   EXISTS (SELECT 1 FROM stock_batches b WHERE b.tenant_id = c.tenant_id AND b.item_id = c.id AND b.status = 'active' AND b.qty_on_hand > 0 AND (b.expiry_date IS NULL OR b.expiry_date >= current_date))) END AS in_stock, " +
                        "   (cardinality(m.schedule) > 0) AS rx_only, m.id AS drug_id, m.brand AS brand, m.strength AS strength, m.form AS form, " +
                        "   (SELECT array_agg(g.name ORDER BY g.name) FROM drug_ingredients d JOIN ingredients g ON g.id = d.ingredient_id WHERE d.drug_id = m.id) AS generic, " +
                        "   m.schedule AS schedule, 0 AS src_rank, t.boost AS boost, t.pfx AS pfx " +
                        "  FROM (SELECT m2.id, COALESCE(u.boost, 0) AS boost, (lower(m2.brand) LIKE ? ESCAPE '\\') AS pfx, " +
                        "         ts_rank(m2.search_text, to_tsquery('simple', ?)) AS rnk " +
                        "        FROM drug_master m2 " +
                        "        LEFT JOIN (SELECT drug_id, sum(CASE WHEN doctor_id IS NULL THEN uses ELSE uses * 3 END) AS boost FROM drug_usage " +
                        "                    WHERE tenant_id = ? AND (doctor_id IS NULL OR doctor_id = ?) GROUP BY drug_id) u ON u.drug_id = m2.id " +
                        "        WHERE m2.region = ? AND m2.status = 'active' " +
                        "          AND (m2.search_text @@ to_tsquery('simple', ?) OR lower(m2.brand) LIKE ? ESCAPE '\\') " +
                        "        ORDER BY COALESCE(u.boost, 0) DESC, (lower(m2.brand) LIKE ? ESCAPE '\\') DESC, rnk DESC, m2.brand, m2.id LIMIT ?) t " +
                        "  JOIN drug_master m ON m.id = t.id) master_rows " +
                        " UNION ALL " +
                        " SELECT c.name, 'pharmacy', c.code, CASE WHEN EXISTS (SELECT 1 FROM pharmacy_settings ps WHERE ps.tenant_id = ? AND ps.mode <> 'external') THEN EXISTS (SELECT 1 FROM stock_batches b WHERE b.tenant_id = c.tenant_id AND b.item_id = c.id AND b.status = 'active' AND b.qty_on_hand > 0 AND (b.expiry_date IS NULL OR b.expiry_date >= current_date)) END, c.is_rx, NULL, NULL, NULL, NULL, NULL::text[], NULL::text[], 1, 0, false " +
                        "  FROM charge_catalogue c " +
                        "  WHERE c.tenant_id = ? AND c.stock_qty IS NOT NULL AND c.active AND c.drug_id IS NULL AND lower(c.name) LIKE ? ESCAPE '\\' " +
                        " UNION ALL " +
                        " SELECT min(i.drug_name), 'history', NULL, NULL::boolean, NULL::boolean, NULL, NULL, NULL, NULL, NULL::text[], NULL::text[], 2, 0, false " +
                        "  FROM prescription_items i " +
                        "  WHERE i.tenant_id = ? AND i.drug_id IS NULL AND lower(i.drug_name) LIKE ? ESCAPE '\\' " +
                        "    AND NOT EXISTS (SELECT 1 FROM charge_catalogue c2 WHERE c2.tenant_id = i.tenant_id " +
                        "      AND c2.stock_qty IS NOT NULL AND c2.active AND lower(c2.name) = lower(i.drug_name)) " +
                        "  GROUP BY lower(i.drug_name) " +
                        ") s ORDER BY src_rank, boost DESC, pfx DESC, " +
                        "  (CASE WHEN lower(name) LIKE ? ESCAPE '\\' THEN 0 ELSE 1 END), lower(name) LIMIT ?",
                (rs, i) -> new DrugSuggestionRow(rs.getString("name"), rs.getString("source"), rs.getString("code"),
                        (Boolean) rs.getObject("in_stock"), (Boolean) rs.getObject("rx_only"), rs.getString("drug_id"),
                        rs.getString("brand"), rs.getString("strength"), rs.getString("form"), strings(rs.getArray("generic")),
                        strings(rs.getArray("schedule"))),
                tenantId, tenantId, prefix, tsQuery, tenantId, doctorId, region, tsQuery, brandLike, prefix, limit,
                tenantId, tenantId, legacyLike, tenantId, prefix, prefix, limit);
    }

    private static List<String> strings(java.sql.Array a) throws java.sql.SQLException {
        return a == null ? null : java.util.Arrays.asList((String[]) a.getArray());
    }

    // ── favourite Rx sets (NB-114) ───────────────────────────────────────

    UUID insertSet(UUID tenantId, UUID doctorId, String name, boolean shared) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO favourite_rx_sets (id, tenant_id, doctor_id, name, shared) VALUES (?,?,?,?,?)",
                id, tenantId, doctorId, name, shared);
        return id;
    }

    void insertSetItems(UUID tenantId, UUID setId, List<PrescriptionItemRequest> items) {
        int order = 0;
        for (PrescriptionItemRequest item : items) {
            jdbc.update("INSERT INTO favourite_rx_set_items (tenant_id, set_id, drug_name, dosage, frequency, " +
                            "instructions, duration, display_order, brand_name, sig_pattern, route, quantity, quantity_unit, " +
                            "drug_id, generic_name_snapshot) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?, " + GENERIC_OF + ")",
                    tenantId, setId, item.drugName(), item.dosage(), item.frequency(), item.instructions(),
                    item.duration(), order++, blankToNull(item.brandName()), blankToNull(item.sigPattern()),
                    blankToNull(item.route()), item.quantity(), blankToNull(item.quantityUnit()), item.drugId(), item.drugId());
        }
    }

    void deleteSetItems(UUID tenantId, UUID setId) {
        jdbc.update("DELETE FROM favourite_rx_set_items WHERE tenant_id = ? AND set_id = ?", tenantId, setId);
    }

    void updateSet(UUID tenantId, UUID setId, String name, UUID doctorId, boolean shared) {
        jdbc.update("UPDATE favourite_rx_sets SET name = ?, doctor_id = ?, shared = ?, updated_at = now() " +
                "WHERE tenant_id = ? AND id = ?", name, doctorId, shared, tenantId, setId);
    }

    void deleteSet(UUID tenantId, UUID setId) {
        jdbc.update("DELETE FROM favourite_rx_sets WHERE tenant_id = ? AND id = ?", tenantId, setId);
    }

    void markSetUsed(UUID tenantId, UUID setId) {
        jdbc.update("UPDATE favourite_rx_sets SET last_used_at = now() WHERE tenant_id = ? AND id = ?", tenantId, setId);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static final String SET_SELECT = "SELECT s.id, s.doctor_id, s.name, s.created_at, s.shared, s.updated_at, " +
            "s.last_used_at, st.name AS owner_name FROM favourite_rx_sets s LEFT JOIN staff st ON st.id = s.doctor_id ";

    private static FavouriteSetRow mapSet(java.sql.ResultSet rs) throws java.sql.SQLException {
        String d = rs.getString("doctor_id");
        java.sql.Timestamp used = rs.getTimestamp("last_used_at");
        return new FavouriteSetRow(UUID.fromString(rs.getString("id")), d == null ? null : UUID.fromString(d),
                rs.getString("name"), rs.getTimestamp("created_at").toInstant(), rs.getBoolean("shared"),
                rs.getTimestamp("updated_at").toInstant(), used == null ? null : used.toInstant(), rs.getString("owner_name"));
    }

    /** Sets visible to this doctor: their own, other doctors' shared sets, and every clinic standard (doctor_id is null). */
    List<FavouriteSetRow> listSets(UUID tenantId, UUID doctorId) {
        // CLN-022: the caller's own sets first, then other doctors' shared sets, then clinic standards; each by last use.
        return jdbc.query(SET_SELECT + "WHERE s.tenant_id = ? AND (s.doctor_id = ? OR s.doctor_id IS NULL OR s.shared) " +
                        "ORDER BY CASE WHEN s.doctor_id = ? THEN 0 WHEN s.doctor_id IS NOT NULL THEN 1 ELSE 2 END, " +
                        "s.last_used_at DESC NULLS LAST, s.name, s.created_at",
                (rs, i) -> mapSet(rs), tenantId, doctorId, doctorId);
    }

    Optional<FavouriteSetRow> findSet(UUID tenantId, UUID setId) {
        return jdbc.query(SET_SELECT + "WHERE s.tenant_id = ? AND s.id = ?", (rs, i) -> mapSet(rs), tenantId, setId)
                .stream().findFirst();
    }

    List<FavouriteSetItemRow> findSetItems(UUID tenantId, UUID setId) {
        return jdbc.query("SELECT id, tenant_id, set_id, drug_name, dosage, frequency, duration, instructions, display_order, brand_name, sig_pattern, route, quantity, quantity_unit, drug_id, generic_name_snapshot FROM favourite_rx_set_items WHERE tenant_id = ? AND set_id = ? ORDER BY display_order",
                (rs, i) -> new FavouriteSetItemRow(UUID.fromString(rs.getString("id")), rs.getString("drug_name"),
                        rs.getString("dosage"), rs.getString("frequency"), rs.getString("duration"),
                        rs.getString("instructions"), rs.getInt("display_order"), rs.getString("brand_name"),
                        rs.getString("sig_pattern"), rs.getString("route"), rs.getBigDecimal("quantity"),
                        rs.getString("quantity_unit"), rs.getString("drug_id"), rs.getString("generic_name_snapshot")),
                tenantId, setId);
    }

    /** DOC-035: lower-cased names of the tenant's active stocked pharmacy items (the item master the type-ahead uses).
     * Empty means the tenant has no master, in which case staleness cannot be judged. */
    java.util.Set<String> activePharmacyNames(UUID tenantId) {
        return new java.util.HashSet<>(jdbc.queryForList(
                "SELECT lower(btrim(name)) FROM charge_catalogue WHERE tenant_id = ? AND stock_qty IS NOT NULL AND active",
                String.class, tenantId));
    }

    /** CLN-022: units in stock across the tenant's active, stocked, in-house items coded to this drug (PHL-018's in-house
     * rule); null when the clinic does not dispense it (it is bought outside, so stock says nothing). */
    Integer inHouseStock(UUID tenantId, String drugId) {
        return jdbc.queryForObject("SELECT sum(c.stock_qty)::int FROM charge_catalogue c " +
                        "LEFT JOIN pharmacy_item_profiles p ON p.item_id = c.id AND p.tenant_id = c.tenant_id " +
                        "WHERE c.tenant_id = ? AND c.drug_id = ? AND c.active AND c.stock_qty IS NOT NULL AND COALESCE(p.in_house, true)",
                Integer.class, tenantId, drugId);
    }

    private RowMapper<PrescriptionRow> prescriptionMapper() {
        return (rs, i) -> new PrescriptionRow(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("queue_entry_id")),
                UUID.fromString(rs.getString("patient_id")),
                UUID.fromString(rs.getString("doctor_id")),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("signed_at") == null ? null : rs.getTimestamp("signed_at").toInstant(),
                rs.getString("allergy_snapshot_json"),
                rs.getString("safety_dictionary_version"),
                rs.getString("signed_by") == null ? null : UUID.fromString(rs.getString("signed_by")),
                rs.getString("signed_by_registration_no"),
                rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant(),
                rs.getString("cds_source"), rs.getString("cds_rule_versions_json"));
    }

    private RowMapper<PrescriptionItemRow> itemMapper() {
        return (rs, i) -> new PrescriptionItemRow(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("prescription_id")),
                rs.getString("drug_name"),
                rs.getString("dosage"),
                rs.getString("frequency"),
                rs.getString("duration"),
                rs.getString("instructions"),
                rs.getString("allergy_override_reason"),
                rs.getInt("display_order"),
                rs.getString("overrides_json"),
                rs.getString("brand_name"),
                rs.getString("sig_pattern"),
                rs.getString("route"),
                rs.getBigDecimal("quantity"),
                rs.getString("quantity_unit"),
                rs.getString("drug_id"),
                rs.getString("generic_name_snapshot"),
                rs.getObject("validity_days", Integer.class),
                rs.getInt("refills_allowed"),
                rs.getBoolean("no_substitution"),
                rs.getString("line_kind"), rs.getString("remedy_json"), rs.getString("herbal_json"));
    }
}
