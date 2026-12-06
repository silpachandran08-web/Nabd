package com.nabd.hms.shared.integration;

import java.time.LocalDate;
import java.util.Map;

/** ACC-054: this cell's read of the Patient Access Edge demand rollup. The only implementation talks HTTP; tests use a fake. */
public interface EdgeDemandLink {

    /** The rollup ({from, to, rows:[{area, specialty, searches, unmatched, listedClinics}]}), or null when the Edge cannot be reached. */
    Map<String, Object> demand(LocalDate from, LocalDate to);
}
