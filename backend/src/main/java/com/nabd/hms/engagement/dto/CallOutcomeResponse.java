package com.nabd.hms.engagement.dto;

import java.time.LocalDate;

/** status is the recall's status after the call; tryAgainDate is set while the recall stays open and snoozed. */
public record CallOutcomeResponse(String status, int attempts, LocalDate tryAgainDate) {
}
