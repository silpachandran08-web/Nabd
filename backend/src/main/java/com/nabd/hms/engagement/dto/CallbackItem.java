package com.nabd.hms.engagement.dto;

import java.time.LocalDate;
import java.util.UUID;

/** COM-055: one row of the desk callback list. kind 'recall' carries recallId (outcomes can be logged); 'missed_follow_up' carries appointmentId. */
public record CallbackItem(String kind, UUID recallId, UUID appointmentId, Patient patient, Doctor doctor, String reasonLabel,
                           LocalDate dueDate, int daysOverdue, int messagesSent, int attempts, String lastOutcome, LocalDate tryAgainDate) {

    public record Patient(UUID id, String name, String phone) {
    }

    public record Doctor(UUID id, String name) {
    }
}
