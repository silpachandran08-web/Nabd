package com.nabd.hms.lab.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Released numeric lab results of one patient for the given LOINC codes, oldest first; entered or unreleased results are never returned. */
public interface LabTrendSource {

    record Point(Instant at, BigDecimal value, String unit) {
    }

    /** The newest {@code limit} points at or after {@code from} (null = no lower bound), returned oldest first. */
    List<Point> released(UUID tenantId, UUID patientId, Collection<String> loincCodes, Instant from, int limit);
}
