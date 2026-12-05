package com.nabd.hms.clinical.api;

import java.util.UUID;

/** CLN-056: lets the clinical module ask the specialty module whether the patient has an active pregnancy episode (the pregnancy status then may not be lowered by hand). */
public interface PregnancyEpisodes {

    boolean hasActive(UUID tenantId, UUID patientId);
}
