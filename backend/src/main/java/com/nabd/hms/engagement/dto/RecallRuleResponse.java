package com.nabd.hms.engagement.dto;

import java.util.UUID;

public record RecallRuleResponse(UUID id, String name, String specialty, RecallRuleRequest.Trigger trigger, Integer intervalDays,
                                 int callbackAfterDays, int maxMessages, String purpose, boolean active) {
}
