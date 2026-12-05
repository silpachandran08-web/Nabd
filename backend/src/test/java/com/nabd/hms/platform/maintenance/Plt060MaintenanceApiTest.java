package com.nabd.hms.platform.maintenance;

import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-060: scheduling, per-market validation, the per-clinic event and WhatsApp request, and who sees the notice when. */
class Plt060MaintenanceApiTest extends ApiTestBase {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final ZoneId RIYADH = ZoneId.of("Asia/Riyadh");

    @Autowired MaintenanceScheduledNotifier notifier;

    private String operator(String role) {
        return platformLoginAndGetAccessToken(seedOperator("op-" + UUID.randomUUID() + "@nabd.internal", role, false));
    }

    private SeededTenant clinic(String region, ZoneId zone) {
        UUID id = UUID.randomUUID();
        String slug = "m" + id.toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate, consent_default_deny, day_start_minute) VALUES (?,?,?,?,'active',?,'live',false,0)",
                id, slug, "Maint Clinic " + slug, region, zone.getId());
        inTenantTx(id, () -> jdbc.update("INSERT INTO departments (tenant_id, name, is_default) VALUES (?,'General',true)", id));
        return tenantHandle(id, slug);
    }

    private static Instant local(ZoneId zone, int daysAhead, String time) {
        return LocalDate.now(ZoneOffset.UTC).plusDays(daysAhead).atTime(java.time.LocalTime.parse(time)).atZone(zone).toInstant();
    }

    private ResponseEntity<Map> schedule(String op, List<String> regions, List<UUID> tenants, Instant start, Instant end) {
        return exchange("/v1/platform/maintenance-windows", HttpMethod.POST, authedJsonBody(op, Map.of("regions", regions,
                "tenantIds", tenants.stream().map(UUID::toString).toList(), "startsAt", start.toString(), "endsAt", end.toString(),
                "reason", "Database upgrade")), Map.class);
    }

    @Test
    void windowStartingBefore2200IstIsRefused() {
        SeededTenant t = clinic("IN", IST);
        ResponseEntity<Map> r = schedule(operator("super_admin"), List.of("IN"), List.of(t.id()), local(IST, 5, "21:30"), local(IST, 5, "23:30"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(r.getBody().get("title")).isEqualTo("WINDOW_OUTSIDE_ALLOWED_HOURS");
    }

    @Test
    void windowLessThan24HoursAheadIsRefused() {
        SeededTenant t = clinic("IN", IST);
        Instant start = Instant.now().plusSeconds(20 * 3600);
        // an in-hours start 20 h from now: move it to the next 22:30 IST that is still under 24 h away only when one exists, else use the clock-independent rule test
        Instant night = start.atZone(IST).toLocalDate().atTime(22, 30).atZone(IST).toInstant();
        if (night.isBefore(Instant.now().plusSeconds(3600)) || night.isAfter(Instant.now().plusSeconds(23 * 3600))) {
            night = start.atZone(IST).toLocalDate().plusDays(1).atTime(22, 30).atZone(IST).toInstant();
            if (night.isAfter(Instant.now().plusSeconds(23 * 3600))) {
                return; // no 22:30 IST within the next 23 h right now; MaintenanceRulesTest covers the rule with a fixed clock
            }
        }
        ResponseEntity<Map> r = schedule(operator("super_admin"), List.of("IN"), List.of(t.id()), night, night.plusSeconds(3600));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(r.getBody().get("title")).isEqualTo("NOTICE_TOO_SHORT");
    }

    @Test
    void saudiClinicNeedsStartFrom2300RiyadhAndKeepsItsOwnWindowsApart() {
        SeededTenant ksa = clinic("SA", RIYADH);
        String op = operator("super_admin");
        assertThat(schedule(op, List.of("SA"), List.of(ksa.id()), local(RIYADH, 5, "22:30"), local(RIYADH, 5, "23:30")).getBody().get("title"))
                .isEqualTo("WINDOW_OUTSIDE_ALLOWED_HOURS");
        ResponseEntity<Map> ok = schedule(op, List.of("SA"), List.of(ksa.id()), local(RIYADH, 5, "23:00"), local(RIYADH, 6, "05:00"));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(ok.getBody().get("notifiedTenants")).isEqualTo(1);
    }

    @Test
    void namedClinicOutsideTheListedRegionIsRefused() {
        SeededTenant in = clinic("IN", IST);
        ResponseEntity<Map> r = schedule(operator("super_admin"), List.of("SA"), List.of(in.id()), local(RIYADH, 5, "23:00"), local(RIYADH, 6, "05:00"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(r.getBody().get("title")).isEqualTo("TENANT_NOT_IN_REGION");
    }

    @Test
    void onlyAnOperatorWithTheEditAuthorityMaySchedule() {
        SeededTenant t = clinic("IN", IST);
        Instant s = local(IST, 5, "22:30");
        assertThat(schedule(operator("sre"), List.of("IN"), List.of(t.id()), s, s.plusSeconds(3600)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(schedule(operator("billing"), List.of("IN"), List.of(t.id()), s, s.plusSeconds(3600)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void validWindowNoticesOwnersAtOnceAndStaffOnlyInTheLastHourAndOtherClinicsSeeNothing() {
        SeededTenant t = clinic("IN", IST);
        SeededTenant other = clinic("IN", IST);
        String op = operator("super_admin");
        Instant start = local(IST, 5, "22:30");
        ResponseEntity<Map> r = schedule(op, List.of("IN"), List.of(t.id()), start, start.plusSeconds(4 * 3600));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID window = UUID.fromString((String) r.getBody().get("windowId"));
        assertThat(r.getBody().get("notifiedTenants")).isEqualTo(1);

        // the per-clinic event exists, for that clinic only
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'platform.maintenance.scheduled.v1'", Integer.class))).isEqualTo(1);
        assertThat(inTenantTx(other.id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'platform.maintenance.scheduled.v1'", Integer.class))).isZero();

        // owner: announced now. Reception: nothing until the last hour. Other clinic: nothing.
        String owner = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "o@m60.test", "+919500060001", false));
        UUID desk = seedRole(t.id(), "Reception", false, fullGrant("queue"));
        String staff = loginAndGetAccessToken(seedStaff(t, desk, "r@m60.test", "+919500060002", false));
        String stranger = loginAndGetAccessToken(seedStaff(other, seedFullAccessRole(other.id()), "x@m60.test", "+919500060003", false));
        assertThat(notices(owner)).hasSize(1).first().satisfies(n -> {
            assertThat(n.get("windowId")).isEqualTo(window.toString());
            assertThat(n.get("phase")).isEqualTo("announced");
        });
        assertThat(notices(staff)).isEmpty();
        assertThat(notices(stranger)).isEmpty();

        // 30 minutes before the start the desk sees it too: move the window, the reading rule is the same
        jdbc.update("UPDATE master.maintenance_windows SET starts_at = now() + interval '30 minutes', ends_at = now() + interval '4 hours' WHERE id = ?", window);
        assertThat(notices(staff)).hasSize(1).first().satisfies(n -> assertThat(n.get("phase")).isEqualTo("imminent"));
        assertThat(notices(owner)).hasSize(1);
        jdbc.update("UPDATE master.maintenance_windows SET starts_at = now() - interval '5 minutes' WHERE id = ?", window);
        assertThat(notices(staff)).first().satisfies(n -> assertThat(n.get("phase")).isEqualTo("in_progress"));
        jdbc.update("UPDATE master.maintenance_windows SET status = 'cancelled' WHERE id = ?", window);
        assertThat(notices(owner)).isEmpty();
    }

    @Test
    void notifierSendsOneWhatsAppRequestPerActiveOwnerAndNeverTwice() throws Exception {
        SeededTenant t = clinic("IN", IST);
        inTenantTx(t.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'maintenance_notice', ?, 'en', 'UTILITY', 'Clinic', '{{1}} {{2}} {{3}}', 3, 'approved')
                """, t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        seedStaff(t, seedFullAccessRole(t.id()), "o2@m60.test", "+919500060010", false);
        Instant start = local(IST, 5, "22:30");
        ResponseEntity<Map> r = schedule(operator("super_admin"), List.of("IN"), List.of(t.id()), start, start.plusSeconds(3 * 3600));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String payload = inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'platform.maintenance.scheduled.v1'", String.class));
        OutboxEvent ev = new OutboxEvent(1, t.id(), "platform.maintenance.scheduled.v1", payload, 0);
        inTenantTx(t.id(), () -> { try { notifier.handle(ev); notifier.handle(ev); } catch (Exception e) { throw new IllegalStateException(e); } });
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'maintenance_notice'", Integer.class))).isEqualTo(1);
    }

    @Test
    void clinicWithoutAnApprovedTemplateGetsNoWhatsAppRequestButTheWindowStands() throws Exception {
        SeededTenant t = clinic("IN", IST);
        seedStaff(t, seedFullAccessRole(t.id()), "o3@m60.test", "+919500060020", false);
        Instant start = local(IST, 5, "22:30");
        assertThat(schedule(operator("super_admin"), List.of("IN"), List.of(t.id()), start, start.plusSeconds(3600)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String payload = inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'platform.maintenance.scheduled.v1'", String.class));
        inTenantTx(t.id(), () -> { try { notifier.handle(new OutboxEvent(1, t.id(), "platform.maintenance.scheduled.v1", payload, 0)); } catch (Exception e) { throw new IllegalStateException(e); } });
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'maintenance_notice'", Integer.class))).isZero();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> notices(String token) {
        return (List<Map<String, Object>>) exchange("/v1/maintenance-notices", HttpMethod.GET, authed(token), Map.class).getBody().get("notices");
    }
}
