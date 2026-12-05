package com.nabd.hms.billing.document;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** IDC-015: staff send an invoice as an OTP-protected link; the PDF is stored once per version and the message carries no amount or name of a service. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Idc015InvoiceSendApiTest extends S15BillingTestBase {

    private ResponseEntity<Map> send(Env e, String invoiceId, Map<String, Object> body) {
        return exchange("/v1/billing/invoices/" + invoiceId + "/document/send", HttpMethod.POST, authedJsonBody(e.ownerToken(), body), Map.class);
    }

    private void consent(Env e, String patientId) {
        UUID p = UUID.fromString(patientId);
        for (String type : new String[]{"data_processing", "messaging"}) {
            inTenantTx(e.tenant().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) SELECT ?,?,? WHERE NOT EXISTS "
                    + "(SELECT 1 FROM consents WHERE patient_id = ? AND consent_type = ?)", e.tenant().id(), p, type, p, type));
        }
    }

    @Test
    void sendsTheStoredA4InvoiceAsASecureLink_onceStoredPerVersion_andRefusesAStranger() {
        Env e = env();
        inTenantTx(e.tenant().id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, a secure message is ready: {{2}}', 2, 'approved')", e.tenant().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String patient = patient(e);
        consent(e, patient);
        String inv = invoice(e, patient, "CONS");

        ResponseEntity<Map> r = send(e, inv, Map.of());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody()).containsKeys("linkId", "expiresAt");
        assertThat(send(e, inv, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM file_objects WHERE purpose = 'claim_pack' AND patient_id = ?::uuid", Integer.class, patient)))
                .as("one stored copy per invoice version").isEqualTo(1);
        assertThat(inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM secure_links WHERE patient_id = ?::uuid AND document_type = 'document'", Integer.class, patient))).isEqualTo(2);
        assertThat(inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'billing.invoice_sent'", Integer.class))).isEqualTo(2);

        String stranger = patient(e);
        consent(e, stranger);
        ResponseEntity<Map> refused = send(e, inv, Map.of("recipientPatientId", stranger));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(refused.getBody().get("type"))).endsWith("recipient-not-allowed");
        assertThat(send(e, UUID.randomUUID().toString(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(send(env(), inv, Map.of()).getStatusCode()).as("another clinic").isEqualTo(HttpStatus.NOT_FOUND);
    }
}
