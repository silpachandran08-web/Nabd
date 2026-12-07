package com.nabd.hms.clinical;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.FileStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

/** PLT-030: attaches a scanned file to a visit. The read side (list, signed URL) is gated and logged by AttachmentController. */
@Service
class AttachmentService {

    private final AttachmentRepository repo;
    private final FileStore files;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final TenantContext tenantContext;
    private final ResultsInboxService results;

    AttachmentService(AttachmentRepository repo, FileStore files, AuditService audit, ActorDirectory actors, TenantContext tenantContext, ResultsInboxService results) {
        this.repo = repo;
        this.files = files;
        this.audit = audit;
        this.actors = actors;
        this.tenantContext = tenantContext;
        this.results = results;
    }

    @Transactional
    UUID attach(UUID visitId, UUID fileId, String kind, String note, UUID staffId, String ip) {
        return attach(visitId, fileId, kind, note, staffId, ip, null);
    }

    @Transactional
    UUID attach(UUID visitId, UUID fileId, String kind, String note, UUID staffId, String ip, java.time.Instant receivedAt) {
        UUID tenantId = tenantContext.current();
        UUID patientId = repo.visitPatient(tenantId, visitId).orElseThrow(ApiException::notFound);
        FileStore.FileInfo f = files.info(fileId).orElseThrow(ApiException::notFound);
        if (!"available".equals(f.status()) || !files.bind(fileId, patientId, visitId)) {
            throw new ApiException(HttpStatus.CONFLICT, "FILE_NOT_AVAILABLE", "File not available", "The file is not scanned and clean, or belongs to another patient.");
        }
        UUID id;
        try {
            id = repo.insert(tenantId, visitId, patientId, fileId, kind, note, staffId, receivedAt);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "FILE_NOT_AVAILABLE", "File not available", "The file is already attached to this visit.");
        }
        if ("outside_report".equals(kind)) results.onOutsideReport(patientId, id); // CLN-015: an outside report is a result for the last treating doctor to review
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), ip, "attachment.added", "visit_attachment", id, null,
                Map.of("kind", kind, "fileId", fileId.toString())); // ids and kind only: the note is free text
        return id;
    }

    @Transactional
    java.util.List<AttachmentController.Item> list(UUID visitId) {
        return repo.list(tenantContext.current(), visitId).stream().map(r -> new AttachmentController.Item(r.id(), r.patientId(), r.fileId(), r.kind(), r.note(),
                r.createdAt(), files.info(r.fileId()).map(FileStore.FileInfo::contentType).orElse(null), r.receivedAt())).toList();
    }
}
