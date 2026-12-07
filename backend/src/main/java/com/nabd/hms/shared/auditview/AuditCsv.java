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

    private static final java.util.regex.Pattern ROW_PATIENT = java.util.regex.Pattern.compile(",([0-9a-f]{8}-[0-9a-f-]{27}),[^,\"\r\n]*,[^,\"\r\n]*$", java.util.regex.Pattern.MULTILINE);

    /** PLT-039: the distinct patient_id values of a rendered export (ids only, never the other columns). */
    static java.util.Set<java.util.UUID> patientIds(String csv) {
        java.util.Set<java.util.UUID> out = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = ROW_PATIENT.matcher(csv.replace("\r", ""));
        while (m.find()) {
            out.add(java.util.UUID.fromString(m.group(1)));
        }
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
