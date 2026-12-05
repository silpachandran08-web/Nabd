package com.nabd.hms.engagement.dto;

/** COM-053: POST needs name and trigger; PATCH sends only what changes (a null field stays as it is). */
public record RecallRuleRequest(String name, Trigger trigger, Integer intervalDays, Integer callbackAfterDays, Integer maxMessages,
                                String purpose, Boolean active) {

    /** type: charge | chronic_condition | vaccine; one of chargeCode / condition / vaccine names what fires it (condition and vaccine empty = any). */
    public record Trigger(String type, String chargeCode, String condition, String vaccine) {
    }
}
