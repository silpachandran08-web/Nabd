package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.FieldCipher.Aad;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabPdf;
import com.nabd.hms.pharmacy.dto.RegisterDtos;
import com.nabd.hms.shared.UuidV7;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PHL-022: the controlled-drug registers. Only IN_H1 is written by the dispense paths today (the other types exist in the schema for
 * the later register stories). A row is written in the dispense transaction, so a rolled-back dispense leaves no entry; nothing here
 * blocks a sale: with no licensed pharmacist on duty the PHL-023 warning is raised and the entry is written all the same (CEO-27).
 * A correction is a new row pointing at the corrected one; the table's triggers refuse UPDATE and DELETE.
 */
@Service
public class ControlledRegisterService {

    static final String TABLE = "controlled_register_entries";
    static final Set<String> TYPES = Set.of("IN_H1", "IN_X", "IN_NDPS", "SA_CONTROLLED", "SA_SEMI_CONTROLLED", "AE_CD", "AE_SCD", "QA_CD");
    static final Set<String> CORRECTABLE = Set.of("patient_name", "patient_address", "prescriber_name", "prescriber_reg_no", "rx_ref", "qty");
    static final int RETAIN_YEARS = 3;
    private static final int EXPORT_PAGE = 1000;
    static final int DEFAULT_EXPORT_CAP = 50_000;
    /** Column order of the Schedule H1 register (Drugs Rules, 65(9)), then the entry's own reference columns. */
    static final List<String> COLUMNS = List.of("Sl No", "Date", "Patient name", "Patient address", "Prescriber name", "Prescriber reg no", "Drug",
            "Batch no", "Qty", "Entry kind", "Corrects sl no");

    private final ControlledRegisterRepository repo;
    private final FieldCipher cipher;
    private final ClinicClock clock;
    private final TenantContext tenant;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final int exportCap;

    ControlledRegisterService(ControlledRegisterRepository repo, FieldCipher cipher, ClinicClock clock, TenantContext tenant, EventPublisher events,
                              AuditService audit, ActorDirectory actors,
                              @org.springframework.beans.factory.annotation.Value("${app.pharmacy.register-export-cap:" + DEFAULT_EXPORT_CAP + "}") int exportCap) {
        this.exportCap = exportCap;
        this.repo = repo;
        this.cipher = cipher;
        this.clock = clock;
        this.tenant = tenant;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
    }

    /** One IN_H1 entry per stock leg of the invoice that has none yet; joins the caller's dispense transaction. Safe to call twice for an invoice. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordIssues(UUID invoiceId, UUID actorId) {
        UUID t = tenant.current();
        List<ControlledRegisterRepository.Pending> pending = new ArrayList<>(repo.pendingH1(t, invoiceId));
        pending.addAll(repo.pendingShortfallH1(t, invoiceId)); // PHL-022: dispense-anyway units have no stock movement but are still dispensed
        Instant soldAt = OfflineGateRelax.soldAt(); // PHL-038: a bill made offline is entered at sync time with its own sale time, flagged late
        for (ControlledRegisterRepository.Pending p : pending) {
            String[] patient = repo.patient(t, p.patientId()).orElse(new String[]{null, null});
            String name = patient[0] != null ? patient[0] : p.paperCustomer();
            UUID id = UuidV7.next();
            append(t, id, "IN_H1", "issue", p.itemId(), p.batchId(), p.qty(), p.balance(), p.movementId(), invoiceId, name, patient[1],
                    p.prescriberName(), p.prescriberRegNo(), p.rxRef(), actorId, null, null, null, soldAt);
        }
    }

    /** PHL-027: a controlled item received on a goods receipt gets a 'receipt' row with the running balance after the stock change. Joins the posting transaction; no-op for an uncontrolled item. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordReceipt(UUID itemId, UUID batchId, int qty, int balanceAfter, UUID actorId) {
        UUID t = tenant.current();
        repo.registerTypeOf(t, itemId).filter(TYPES::contains).ifPresent(type ->
                append(t, UuidV7.next(), type, "receipt", itemId, batchId, qty, balanceAfter, null, null, null, null, null, null, null, actorId, null, null, null, null));
    }

    /** A voided invoice never reached the patient: each of its issue rows gets a 'void' row that refers to it. Joins the void transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordVoids(UUID invoiceId, UUID actorId, String reason) {
        UUID t = tenant.current();
        for (ControlledRegisterRepository.Stored o : repo.unvoidedIssues(t, invoiceId)) {
            append(t, UuidV7.next(), o.registerType(), "void", o.itemId(), o.batchId(), o.qty(), o.runningBalance(), null, invoiceId,
                    dec(t, o.id(), "patient_name", o.nameEnc()), dec(t, o.id(), "patient_address", o.addressEnc()), o.prescriberName(), o.prescriberRegNo(),
                    o.rxRef(), actorId, o.id(), null, reason, null);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    private void append(UUID t, UUID id, String type, String kind, UUID itemId, UUID batchId, int qty, Integer balance, UUID movementId, UUID invoiceId,
                        String patientName, String patientAddress, String prescriberName, String prescriberRegNo, String rxRef, UUID actorId,
                        UUID corrects, String correctionField, String correctionReason, Instant occurredAt) {
        Instant now = clock.now();
        LocalDate day = clock.clinicDate(t, now);
        long seq = repo.nextSeq(t, type);
        repo.insert(id, t, type, seq, kind, itemId, batchId, qty, balance, movementId, invoiceId, enc(t, id, "patient_name", patientName),
                enc(t, id, "patient_address", patientAddress), prescriberName, prescriberRegNo, rxRef, actorId, now, day, corrects, correctionField,
                correctionReason, day.plusYears(RETAIN_YEARS), occurredAt, occurredAt != null);
        events.publish(t, DomainEventType.PHARMACY_REGISTER_ENTRY_RECORDED, id, Map.of("registerType", type, "entryId", id));
    }

    /** PHL-022-D3: the read is audited (who, which register, the range, how many rows; never the patient data), so the transaction is not read-only. */
    @Transactional
    public RegisterDtos.Page list(String type, LocalDate from, LocalDate to, String cursor, int limit, UUID actorId, String ip) {
        UUID t = tenant.current();
        checkType(type);
        long after = cursor == null || cursor.isBlank() ? 0 : decodeCursor(cursor);
        List<ControlledRegisterRepository.Row> rows = repo.page(t, type, orDefault(from, to, true), orDefault(from, to, false), after, limit + 1);
        boolean more = rows.size() > limit;
        List<ControlledRegisterRepository.Row> shown = more ? rows.subList(0, limit) : rows;
        auditAccess(t, actorId, ip, "pharmacy.register_read", type, orDefault(from, to, true), orDefault(from, to, false), shown.size(), null);
        return new RegisterDtos.Page(shown.stream().map(r -> open(t, r)).toList(),
                more ? Base64.getUrlEncoder().withoutPadding().encodeToString(Long.toString(shown.get(limit - 1).seq()).getBytes(StandardCharsets.UTF_8)) : null);
    }

    /** The whole range in statutory order, as a CSV or a text PDF. 3 years of entries is a few tens of thousands of rows, read 1000 at a time. */
    @Transactional
    public RegisterDtos.Export export(String type, LocalDate from, LocalDate to, String format, UUID actorId, String ip) {
        UUID t = tenant.current();
        checkType(type);
        if (!"pdf".equals(format) && !"csv".equals(format)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-format", "Invalid format", "format must be pdf or csv.");
        }
        LocalDate f = orDefault(from, to, true);
        LocalDate u = orDefault(from, to, false);
        if (repo.count(t, type, f, u) > exportCap) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "EXPORT_TOO_LARGE", "Too many rows", "This range has more than " + exportCap + " entries. Export a shorter range.");
        }
        List<List<String>> table = new ArrayList<>();
        long after = 0;
        while (true) {
            List<ControlledRegisterRepository.Row> rows = repo.page(t, type, f, u, after, EXPORT_PAGE);
            for (ControlledRegisterRepository.Row r : rows) {
                RegisterDtos.Entry e = open(t, r);
                table.add(List.of(Long.toString(e.seq()), e.entryDate() + (e.recordedLate() ? " (recorded late (offline), sale time " + e.occurredAt() + ")" : ""), nz(e.patientName()), nz(e.patientAddress()), nz(e.prescriberName()),
                        nz(e.prescriberRegNo()), nz(e.itemName()), nz(e.batchNo()), Integer.toString(e.qty()), e.entryKind(),
                        e.correctsSeq() == null ? "" : e.correctsSeq().toString()));
            }
            if (rows.size() < EXPORT_PAGE) {
                break;
            }
            after = rows.get(rows.size() - 1).seq();
        }
        auditAccess(t, actorId, ip, "pharmacy.register_exported", type, f, u, table.size(), format);
        String base = type + "-register-" + f + "-" + u;
        if ("csv".equals(format)) {
            StringBuilder s = new StringBuilder(String.join(",", COLUMNS)).append("\r\n");
            for (List<String> row : table) {
                s.append(row.stream().map(ControlledRegisterService::csv).collect(Collectors.joining(","))).append("\r\n");
            }
            return new RegisterDtos.Export(base + ".csv", "text/csv; charset=utf-8", s.toString().getBytes(StandardCharsets.UTF_8));
        }
        List<String> lines = new ArrayList<>();
        lines.add("Schedule " + type + " register  " + f + " to " + u);
        lines.add(String.join(" | ", COLUMNS));
        table.forEach(row -> lines.add(String.join(" | ", row)));
        // shortcut: LabPdf prints Latin-1 only (other scripts show as '?'), swap for the document renderer when one exists
        return new RegisterDtos.Export(base + ".pdf", "application/pdf", LabPdf.render(new LabPdf.Page(841.89f, 595.28f, 30f, 6.5f, 1f, 0f), lines, null));
    }

    /** A correction is a new row: the original's values with one field changed. 404 when the original is not in this register. */
    @Transactional
    public RegisterDtos.Entry correct(String type, RegisterDtos.CorrectionRequest req, UUID actorId, String ip) {
        UUID t = tenant.current();
        checkType(type);
        if (req.correctsEntryId() == null || !CORRECTABLE.contains(req.field())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-correction", "Invalid correction",
                    "correctsEntryId is required and field must be one of " + CORRECTABLE + ".");
        }
        ControlledRegisterRepository.Stored o = repo.find(t, type, req.correctsEntryId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The register entry to correct was not found."));
        ControlledRegisterRepository.Stored cur = repo.latestCorrection(t, type, o.id()).orElse(o); // PHL-022-D1: keep earlier corrections of the same entry
        String name = dec(t, cur.id(), "patient_name", cur.nameEnc());
        String address = dec(t, cur.id(), "patient_address", cur.addressEnc());
        String pName = cur.prescriberName();
        String pReg = cur.prescriberRegNo();
        String rx = cur.rxRef();
        int qty = cur.qty();
        String v = req.newValue().strip();
        switch (req.field()) {
            case "patient_name" -> name = v;
            case "patient_address" -> address = v;
            case "prescriber_name" -> pName = v;
            case "prescriber_reg_no" -> pReg = v;
            case "rx_ref" -> rx = v;
            default -> qty = parseQty(v);
        }
        UUID id = UuidV7.next();
        append(t, id, type, "correction", o.itemId(), o.batchId(), qty, cur.runningBalance(), null, null, name, address, pName, pReg, rx, actorId,
                o.id(), req.field(), req.reason().strip(), null);
        ActorDirectory.Actor a = actors.findActor(t, actorId).orElseThrow(() -> ApiException.notFound("Staff not found."));
        audit.record(t, "staff", actorId, a.name(), a.role(), ip, "pharmacy.register_corrected", "controlled_register_entry", id, null,
                Map.of("registerType", type, "correctsEntryId", o.id(), "field", req.field()));
        return repo.one(t, type, id).map(r -> open(t, r)).orElseThrow();
    }

    private void auditAccess(UUID t, UUID actorId, String ip, String action, String type, LocalDate from, LocalDate to, int rows, String format) {
        ActorDirectory.Actor a = actors.findActor(t, actorId).orElseThrow(() -> ApiException.notFound("Staff not found."));
        Map<String, Object> after = new java.util.LinkedHashMap<>();
        after.put("registerType", type);
        after.put("from", from.toString());
        after.put("to", to.toString());
        after.put("rows", rows);
        if (format != null) after.put("format", format);
        audit.record(t, "staff", actorId, a.name(), a.role(), ip, action, "controlled_register", null, null, after);
    }

    /**
     * PHL-022-D5: the retention job. Entries past retain_until are deleted for good with the purge flag the table's trigger asks for,
     * but only when no row that refers to them (a correction or void) is still inside its own retention. One audit row per register
     * type records how many went; nothing of the entries is kept in it. Joins the caller's transaction (TenantScope).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int purgeExpired() {
        UUID t = tenant.current();
        LocalDate today = clock.clinicDate(t);
        int total = 0;
        for (Map.Entry<String, Integer> e : repo.purgeExpired(t, today).entrySet()) {
            audit.record(t, "system", null, "register retention job", "System", null, "pharmacy.register_purged", "controlled_register", null, null,
                    Map.of("registerType", e.getKey(), "entries", e.getValue(), "retainedUntilBefore", today.toString()));
            total += e.getValue();
        }
        return total;
    }

    private RegisterDtos.Entry open(UUID t, ControlledRegisterRepository.Row r) {
        return r.toEntry(dec(t, r.id(), "patient_name", r.nameEnc()), dec(t, r.id(), "patient_address", r.addressEnc()));
    }

    private byte[] enc(UUID t, UUID id, String column, String plain) {
        return plain == null ? null : cipher.encrypt(plain.getBytes(StandardCharsets.UTF_8), Aad.of(t, TABLE, column, id));
    }

    private String dec(UUID t, UUID id, String column, byte[] blob) {
        return blob == null ? null : new String(cipher.decrypt(blob, Aad.of(t, TABLE, column, id)), StandardCharsets.UTF_8);
    }

    private static void checkType(String type) {
        if (!TYPES.contains(type)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "No such register.");
        }
    }

    private static int parseQty(String v) {
        try {
            int q = Integer.parseInt(v);
            if (q > 0) {
                return q;
            }
        } catch (NumberFormatException ignored) {
            // falls through to the 422 below
        }
        throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-correction", "Invalid correction", "A corrected qty must be a whole number above zero.");
    }

    private static long decodeCursor(String c) {
        try {
            return Long.parseLong(new String(Base64.getUrlDecoder().decode(c), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-cursor", "Invalid cursor", "The pagination cursor is malformed.");
        }
    }

    /** from/to default to the 30 days up to the other end (or up to today); from after to is 400. */
    private LocalDate orDefault(LocalDate from, LocalDate to, boolean wantFrom) {
        LocalDate end = to != null ? to : clock.clinicDate(tenant.current());
        LocalDate start = from != null ? from : end.minusDays(30);
        if (start.isAfter(end)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-range", "Invalid range", "from must not be after to.");
        }
        return wantFrom ? start : end;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** RFC 4180 quoting, and a leading quote on cells a spreadsheet would run as a formula. */
    private static String csv(String s) {
        String c = !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 ? "'" + s : s;
        return "\"" + c.replace("\"", "\"\"") + "\"";
    }
}
