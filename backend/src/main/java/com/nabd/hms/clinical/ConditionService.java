package com.nabd.hms.clinical;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.clinical.dto.ConditionResponse;
import com.nabd.hms.clinical.dto.ConditionWriteRequest;
import com.nabd.hms.clinical.dto.DueConditionResponse;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.specialty.api.RegisterLink;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static com.nabd.hms.clinical.ConditionModels.ConditionRow;

/** NB-077: mirrors AllergyService — a patient-level problem list, carried forward between
 * encounters by simply being patient-scoped rather than visit-scoped. */
@Service
public class ConditionService {

    private final ConditionRepository repo;
    private final TenantContext tenantContext;

    private final ClinicClock clock;

    private final SensitivityLabeler labeler;
    private final RegisterLink registers;

    ConditionService(ConditionRepository repo, TenantContext tenantContext, ClinicClock clock, SensitivityLabeler labeler, RegisterLink registers) {
        this.registers = registers;
        this.labeler = labeler;
        this.clock = clock;
        this.repo = repo;
        this.tenantContext = tenantContext;
    }

    @Transactional
    public List<ConditionResponse> list(UUID tenantId, UUID patientId) {
        tenantContext.set(tenantId);
        return repo.findActiveByPatient(tenantId, patientId).stream().map(this::toResponse).toList();
    }

    @Transactional
    public ConditionResponse add(UUID tenantId, UUID patientId, UUID callerStaffId, ConditionWriteRequest req) {
        tenantContext.set(tenantId);
        if (!repo.patientExists(tenantId, patientId)) { // OPS-043: a foreign patient id must not be stored
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The requested resource was not found.");
        }
        String icd10 = req.icd10Code() == null || req.icd10Code().isBlank() ? null : req.icd10Code().trim().toUpperCase(java.util.Locale.ROOT);
        UUID id = repo.insert(tenantId, patientId, req.condition(), req.reviewDueDate(), callerStaffId, icd10);
        registers.diagnosisRecorded(tenantId, patientId, icd10, callerStaffId); // CLN-046: E11.9 etc. enrol the patient in the matching register
        // IDC-028 AC2: the condition and the open visit's notes take the floor its ICD code calls for
        labeler.label(tenantId, SensitivityLabeler.Resource.CONDITIONS, id);
        labeler.labelDraftNotes(tenantId, patientId);
        return repo.findActiveByPatient(tenantId, patientId).stream()
                .filter(c -> c.id().equals(id)).findFirst().map(this::toResponse).orElseThrow();
    }

    @Transactional
    public void resolve(UUID tenantId, UUID id) {
        tenantContext.set(tenantId);
        if (repo.resolve(tenantId, id) == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The requested resource was not found.");
        }
    }

    @Transactional
    public List<DueConditionResponse> due(ReadScope scope) {
        UUID tenantId = scope.tenantId();
        tenantContext.set(tenantId);
        return repo.findDue(scope, clock.today(tenantId)).stream()
                .map(d -> new DueConditionResponse(d.id(), d.patientId(), d.patientName(), d.condition(), d.reviewDueDate()))
                .toList();
    }

    private ConditionResponse toResponse(ConditionRow c) {
        return new ConditionResponse(c.id(), c.patientId(), c.condition(), c.status(), c.reviewDueDate(),
                c.recordedBy(), c.recordedAt(), c.icd10Code());
    }
}
