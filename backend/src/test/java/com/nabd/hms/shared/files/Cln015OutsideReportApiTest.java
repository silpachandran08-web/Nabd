package com.nabd.hms.shared.files;

import com.nabd.hms.common.ModuleGrant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-015 AC3: an outside report filed on a visit enters the inbox of the patient's last treating doctor (not the person who filed it). */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln015OutsideReportApiTest extends FilesApiTestBase {

    private String attach(String token, String visit, String fileId, String kind) {
        ResponseEntity<Map> r = exchange("/v1/clinical/visits/" + visit + "/attachments", HttpMethod.POST,
                authedJsonBody(token, Map.of("fileId", fileId, "kind", kind, "note", "CBC")), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("attachmentId");
    }

    @Test
    void anOutsideReportGoesToTheLastTreatingDoctorsInbox() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff desk = seedStaff(t, seedFullAccessRole(t.id()), "desk@c15f.test", "+919800400001", false);
        UUID docRole = seedRole(t.id(), "Doc A", false, new ModuleGrant("clinical", true, true, true, false, false, false, false), fullGrant("queue"), fullGrant("patients"));
        SeededStaff doctor = com.nabd.hms.support.ClinicianFixture.licensed(seedStaff(t, docRole, "doc@c15f.test", "+919800400002", false));
        String deskTok = loginAndGetAccessToken(desk), docTok = loginAndGetAccessToken(doctor);
        String patient = registerPatient(deskTok, "Outside Person", "+919800400003");
        String first = checkIn(deskTok, patient, doctor.id());
        String fileId = uploadAndComplete(deskTok, "outside_report", "application/pdf", pdf(2000));
        assertThat(awaitStatus(deskTok, fileId, "available", "infected")).isEqualTo("available");

        assertThat(items(docTok)).isEmpty();
        String attachment = attach(deskTok, first, fileId, "outside_report");
        List<Map<String, Object>> inbox = items(docTok);
        assertThat(inbox).hasSize(1);
        assertThat(inbox.get(0)).containsEntry("sourceKind", "upload").containsEntry("test", "Outside report").containsEntry("status", "new").containsEntry("flag", "normal");
        assertThat(inbox.get(0).get("patientId")).isEqualTo(patient);
        assertThat(su().queryForObject("SELECT source_id::text FROM result_reviews WHERE tenant_id = ? AND id = ?::uuid", String.class, t.id(), inbox.get(0).get("id"))).isEqualTo(attachment);

        // "last treating doctor": a later visit with another doctor takes the next report
        SeededStaff second = com.nabd.hms.support.ClinicianFixture.licensed(seedStaff(t, seedRole(t.id(), "Doc B", false, new ModuleGrant("clinical", true, true, true, false, false, false, false), fullGrant("queue"), fullGrant("patients")), "doc2@c15f.test", "+919800400004", false));
        String secondTok = loginAndGetAccessToken(second);
        String later = checkIn(deskTok, patient, second.id());
        String file2 = uploadAndComplete(deskTok, "outside_report", "application/pdf", pdf(2100));
        assertThat(awaitStatus(deskTok, file2, "available", "infected")).isEqualTo("available");
        attach(deskTok, later, file2, "outside_report");
        assertThat(items(secondTok)).hasSize(1);
        assertThat(items(docTok)).as("the first doctor keeps only the first report").hasSize(1);

        // a photo or x-ray is not a result to review
        String file3 = uploadAndComplete(deskTok, "xray", "application/pdf", pdf(2200));
        assertThat(awaitStatus(deskTok, file3, "available", "infected")).isEqualTo("available");
        attach(deskTok, later, file3, "xray");
        assertThat(items(secondTok)).hasSize(1);
    }

    private List<Map<String, Object>> items(String token) {
        ResponseEntity<Map> r = exchange("/v1/clinical/results-inbox?filter=all", HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }
}
