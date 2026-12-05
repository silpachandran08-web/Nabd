package com.nabd.hms.queue.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

/** ACC-027: channel ('desk' | 'chat') and the day-scope fields (scope 'day' = any doctor of the specialty; doctorId is then the offered doctor or null). */
public record WaitlistEntryResponse(UUID id, UUID doctorId, UUID patientId, String patientName, Instant joinedAt,
                                     String status, Instant offeredSlotStart, Instant offerExpiresAt, UUID bookedAppointmentId,
                                     String channel, String scope, LocalDate preferredDate, LocalTime windowStart, LocalTime windowEnd) {
}
