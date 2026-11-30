package com.nabd.hms.clinical.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record NoteResponse(UUID id, UUID queueEntryId, UUID patientId, UUID doctorId, String subjective,
                            String objective, String assessment, String plan, String diagnosis, String status,
                            Instant signedAt, Instant updatedAt, UUID signedBy, List<String> sensitivity) {
}
