package com.nabd.hms.clinical;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.shared.FileStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** COM-033: files a voice note or photo the patient sent on WhatsApp (already scanned by Comms) as a visit attachment, so the consult lists it. */
@Service
public class PatientMediaAttacher {

    public static final String KIND = "patient_media";

    private final AttachmentService attachments;
    private final AttachmentRepository repo;
    private final FileStore files;
    private final TenantContext tenantContext;

    PatientMediaAttacher(AttachmentService attachments, AttachmentRepository repo, FileStore files, TenantContext tenantContext) {
        this.attachments = attachments;
        this.repo = repo;
        this.files = files;
        this.tenantContext = tenantContext;
    }

    /** The patient the visit belongs to (the caller compares it with the thread's patient); empty when the visit is not this tenant's. */
    @Transactional(readOnly = true)
    public Optional<UUID> visitPatient(UUID visitId) {
        return repo.visitPatient(tenantContext.current(), visitId);
    }

    /** Stores the bytes as an available file bound to the visit's patient, then attaches it. Returns the attachment id (the documentId). */
    @Transactional
    public UUID attach(UUID visitId, String contentType, byte[] data, Instant receivedAt, UUID staffId, String ip) {
        UUID patientId = visitPatient(visitId).orElseThrow(ApiException::notFound);
        UUID fileId = files.storeGenerated(staffId, "whatsapp_media", contentType, data, patientId, visitId);
        return attachments.attach(visitId, fileId, KIND, null, staffId, ip, receivedAt);
    }
}
