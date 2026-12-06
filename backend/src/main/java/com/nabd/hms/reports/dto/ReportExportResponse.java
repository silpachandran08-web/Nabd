package com.nabd.hms.reports.dto;

import java.time.Instant;
import java.util.UUID;

/** ADM-047: the 202 answer to an export: the file is stored, not sent. downloadPath (an authenticated GET, bound to the requester) serves it until expiresAt. */
public record ReportExportResponse(UUID exportId, String reportId, String format, String fileName, String contentType, int rows,
                                   boolean masked, String status, String downloadPath, Instant expiresAt) {
}
