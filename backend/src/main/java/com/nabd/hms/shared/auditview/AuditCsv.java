package com.nabd.hms.shared.auditview;

import java.util.List;

/** PLT-040: CSV for the owner's audit export. A cell that a spreadsheet would read as a formula (= + - @, tab, CR) gets a leading apostrophe. */
final class AuditCsv {

    private AuditCsv() {
    }

    static String cell(String v) {
        if (v == null) {
            return "";
        }
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) {
            v = "'" + v;
        }
        return v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    static String render(List<AuditTrailRepository.Row> rows) {
        StringBuilder sb = new StringBuilder("time,kind,actor_id,actor_name,actor_role,action,resource_type,resource_id,patient_id,purpose,ip\r\n");
        for (AuditTrailRepository.Row r : rows) {
            String[] c = {r.at().toString(), r.kind(), str(r.actorId()), r.actorName(), r.actorRole(), r.action(), r.resourceType(),
                    str(r.resourceId()), str(r.patientId()), r.purpose(), r.ip()};
            for (int i = 0; i < c.length; i++) {
                sb.append(i == 0 ? "" : ",").append(cell(c[i]));
            }
            sb.append("\r\n");
        }
        return sb.toString();
    }

    /** PLT-039: the distinct patient_id values of the exported rows (ids only). */
    static List<java.util.UUID> patientIds(List<AuditTrailRepository.Row> rows) {
        return rows.stream().map(AuditTrailRepository.Row::patientId).filter(java.util.Objects::nonNull).distinct().toList();
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
