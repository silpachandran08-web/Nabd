package com.nabd.hms.queue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-053: tagged click-to-WhatsApp links, the booking and the visit that carry the tag, and the sources report per tag. */
class Adm053CampaignLinksApiTest extends BookingRequestTestBase {

    private Clinic clinicWithNumber() {
        Clinic c = clinic();
        su().update("UPDATE tenants SET whatsapp_number = '+91 98765 43210' WHERE id = ?", c.tenant().id());
        return c;
    }

    private ResponseEntity<Map> createLink(Clinic c, String tag, String promo) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("channel", "instagram", "tag", tag));
        if (promo != null) body.put("promoCode", promo);
        return post("/v1/growth/links", c.staffToken(), body);
    }

    @Test
    void aLinkIsAWaMeUrlWithOnlyTheTagAndIsAudited() {
        Clinic c = clinicWithNumber();
        ResponseEntity<Map> r = createLink(c, "IG-Oct", "skin10");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody()).containsEntry("url", "https://wa.me/919876543210?text=CMP-IG-Oct").containsEntry("promoCode", "SKIN10").containsEntry("tag", "IG-Oct");
        assertThat((String) r.getBody().get("url")).doesNotContain(c.refA()).doesNotContain(c.patientA().toString());
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'growth.link_created'", Integer.class, c.tenant().id())).isEqualTo(1);
        ResponseEntity<List> list = exchange("/v1/growth/links", HttpMethod.GET, authed(c.staffToken()), List.class);
        assertThat(list.getBody()).hasSize(1);
    }

    @Test
    void aTagCanBeUsedOnceWhateverItsCase() {
        Clinic c = clinicWithNumber();
        assertThat(createLink(c, "IG-Oct", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> again = createLink(c, "ig-oct", null);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody()).containsEntry("code", "TAG_EXISTS");
    }

    @Test
    void badInputIsRefusedAndAClinicWithoutANumberCannotMakeLinks() {
        Clinic c = clinicWithNumber();
        assertThat(createLink(c, "a b", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(createLink(c, "IG-Oct", "x").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/v1/growth/links", c.staffToken(), Map.of("channel", "myspace", "tag", "IG-Oct")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        su().update("UPDATE tenants SET whatsapp_number = NULL WHERE id = ?", c.tenant().id());
        assertThat(createLink(c, "IG-Oct", null).getStatusCode().value()).isEqualTo(422);
    }

    @Test
    void anotherClinicCannotSeeOrTagWithTheLink() {
        Clinic a = clinicWithNumber(), b = clinicWithNumber();
        assertThat(createLink(a, "IG-Oct", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/growth/links", HttpMethod.GET, authed(b.staffToken()), List.class).getBody()).isEmpty();
        UUID appt = UUID.fromString((String) route(b, b.refA(), b.slot(0), Map.of("campaignTag", "IG-Oct")).getBody().get("appointmentId"));
        assertThat(su().queryForObject("SELECT source_tag FROM appointments WHERE id = ?", String.class, appt)).isNull();
        assertThat(createLink(b, "IG-Oct", null).getStatusCode()).isEqualTo(HttpStatus.CREATED); // the tag is free in clinic b
    }

    @Test
    void aTaggedBookingCarriesTheTagThroughCheckInToTheSourcesReport() {
        Clinic c = clinicWithNumber();
        createLink(c, "IG-Oct", "SKIN10");
        UUID tagged = UUID.fromString((String) route(c, c.refA(), c.slot(0), Map.of("campaignTag", "ig-oct")).getBody().get("appointmentId"));
        UUID unknown = UUID.fromString((String) route(c, c.refB(), c.slot(1), Map.of("campaignTag", "NOPE")).getBody().get("appointmentId"));
        assertThat(su().queryForObject("SELECT source_tag FROM appointments WHERE id = ?", String.class, tagged)).isEqualTo("IG-Oct");
        assertThat(su().queryForObject("SELECT source_tag FROM appointments WHERE id = ?", String.class, unknown)).isNull();

        // today, confirmed: the desk checks the patient in
        su().update("UPDATE appointments SET status = 'scheduled', start_time = now(), end_time = now() + interval '15 minutes' WHERE id = ?", tagged);
        ResponseEntity<Map> in = post("/v1/queue/check-in", c.staffToken(), Map.of("appointmentId", tagged.toString(), "patientId", c.patientA().toString(), "doctorId", c.doctorId().toString()));
        assertThat(in.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForMap("SELECT source, source_tag FROM queue_entries WHERE appointment_id = ?", tagged)).containsEntry("source", "campaign").containsEntry("source_tag", "IG-Oct");

        List<Map> rows = exchange("/v1/reports/sources?days=30", HttpMethod.GET, authed(c.staffToken()), List.class).getBody();
        Map row = rows.stream().filter(r -> "IG-Oct".equals(r.get("sourceTag"))).findFirst().orElseThrow();
        assertThat(row).containsEntry("source", "campaign").containsEntry("visitCount", 1);
        assertThat(((Number) row.get("bookingCount")).longValue()).isEqualTo(1L);
        assertThat(rows.stream().filter(r -> !"campaign".equals(r.get("source")))).allSatisfy(r -> assertThat(r.get("bookingCount")).isNull());
    }
}
