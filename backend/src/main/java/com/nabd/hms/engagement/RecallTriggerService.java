package com.nabd.hms.engagement;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * COM-053: the nightly pass that turns recall-rule triggers into recall_orders for the bound tenant (TenantScope). Idempotent: an order is
 * unique per patient + rule + source object (invoice, chronic condition, vaccine dose), so a re-run, or a run after a missed night, adds nothing.
 * Only ACTIVE rules create orders; deactivating a rule leaves its pending orders alone. A charge rule applies to invoices created after the rule
 * (no retroactive recalls) in the last {@value #INVOICE_LOOKBACK_DAYS} days. A register or vaccine order follows its source: a moved review
 * date moves a still-pending order, and a resolved condition or a given/skipped dose cancels it.
 */
@Service
public class RecallTriggerService {

    static final int INVOICE_LOOKBACK_DAYS = 30;

    private final JdbcTemplate jdbc;
    private final ClinicClock clock;
    private final EventPublisher events;
    private final RecallRuleRepository rules;

    RecallTriggerService(JdbcTemplate jdbc, ClinicClock clock, EventPublisher events, RecallRuleRepository rules) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.events = events;
        this.rules = rules;
    }

    /** Returns the number of orders created. */
    @Transactional
    public int run(UUID tenantId) {
        rules.seedStarterRules(tenantId);
        LocalDate today = clock.clinicDate(tenantId);
        String zone = clock.zone(tenantId).getId();
        int n = publish(tenantId, jdbc.queryForList("""
                INSERT INTO recall_orders (tenant_id, patient_id, doctor_id, rule_id, source, source_ref, reason_code, interval_days, due_date)
                SELECT DISTINCT ON (i.patient_id, r.id, i.id) i.tenant_id, i.patient_id, i.doctor_id, r.id, 'rule', i.id::text,
                       'rule_' || substr(r.id::text, 1, 8), r.interval_days, (i.created_at AT TIME ZONE ?)::date + r.interval_days
                  FROM recall_rules r
                  JOIN invoices i ON i.tenant_id = r.tenant_id AND i.status = 'paid' AND i.patient_id IS NOT NULL AND i.created_at >= r.created_at
                       AND i.created_at >= now() - make_interval(days => ?)
                  JOIN invoice_line_items li ON li.invoice_id = i.id AND li.tenant_id = i.tenant_id
                       AND (lower(li.charge_code) = lower(r.trigger_ref) OR lower(li.charge_name) = lower(r.trigger_ref))
                 WHERE r.tenant_id = ? AND r.active AND r.trigger_type = 'charge'
                ON CONFLICT (tenant_id, patient_id, rule_id, source_ref) WHERE source_ref IS NOT NULL DO NOTHING
                RETURNING id, patient_id, due_date""", zone, INVOICE_LOOKBACK_DAYS, tenantId));
        n += publish(tenantId, jdbc.queryForList("""
                INSERT INTO recall_orders (tenant_id, patient_id, rule_id, source, source_ref, reason_code, due_date)
                SELECT c.tenant_id, c.patient_id, r.id, 'register', c.id::text, 'register_review', c.review_due_date
                  FROM recall_rules r
                  JOIN chronic_conditions c ON c.tenant_id = r.tenant_id AND c.status = 'active' AND c.review_due_date IS NOT NULL
                       AND (r.trigger_ref IS NULL OR lower(c.condition) = lower(r.trigger_ref))
                 WHERE r.tenant_id = ? AND r.active AND r.trigger_type = 'chronic_condition'
                ON CONFLICT (tenant_id, patient_id, rule_id, source_ref) WHERE source_ref IS NOT NULL
                  DO UPDATE SET due_date = EXCLUDED.due_date, updated_at = now() WHERE recall_orders.status = 'pending' AND recall_orders.due_date <> EXCLUDED.due_date
                RETURNING id, patient_id, due_date, (xmax = 0) AS inserted""", tenantId));
        n += publish(tenantId, jdbc.queryForList("""
                INSERT INTO recall_orders (tenant_id, patient_id, rule_id, source, source_ref, reason_code, due_date)
                SELECT d.tenant_id, d.patient_id, r.id, 'vaccine', d.dose_code,
                       left(regexp_replace(lower(d.dose_code), '[^a-z0-9_.-]', '_', 'g'), 64), d.due_on
                  FROM recall_rules r
                  JOIN child_vaccine_doses d ON d.tenant_id = r.tenant_id AND d.status IN ('due', 'overdue')
                       AND (r.trigger_ref IS NULL OR lower(d.dose_code) = lower(r.trigger_ref))
                 WHERE r.tenant_id = ? AND r.active AND r.trigger_type = 'vaccine'
                ON CONFLICT (tenant_id, patient_id, rule_id, source_ref) WHERE source_ref IS NOT NULL
                  DO UPDATE SET due_date = EXCLUDED.due_date, updated_at = now() WHERE recall_orders.status = 'pending' AND recall_orders.due_date <> EXCLUDED.due_date
                RETURNING id, patient_id, due_date, (xmax = 0) AS inserted""", tenantId));
        // a resolved condition or a dose given/skipped elsewhere no longer needs its still-pending recall
        jdbc.update("""
                UPDATE recall_orders o SET status = 'cancelled', updated_at = now()
                 WHERE o.tenant_id = ? AND o.status = 'pending' AND o.rule_id IS NOT NULL AND (
                   (o.source = 'register' AND NOT EXISTS (SELECT 1 FROM chronic_conditions c WHERE c.tenant_id = o.tenant_id AND c.id::text = o.source_ref
                                                           AND c.status = 'active' AND c.review_due_date IS NOT NULL))
                   OR (o.source = 'vaccine' AND NOT EXISTS (SELECT 1 FROM child_vaccine_doses d WHERE d.tenant_id = o.tenant_id AND d.patient_id = o.patient_id
                                                             AND d.dose_code = o.source_ref AND d.status IN ('due', 'overdue'))))""", tenantId);
        return n;
    }

    /** One RECALL_CREATED per order really created (an upsert that only moved a date returns inserted = false). */
    private int publish(UUID tenantId, List<Map<String, Object>> rows) {
        int n = 0;
        for (Map<String, Object> r : rows) {
            if (Boolean.FALSE.equals(r.get("inserted"))) continue;
            UUID id = (UUID) r.get("id");
            events.publish(tenantId, DomainEventType.RECALL_CREATED, id,
                    Map.of("recallId", id.toString(), "patientId", r.get("patient_id").toString(), "dueDate", r.get("due_date").toString()));
            n++;
        }
        return n;
    }
}
