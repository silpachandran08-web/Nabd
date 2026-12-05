package com.nabd.control.onboarding;

import com.nabd.control.provisioning.CellClient.CellException;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** COM-018: the WhatsApp onboarding case board. Operator-only; a case holds a step, an owner, an SLA date and ops notes (no PHI). */
@Service
public class OnboardingCases {

    static final List<String> STEPS = List.of("docs", "business_verified", "display_name", "number_registered", "templates_approved", "active");
    static final int SLA_BUSINESS_DAYS = 10;
    static final int AMBER_BUSINESS_DAYS = 8;
    private static final int PAGE = 50;
    private static final Logger log = LoggerFactory.getLogger(OnboardingCases.class);

    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;

    OnboardingCases(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.meters = meters;
    }

    /** Opens the case for a clinic in the tenant directory; the SLA date is 10 working days of the clinic's region ahead. Idempotent per clinic. */
    public Map<String, Object> create(UUID tenantId, UUID ownerOperatorId, LocalDate today) {
        List<String> region = jdbc.queryForList("SELECT region_code FROM tenant_directory WHERE tenant_id = ?", String.class, tenantId);
        if (region.isEmpty() || region.get(0) == null || region.get(0).isBlank()) {
            throw new CellException(404, "TENANT_NOT_FOUND", "No such clinic, or its region is not pinned yet.", false);
        }
        String r = region.get(0).toLowerCase(Locale.ROOT);
        jdbc.update("INSERT INTO whatsapp_onboarding_cases (id, tenant_id, region_code, sla_due_on, owner_operator_id) VALUES (?,?,?,?,?) "
                + "ON CONFLICT (tenant_id) DO NOTHING", UUID.randomUUID(), tenantId, r, BusinessCalendar.addBusinessDays(r, today, SLA_BUSINESS_DAYS), ownerOperatorId);
        return byTenant(tenantId, today);
    }

    /** Moves a manual step forward by one, and/or sets the owner or the note. Absent fields are left as they are. 409 STEP_ORDER for anything but the next step. */
    public Map<String, Object> update(UUID caseId, String step, UUID owner, String note, LocalDate today) {
        List<Map<String, Object>> cur = jdbc.queryForList("SELECT step, tenant_id FROM whatsapp_onboarding_cases WHERE id = ?", caseId);
        if (cur.isEmpty()) throw new CellException(404, "CASE_NOT_FOUND", "No such onboarding case.", false);
        if (note != null && note.length() > 2000) throw new CellException(400, "BAD_REQUEST", "note is at most 2000 characters.", false);
        String now = (String) cur.get(0).get("step");
        if (step != null && !step.equals(now)) {
            int to = STEPS.indexOf(step);
            if (to < 0) throw new CellException(400, "BAD_REQUEST", "Unknown step.", false);
            if (to != STEPS.indexOf(now) + 1) throw new CellException(409, "STEP_ORDER", "A case moves one step forward at a time.", false);
            jdbc.update("UPDATE whatsapp_onboarding_cases SET step = ?, activated_at = CASE WHEN ? = 'active' THEN now() ELSE activated_at END, updated_at = now() WHERE id = ?",
                    step, step, caseId);
        }
        if (owner != null) jdbc.update("UPDATE whatsapp_onboarding_cases SET owner_operator_id = ?, updated_at = now() WHERE id = ?", owner, caseId);
        if (note != null) jdbc.update("UPDATE whatsapp_onboarding_cases SET notes = ?, updated_at = now() WHERE id = ?", note, caseId);
        return byTenant((UUID) cur.get(0).get("tenant_id"), today);
    }

    /** comms.sender.activated.v1: Meta approved the clinic's sender, so the case is complete whatever step it was on. A replay changes nothing. */
    public void senderActivated(UUID tenantId, java.time.Instant at) {
        // Never invent a region: an unknown or unpinned clinic throws, so the consumer retries (directory may lag) and then dead-letters the event.
        String region = jdbc.queryForList("SELECT region_code FROM tenant_directory WHERE tenant_id = ?", String.class, tenantId).stream()
                .filter(r -> r != null && !r.isBlank()).findFirst()
                .orElseThrow(() -> new IllegalStateException("comms.sender.activated for a clinic with no pinned region in the tenant directory"));
        jdbc.update("INSERT INTO whatsapp_onboarding_cases (id, tenant_id, region_code, step, sla_due_on, activated_at) VALUES (?,?,?, 'active', ?, ?) "
                + "ON CONFLICT (tenant_id) DO UPDATE SET step = 'active', activated_at = COALESCE(whatsapp_onboarding_cases.activated_at, excluded.activated_at), updated_at = now() "
                + "WHERE whatsapp_onboarding_cases.step <> 'active'", UUID.randomUUID(), tenantId, region.toLowerCase(Locale.ROOT),
                java.sql.Date.valueOf(at.atZone(ZoneOffset.UTC).toLocalDate()), java.sql.Timestamp.from(at));
    }

    /** Page of cases (newest first) plus median / P90 working days to activate, per region, over the activated cases that match the region filter. */
    public Map<String, Object> list(String status, String region, String cursor, LocalDate today) {
        int offset = 0;
        if (cursor != null && !cursor.isBlank()) {
            try {
                offset = Math.max(0, Integer.parseInt(cursor));
            } catch (NumberFormatException e) {
                throw new CellException(400, "BAD_REQUEST", "Invalid cursor.", false);
            }
        }
        if (status != null && !status.isBlank() && !STEPS.contains(status)) throw new CellException(400, "BAD_REQUEST", "Unknown status.", false);
        String reg = region == null || region.isBlank() ? null : region.toLowerCase(Locale.ROOT);
        String st = status == null || status.isBlank() ? null : status;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM whatsapp_onboarding_cases WHERE (?::text IS NULL OR step = ?) AND (?::text IS NULL OR region_code = ?) "
                + "ORDER BY started_at DESC, id LIMIT ? OFFSET ?", st, st, reg, reg, PAGE + 1, offset);
        boolean more = rows.size() > PAGE;
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows.subList(0, Math.min(rows.size(), PAGE))) items.add(view(r, today));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("nextCursor", more ? String.valueOf(offset + PAGE) : null);
        out.put("stats", stats(reg));
        return out;
    }

    private List<Map<String, Object>> stats(String region) {
        Map<String, List<Integer>> days = new TreeMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT region_code, started_at, activated_at FROM whatsapp_onboarding_cases WHERE step = 'active' AND activated_at IS NOT NULL "
                + "AND (?::text IS NULL OR region_code = ?)", region, region)) {
            String rc = (String) r.get("region_code");
            days.computeIfAbsent(rc, k -> new ArrayList<>()).add(BusinessCalendar.businessDaysBetween(rc, date(r.get("started_at")), date(r.get("activated_at"))));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        days.forEach((rc, v) -> {
            v.sort(Comparator.naturalOrder());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("region", rc.toUpperCase(Locale.ROOT));
            m.put("activated", v.size());
            m.put("medianBusinessDays", percentile(v, 50));
            m.put("p90BusinessDays", percentile(v, 90));
            out.add(m);
        });
        return out;
    }

    /** Nearest-rank percentile of a sorted, non-empty list. */
    static int percentile(List<Integer> sorted, int p) {
        return sorted.get(Math.max(0, (int) Math.ceil(p / 100.0 * sorted.size()) - 1));
    }

    /** The daily job: a case still without business verification (step docs) 8 or more working days old is flagged amber once, and the owner is told (a metric and a log line carrying the case id only). */
    @Scheduled(cron = "${control-plane.onboarding.amber-cron:0 0 6 * * *}", zone = "UTC")
    void flagAmber() {
        flagAmber(LocalDate.now(ZoneOffset.UTC));
    }

    public int flagAmber(LocalDate today) {
        int flagged = 0;
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, region_code, started_at FROM whatsapp_onboarding_cases WHERE step = 'docs' AND amber_flagged_at IS NULL")) {
            if (BusinessCalendar.businessDaysBetween((String) r.get("region_code"), date(r.get("started_at")), today) >= AMBER_BUSINESS_DAYS) {
                jdbc.update("UPDATE whatsapp_onboarding_cases SET amber_flagged_at = now(), updated_at = now() WHERE id = ? AND amber_flagged_at IS NULL", r.get("id"));
                meters.counter("control_onboarding_amber_total").increment();
                log.warn("whatsapp onboarding case {} is amber", r.get("id")); // shortcut: ops notification channel is not decided, see DECISIONS_PENDING
                flagged++;
            }
        }
        return flagged;
    }

    private Map<String, Object> byTenant(UUID tenantId, LocalDate today) {
        return view(jdbc.queryForMap("SELECT * FROM whatsapp_onboarding_cases WHERE tenant_id = ?", tenantId), today);
    }

    private Map<String, Object> view(Map<String, Object> r, LocalDate today) {
        String region = (String) r.get("region_code");
        LocalDate start = date(r.get("started_at"));
        LocalDate end = r.get("activated_at") != null ? date(r.get("activated_at")) : today;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("caseId", r.get("id"));
        m.put("tenantId", r.get("tenant_id"));
        m.put("region", region.toUpperCase(Locale.ROOT));
        m.put("step", r.get("step"));
        m.put("owner", r.get("owner_operator_id"));
        m.put("slaDueOn", String.valueOf(r.get("sla_due_on")));
        m.put("ageBusinessDays", BusinessCalendar.businessDaysBetween(region, start, end));
        m.put("amber", r.get("amber_flagged_at") != null && !"active".equals(r.get("step")));
        m.put("notes", r.get("notes"));
        return m;
    }

    private static LocalDate date(Object ts) {
        return ((java.sql.Timestamp) ts).toInstant().atZone(ZoneOffset.UTC).toLocalDate();
    }
}
