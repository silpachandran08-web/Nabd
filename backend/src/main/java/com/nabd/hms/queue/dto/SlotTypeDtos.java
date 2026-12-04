package com.nabd.hms.queue.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** ACC-014 request/response shapes. */
public final class SlotTypeDtos {
    private SlotTypeDtos() {}

    public record SlotTypeWrite(@NotBlank @Pattern(regexp = "^[a-z0-9_]{1,30}$") String code, Map<String, @Size(max = 60) String> labels,
                                @Pattern(regexp = "^#[0-9a-fA-F]{6}$") String colour) {}

    public record SlotTypeResponse(UUID id, String code, Map<String, String> labels, String colour) {}

    public record SlotTypeCreated(UUID id) {}

    /** fromMinute/toMinute both null = the whole session; otherwise minutes of the clinic day, [from, to). */
    public record RuleWrite(@NotBlank String slotType, Integer fromMinute, Integer toMinute) {}

    public record RulesWrite(@NotNull @Size(max = 20) List<@Valid RuleWrite> rules) {}

    public record RuleResponse(String slotType, Integer fromMinute, Integer toMinute) {}

    public record ProfileWrite(@Size(max = 10) List<@Pattern(regexp = "^[a-z]{2,3}$") String> languages,
                               @Pattern(regexp = "^(female|male)$") String gender) {}

    public record ProfileResponse(List<String> languages, String gender) {}

    public record DoctorListItem(UUID id, String displayName, String specialty, List<String> languages, List<String> slotTypes) {}

    public record DoctorList(List<DoctorListItem> items) {}
}
