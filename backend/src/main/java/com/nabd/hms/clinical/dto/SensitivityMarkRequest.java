package com.nabd.hms.clinical.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/** IDC-028: the labels the author wants above the floor (an empty list unmarks) and why. */
public record SensitivityMarkRequest(@NotNull @Size(max = 6) List<String> categories, @NotBlank @Size(max = 500) String reason) {
}
