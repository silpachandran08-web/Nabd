package com.nabd.hms.staff.dto;

import java.util.List;
import java.util.UUID;

/** ADM-019: a role the caller may delegate, with its permissions (module:action) and whether an Owner step-up is needed. */
public record GrantableRoleResponse(UUID id, String name, List<String> permissions, boolean stepUpRequired) {
}
