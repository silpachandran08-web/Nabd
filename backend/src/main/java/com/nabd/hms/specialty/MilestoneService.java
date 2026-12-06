package com.nabd.hms.specialty;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-053: the age-band milestone checklist at a visit. The items come from the market-independent live content version (milestone_content_*; no
 * content is seeded, see V4561). Recording is idempotent per visit and age band. Concerns carry into the child's next visit as priorConcerns.
 */
@Service
public class MilestoneService {

    private static final Set<String> STATUSES = Set.of("achieved", "not_yet", "concern");

    @io.swagger.v3.oas.annotations.media.Schema(name = "MilestoneItem")
    public record Item(String code, Map<String, Object> label, String status) {
    }

    public record Checklist(Integer contentVersion, String ageBand, List<Item> items, List<Item> priorConcerns) {
    }

    public record ItemInput(String code, String status) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;

    MilestoneService(JdbcTemplate jdbc, TenantContext tenant, ClinicClock clock, AuditService audit, ActorDirectory actors) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    /** The patient of a visit (queue entry); 404 when it does not exist in this clinic. */
    @Transactional(readOnly = true)
    public UUID patientOf(UUID queueEntryId) {
        return jdbc.queryForList("SELECT patient_id FROM queue_entries WHERE tenant_id = ? AND id = ?", UUID.class, tenant.current(), queueEntryId).stream().findFirst()
                .orElseThrow(ApiException::notFound);
    }

    private Integer liveVersion() {
        return jdbc.queryForObject("SELECT max(version) FROM milestone_content_versions WHERE activated_at <= now()", Integer.class); // one null row when none
    }

    private record Band(String band, List<Map<String, Object>> items) {
    }

    /** The band holding the child's age today, with its items; null when no content covers the age. */
    private Band bandFor(UUID patientId, Integer version) {
        if (version == null) return null;
        LocalDate dob = jdbc.queryForList("SELECT dob FROM patients WHERE tenant_id = ? AND id = ?", LocalDate.class, tenant.current(), patientId).stream().findFirst()
                .orElseThrow(ApiException::notFound);
        int age = (int) ChronoUnit.DAYS.between(dob, clock.clinicDate(tenant.current()));
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT age_band, code, label::text AS label FROM milestone_content_items WHERE version = ? AND ? BETWEEN min_age_days AND max_age_days " +
                "ORDER BY max_age_days, age_band, code", version, age);
        if (rows.isEmpty()) return null;
        String band = (String) rows.get(0).get("age_band");
        return new Band(band, rows.stream().filter(r -> band.equals(r.get("age_band"))).toList());
    }

    @Transactional(readOnly = true)
    public Checklist checklist(UUID queueEntryId) {
        UUID patientId = patientOf(queueEntryId);
        Integer version = liveVersion();
        Band b = bandFor(patientId, version);
        if (b == null) return new Checklist(version, null, List.of(), concerns(patientId, queueEntryId));
        Map<String, String> recorded = recordedStatuses(queueEntryId, b.band());
        List<Item> items = new ArrayList<>();
        for (Map<String, Object> r : b.items()) items.add(new Item((String) r.get("code"), label(r), recorded.get((String) r.get("code"))));
        return new Checklist(version, b.band(), items, concerns(patientId, queueEntryId));
    }

    @Transactional
    public Checklist record(UUID staffId, String ip, UUID queueEntryId, String ageBand, List<ItemInput> input) {
        UUID t = tenant.current();
        UUID patientId = patientOf(queueEntryId);
        Integer version = liveVersion();
        List<String> valid = version == null ? List.of() : jdbc.queryForList("SELECT code FROM milestone_content_items WHERE version = ? AND age_band = ?", String.class, version, ageBand);
        if (valid.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "unknown-age-band", "Unknown age band", "No milestone checklist exists for that age band.");
        }
        Map<String, String> byCode = new LinkedHashMap<>();
        for (ItemInput i : input) {
            if (!valid.contains(i.code())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "unknown-milestone", "Unknown milestone", "A milestone code is not in the checklist for that age band.");
            }
            if (!STATUSES.contains(i.status())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-status", "Invalid status", "status must be achieved, not_yet or concern.");
            }
            byCode.put(i.code(), i.status()); // a repeated code: the last one wins
        }
        List<Map<String, String>> items = byCode.entrySet().stream().map(e -> Map.of("code", e.getKey(), "status", e.getValue())).toList();
        String json;
        try {
            json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(items);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        jdbc.update("INSERT INTO milestone_records (tenant_id, patient_id, queue_entry_id, content_version, age_band, items, recorded_by) VALUES (?,?,?,?,?,?::jsonb,?) " +
                "ON CONFLICT (tenant_id, queue_entry_id, age_band) DO UPDATE SET items = EXCLUDED.items, content_version = EXCLUDED.content_version, " +
                "recorded_by = EXCLUDED.recorded_by, recorded_at = now()", t, patientId, queueEntryId, version, ageBand, json, staffId);
        var actor = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("queueEntryId", queueEntryId);
        after.put("ageBand", ageBand);
        after.put("itemCount", items.size());
        after.put("concernCount", byCode.values().stream().filter("concern"::equals).count()); // never the milestone codes
        audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "specialty.milestones_recorded", "milestone_record", patientId, null, after);
        return checklist(queueEntryId);
    }

    private Map<String, String> recordedStatuses(UUID queueEntryId, String band) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String items : jdbc.queryForList("SELECT items::text FROM milestone_records WHERE tenant_id = ? AND queue_entry_id = ? AND age_band = ?", String.class, tenant.current(), queueEntryId, band)) {
            parse(items).forEach(i -> out.put(i.code(), i.status()));
        }
        return out;
    }

    /** Concerns flagged at the child's most recent earlier visit that recorded any: the next visit's summary shows them. */
    private List<Item> concerns(UUID patientId, UUID queueEntryId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT content_version, items::text AS items FROM milestone_records WHERE tenant_id = ? AND patient_id = ? AND queue_entry_id <> ? " +
                "AND items @> '[{\"status\":\"concern\"}]'::jsonb ORDER BY recorded_at DESC LIMIT 1", tenant.current(), patientId, queueEntryId);
        List<Item> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            for (ItemInput i : parse((String) r.get("items"))) {
                if (!"concern".equals(i.status())) continue;
                List<String> label = jdbc.queryForList("SELECT label::text FROM milestone_content_items WHERE version = ? AND code = ? LIMIT 1", String.class, ((Number) r.get("content_version")).intValue(), i.code());
                out.add(new Item(i.code(), label.isEmpty() ? Map.of() : labelOf(label.get(0)), "concern"));
            }
        }
        return out;
    }

    private static Map<String, Object> label(Map<String, Object> row) {
        return labelOf((String) row.get("label"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> labelOf(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<ItemInput> parse(String json) {
        try {
            return List.of(new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, ItemInput[].class));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
