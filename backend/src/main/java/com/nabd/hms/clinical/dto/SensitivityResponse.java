package com.nabd.hms.clinical.dto;

import java.util.List;

/** IDC-028: the row's stored labels after the call. */
public record SensitivityResponse(List<String> sensitivity) {
}
