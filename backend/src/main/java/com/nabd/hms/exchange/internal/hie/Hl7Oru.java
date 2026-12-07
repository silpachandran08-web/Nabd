package com.nabd.hms.exchange.internal.hie;

import com.nabd.hms.exchange.api.ClinicalFhir.LabResult;
import com.nabd.hms.exchange.api.ConsultFhir.Patient;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-051: HL7 v2.5.1 ORU^R01 for one released (or corrected) lab report: MSH, PID, ORC, OBR, one OBX per result (+ NTE for a comment).
 * Pure: the caller loads the rows. Times are UTC. Delimiters in free text are escaped. A corrected report (amended) is the same message type with
 * OBR-25 and OBX-11 = C, a new MSH-10 and the same placer/filler numbers, so the receiver replaces the earlier result.
 * The HIE's own profile (field lengths, extra segments) is applied when a connection is onboarded; this is the core message every profile starts from.
 */
public final class Hl7Oru {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final Set<String> FLAGS = Set.of("N", "H", "L", "HH", "LL", "A");

    private Hl7Oru() {
    }

    /** @param sendingFacility MSH-4 (the HIE-assigned code of the clinic); @param receiver MSH-5/MSH-6 (the exchange); @param amended true for version 2 and up */
    public record Input(String sendingFacility, String receiver, String controlId, Instant sentAt, Patient patient, UUID reportId, String reportTitle,
                        Instant reportedAt, boolean amended, List<LabResult> results) {
    }

    public static String build(Input in) {
        String status = in.amended() ? "C" : "F";
        StringBuilder m = new StringBuilder();
        seg(m, "MSH", "^~\\&", "NABD", esc(in.sendingFacility()), esc(in.receiver()), esc(in.receiver()), TS.format(in.sentAt()), "", "ORU^R01^ORU_R01",
                esc(in.controlId()), "P", "2.5.1");
        Patient p = in.patient();
        String name = p.name() == null ? "" : p.name().strip();
        int cut = name.lastIndexOf(' ');
        String family = cut < 0 ? name : name.substring(cut + 1);
        String given = cut < 0 ? "" : name.substring(0, cut);
        seg(m, "PID", "1", "", esc(p.mrn()) + "^^^NABD^MR", "", esc(family) + "^" + esc(given), "", p.dob() == null ? "" : DAY.format(p.dob()), sex(p.gender()));
        String id = in.reportId().toString();
        seg(m, "ORC", "RE", id, id, "", "CM");
        String reported = in.reportedAt() == null ? "" : TS.format(in.reportedAt());
        String[] obr = blank(25);
        obr[0] = "1";
        obr[1] = id;
        obr[2] = id;
        obr[3] = "LAB^" + esc(in.reportTitle()) + "^L";
        obr[6] = reported;
        obr[21] = reported;
        obr[24] = status;
        seg(m, "OBR", obr);
        int n = 0;
        for (LabResult r : in.results()) {
            n++;
            boolean numeric = r.valueNumeric() != null;
            String[] obx = blank(14);
            obx[0] = String.valueOf(n);
            obx[1] = numeric ? "NM" : "ST";
            obx[2] = r.loinc() == null || r.loinc().isBlank() ? esc(r.id().toString()) + "^" + esc(r.testName()) + "^L" : esc(r.loinc().strip()) + "^" + esc(r.testName()) + "^LN";
            obx[4] = numeric ? r.valueNumeric().stripTrailingZeros().toPlainString() : esc(r.valueText());
            obx[5] = esc(r.unit());
            obx[7] = "C".equals(r.flag()) ? "AA" : r.flag() != null && FLAGS.contains(r.flag()) ? r.flag() : "";
            obx[10] = "C".equals(status) || "amended".equals(r.status()) ? "C" : "F";
            obx[13] = r.effectiveAt() == null ? "" : TS.format(r.effectiveAt());
            seg(m, "OBX", obx);
            if (r.comment() != null && !r.comment().isBlank()) seg(m, "NTE", "1", "L", esc(r.comment()));
        }
        return m.toString();
    }

    /** What the receiver answered: AA/CA = accepted for this message, AE/AR/CE/CR (or no MSA, or another control id) = not. */
    public record Ack(boolean accepted, String error) {
    }

    public static Ack parseAck(String ack, String controlId) {
        if (ack == null || ack.isBlank()) return new Ack(false, "empty-ack");
        for (String line : ack.split("[\r\n]+")) {
            if (!line.startsWith("MSA|")) continue;
            String[] f = line.split("\\|", -1);
            String code = f.length > 1 ? f[1] : "";
            if (f.length < 3 || !controlId.equals(f[2])) return new Ack(false, "ack-control-id-mismatch");
            return Set.of("AA", "CA").contains(code) ? new Ack(true, null) : new Ack(false, "ack-" + code.toLowerCase(java.util.Locale.ROOT));
        }
        return new Ack(false, "ack-without-msa");
    }

    private static void seg(StringBuilder b, String id, String... fields) {
        b.append(id);
        for (String f : fields) b.append('|').append(f);
        b.append('\r');
    }

    private static String[] blank(int n) {
        String[] f = new String[n];
        java.util.Arrays.fill(f, "");
        return f;
    }

    private static String sex(String gender) {
        if (gender == null) return "U";
        return switch (gender.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "male", "m" -> "M";
            case "female", "f" -> "F";
            case "other", "o" -> "O";
            default -> "U";
        };
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\E\\").replace("|", "\\F\\").replace("^", "\\S\\").replace("&", "\\T\\").replace("~", "\\R\\")
                .replace("\r\n", "\\.br\\").replace("\n", "\\.br\\").replace("\r", "\\.br\\");
    }
}
