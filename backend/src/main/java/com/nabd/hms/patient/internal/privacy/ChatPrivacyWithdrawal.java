package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.patient.api.PatientConsentCommands;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * COM-051: 'Stop marketing' and 'Withdraw consent for messages' from the WhatsApp privacy menu. Same effect as a COM-002 STOP: no OTP,
 * the withdrawal is one append-only consents row per patient on that phone (and the consent.changed event the Comms Gateway acts on
 * at once). It never deletes clinical data. The audit row names the purpose, the channel and the phone hash (never the digits).
 * shortcut: no phone-level suppression row (messaging_suppressions is owned by the messaging module); every patient on the number has a
 * consent row, which is what the send gate reads. Upgrade when a number without a patient record needs the menu.
 */
@Service
public class ChatPrivacyWithdrawal {

    static final Set<String> PURPOSES = Set.of("marketing", "messaging");
    static final String SOURCE = "whatsapp_privacy_menu";

    @Schema(name = "ChatConsentWithdrawn")
    public record Withdrawn(String purpose, int changed) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final PatientConsentCommands consents;
    private final AuditService audit;

    ChatPrivacyWithdrawal(JdbcTemplate jdbc, TenantContext tenantContext, PatientConsentCommands consents, AuditService audit) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.consents = consents;
        this.audit = audit;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Withdrawn withdraw(String serviceId, String phoneHash, String purpose) {
        if (!PURPOSES.contains(purpose)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "purpose must be marketing or messaging.");
        }
        var tenant = tenantContext.current();
        List<String> digits = jdbc.queryForList("SELECT DISTINCT phone_digits FROM patients WHERE tenant_id = ? AND status = 'active' AND phone_digits <> '' "
                + "AND encode(sha256(decode(phone_digits, 'escape')), 'hex') = ?", String.class, tenant, phoneHash);
        if (digits.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "patient-not-found", "Patient not found", "No patient record matches.", Map.of("code", "PATIENT_NOT_FOUND"));
        }
        int changed = 0;
        java.util.UUID first = null;
        for (String d : digits) {
            PatientConsentCommands.Result r = consents.withdrawByPhone(d, purpose, SOURCE, 0L);
            changed += r.changed();
            if (first == null && !r.patientIds().isEmpty()) {
                first = r.patientIds().get(0);
            }
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("purpose", purpose);
        after.put("channel", "whatsapp");
        after.put("phoneHash", phoneHash);
        after.put("changed", changed);
        audit.record(tenant, "system", null, "patient via edge", serviceId, null, "dsr.consent_withdrawn_chat", "patient", first, null, after);
        return new Withdrawn(purpose, changed);
    }
}
