package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.FieldCipher.Aad;
import com.nabd.hms.common.OperatorVerification;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.auth.api.SecondSignOff;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabPdf;
import com.nabd.hms.pharmacy.api.StockCommands.AdjustedBatch;
import com.nabd.hms.pharmacy.api.StockCommands.BatchAdjustment;
import com.nabd.hms.pharmacy.dto.RegisterDtos;
import com.nabd.hms.shared.UuidV7;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.temporal.ChronoUnit;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    /** PHL-024: the types that carry a mandatory running balance and a witness on every row (NDPS, SFDA, MOHAP/DHA, MOPH); the table CHECK says the same. */
    static final Set<String> WITNESS_TYPES = Set.of("IN_NDPS", "SA_CONTROLLED", "AE_CD", "QA_CD");
    /** The permission a witness holds (the same as the stock-take and write-off second signer). */
    static final String WITNESS_PERMISSION = StockTakeService.APPROVE;
    /** shortcut: market layouts are templates (column set + title), not checked against the regulator's own forms, confirm with a local pharmacist before an inspection. */
    static final Map<String, String> TEMPLATE_TITLES = Map.of("IN_NDPS", "NDPS register (India)", "SA_CONTROLLED", "SFDA controlled-drug register",
            "AE_CD", "MOHAP/DHA controlled-drug register (UAE)", "QA_CD", "MOPH controlled-drug register (Qatar)");
    static final List<String> TEMPLATE_COLUMNS = List.of("Sl No", "Date", "Drug", "Batch no", "Entry kind", "Qty", "Qty change", "Balance", "Witness", "Recorded by",
            "Reason / loss report", "Patient name", "Patient address", "Prescriber name", "Prescriber reg no", "Corrects sl no");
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
    private final SecondSignOff signOff;
    private final DispenseHints hints;
    private final int exportCap;
    private final OperatorVerification verification;

    ControlledRegisterService(ControlledRegisterRepository repo, FieldCipher cipher, ClinicClock clock, TenantContext tenant, EventPublisher events,
                              AuditService audit, ActorDirectory actors, SecondSignOff signOff, DispenseHints hints, OperatorVerification verification,
                              @org.springframework.beans.factory.annotation.Value("${app.pharmacy.register-export-cap:" + DEFAULT_EXPORT_CAP + "}") int exportCap) {
        this.exportCap = exportCap;
        this.verification = verification;
        this.repo = repo;
        this.cipher = cipher;
        this.clock = clock;
        this.tenant = tenant;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
        this.signOff = signOff;
        this.hints = hints;
    }

    /**
     * One entry per stock leg of the invoice that has none yet (Schedule H1 and the witness registers); joins the caller's dispense transaction. Safe to call twice for an invoice.
     * PHL-024: a leg of a witness register needs the witness the dispense carries (confirmed here with their PIN); a sale with none (counter sale, bill sync) is refused with
     * 422 witness-required, so no movement of such a drug ever leaves the register behind the stock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordIssues(UUID invoiceId, UUID actorId) {
        UUID t = tenant.current();
        List<ControlledRegisterRepository.Pending> pending = new ArrayList<>(repo.pendingH1(t, invoiceId));
        pending.addAll(repo.pendingShortfallH1(t, invoiceId)); // PHL-022: dispense-anyway units have no stock movement but are still dispensed
        Instant soldAt = OfflineGateRelax.soldAt(); // PHL-038: a bill made offline is entered at sync time with its own sale time, flagged late
        UUID witnessId = null;
        for (ControlledRegisterRepository.Pending p : pending) {
            String type = repo.registerTypeOf(t, p.itemId()).filter(TYPES::contains).orElse(null);
            if (type == null) {
                continue;
            }
            if (WITNESS_TYPES.contains(type) && witnessId == null) {
                DispenseHints.Witness w = hints.witness();
                witnessId = confirmWitness(actorId, w == null ? null : w.staffId(), w == null ? null : w.pin());
            }
            String[] patient = repo.patient(t, p.patientId()).orElse(new String[]{null, null});
            String name = patient[0] != null ? patient[0] : p.paperCustomer();
            UUID id = UuidV7.next();
            boolean witnessed = WITNESS_TYPES.contains(type);
            append(t, id, type, "issue", p.itemId(), p.batchId(), p.qty(), witnessed && p.balance() != null ? p.balance() + p.qty() : p.balance(), p.movementId(), invoiceId, name, patient[1],
                    p.prescriberName(), p.prescriberRegNo(), p.rxRef(), actorId, null, null, null, soldAt, witnessed ? witnessId : null, -p.qty(), null);
        }
    }

    /**
     * PHL-027: a controlled item received on a goods receipt gets a 'receipt' row. Joins the posting transaction; no-op for an uncontrolled item.
     * PHL-024: a NDPS/SFDA/MOHAP/MOPH item also needs the witness, and its running balance is the register's previous balance of the batch + qty (a batch new to the register opens at 0, so earlier stock shows as a mismatch).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordReceipt(UUID itemId, UUID batchId, int qty, int balanceAfter, UUID actorId, UUID witnessId) {
        UUID t = tenant.current();
        repo.registerTypeOf(t, itemId).filter(TYPES::contains).ifPresent(type ->
                append(t, UuidV7.next(), type, "receipt", itemId, batchId, qty, WITNESS_TYPES.contains(type) ? 0 : balanceAfter, null, null, null, null, null, null, null, actorId, null, null, null, null,
                        witnessId, qty, "Goods receipt"));
    }

    /** PHL-024: whether an item sits in a register that needs a witness on every movement. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean needsWitness(UUID itemId) {
        return repo.registerTypeOf(tenant.current(), itemId).filter(WITNESS_TYPES::contains).isPresent();
    }

    /**
     * PHL-024: the stock layer moved batches (adjustment, write-off, return to supplier); each one of a witness register gets a row with the
     * signed delta. The witness (the stock layer's approver) is mandatory there and must not be the person who made the movement.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordMovements(String kind, List<BatchAdjustment> adjustments, List<AdjustedBatch> moved, UUID witnessId, UUID actorId) {
        UUID t = tenant.current();
        for (int i = 0; i < moved.size(); i++) {
            AdjustedBatch m = moved.get(i);
            String type = repo.registerTypeOf(t, m.itemId()).filter(WITNESS_TYPES::contains).orElse(null);
            if (type == null) {
                continue;
            }
            String reason = adjustments.get(i).reason();
            append(t, UuidV7.next(), type, kind, m.itemId(), m.batchId(), Math.abs(m.delta()), m.qtyBefore(), null, null, null, null, null, null, null, actorId, null, null,
                    null, null, witnessId, m.delta(), reason == null ? null : reason.substring(0, Math.min(reason.length(), 500)));
        }
    }

    /** PHL-024: the second signer of a witness-register movement: another staff member holding pharmacy:adjust_approve, confirming with their own PIN. Returns the witness. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID confirmWitness(UUID makerId, UUID witnessId, String pin) {
        if (witnessId == null || pin == null || pin.isBlank() || witnessId.equals(makerId)) {
            throw witnessRequired(witnessId != null && witnessId.equals(makerId) ? "The witness must be a different person from the one making the entry."
                    : "A controlled drug register entry needs a second staff member with approval rights, confirming with their PIN.");
        }
        SecondSignOff.Confirmation c = signOff.confirm(witnessId, pin, WITNESS_PERMISSION);
        return switch (c.outcome()) {
            case CONFIRMED -> c.signer().staffId();
            case NOT_PERMITTED -> throw witnessRequired("That staff member cannot witness a controlled drug register entry.");
            case WRONG_PIN -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "witness-pin-invalid", "Witness PIN not accepted",
                    "The witness's PIN was not accepted. Nothing was changed.");
        };
    }

    private static ApiException witnessRequired(String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "witness-required", "Witness required", detail);
    }

    /** A voided invoice never reached the patient: each of its issue rows gets a 'void' row that refers to it. Joins the void transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordVoids(UUID invoiceId, UUID actorId, String reason) {
        UUID t = tenant.current();
        for (ControlledRegisterRepository.Stored o : repo.unvoidedIssues(t, invoiceId)) {
            append(t, UuidV7.next(), o.registerType(), "void", o.itemId(), o.batchId(), o.qty(), o.runningBalance(), null, invoiceId,
                    dec(t, o.id(), "patient_name", o.nameEnc()), dec(t, o.id(), "patient_address", o.addressEnc()), o.prescriberName(), o.prescriberRegNo(),
                    o.rxRef(), actorId, o.id(), null, reason, null, null, null, null);
        }
    }

    /**
     * One row. Taking the seq first locks the register's counter until the transaction ends, so the previous balance and the previous hash read next are the true
     * ones under concurrency. A witness register (PHL-024) needs the witness (not the entrant) and gets running_balance = the batch's previous balance in the register +
     * qtyDelta (a movement; {@code balance} is then the stock's opening balance for a batch not yet in the register) or the latest balance carried forward (a correction).
     * The register's balance is never set from the stock: a difference from the on-hand is the nightly reconciliation's to flag.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    private void append(UUID t, UUID id, String type, String kind, UUID itemId, UUID batchId, int qty, Integer balance, UUID movementId, UUID invoiceId,
                        String patientName, String patientAddress, String prescriberName, String prescriberRegNo, String rxRef, UUID actorId,
                        UUID corrects, String correctionField, String correctionReason, Instant occurredAt,
                        UUID witnessId, Integer qtyDelta, String movementReason) {
        if (!"void".equals(kind) && !"correction".equals(kind)) { // PLG-LIVE: no new controlled-drug movement on a self-asserted licence; undoing or fixing an existing entry is never blocked
            // IN4-O10: an offline H1 bill is already handed over when it syncs, so an unverified licence is recorded for operator review (sync conflict) instead of dropping the sale with 403.
            if (!verification.isVerified(OperatorVerification.Need.CONTROLLED_DRUGS) && !("issue".equals(kind) && OfflineGateRelax.collectUnverifiedLicence())) {
                verification.require(OperatorVerification.Need.CONTROLLED_DRUGS);
            }
        }
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        LocalDate day = clock.clinicDate(t, now);
        long seq = repo.nextSeq(t, type);
        Integer bal = balance;
        if (WITNESS_TYPES.contains(type)) {
            if (witnessId == null || witnessId.equals(actorId)) {
                throw witnessRequired("A controlled drug register entry needs a witness who is not the person making it.");
            }
            if (batchId != null) {
                Optional<Integer> last = repo.lastBalance(t, type, itemId, batchId);
                bal = qtyDelta != null ? last.orElse(balance == null ? 0 : balance) + qtyDelta : last.orElse(balance);
                if (bal != null && bal < 0) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "register-balance-negative", "Register balance would go negative",
                            "This movement would take the register balance below zero. Nothing was changed.");
                }
            }
        }
        String prev = repo.lastHash(t, type).orElse("");
        String hash = hash(prev, t, type, seq, kind, itemId, batchId, qty, qtyDelta, bal, witnessId, actorId, now, day, corrects);
        repo.insert(id, t, type, seq, kind, itemId, batchId, qty, bal, movementId, invoiceId, enc(t, id, "patient_name", patientName),
                enc(t, id, "patient_address", patientAddress), prescriberName, prescriberRegNo, rxRef, actorId, now, day, corrects, correctionField,
                correctionReason, day.plusYears(RETAIN_YEARS), occurredAt, occurredAt != null, witnessId, qtyDelta, movementReason, prev, hash);
        events.publish(t, DomainEventType.PHARMACY_REGISTER_ENTRY_RECORDED, id, Map.of("registerType", type, "entryId", id));
    }

    /** SHA-256 over the row's ledger fields and the previous row's hash; no patient data goes in. */
    static String hash(String prev, UUID t, String type, long seq, String kind, UUID itemId, UUID batchId, int qty, Integer delta, Integer balance, UUID witness,
                       UUID by, Instant at, LocalDate day, UUID corrects) {
        String canon = String.join("|", prev, t.toString(), type, Long.toString(seq), kind, String.valueOf(itemId), String.valueOf(batchId), Integer.toString(qty),
                String.valueOf(delta), String.valueOf(balance), String.valueOf(witness), String.valueOf(by), at.toString(), day.toString(), String.valueOf(corrects));
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canon.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
        boolean template = WITNESS_TYPES.contains(type);
        Map<UUID, String> names = new HashMap<>();
        List<List<String>> table = new ArrayList<>();
        long after = 0;
        while (true) {
            List<ControlledRegisterRepository.Row> rows = repo.page(t, type, f, u, after, EXPORT_PAGE);
            for (ControlledRegisterRepository.Row r : rows) {
                RegisterDtos.Entry e = open(t, r);
                if (template) {
                    table.add(List.of(Long.toString(e.seq()), e.entryDate().toString(), nz(e.itemName()), nz(e.batchNo()), e.entryKind(), Integer.toString(e.qty()),
                            e.qtyDelta() == null ? "" : e.qtyDelta().toString(), e.runningBalance() == null ? "" : e.runningBalance().toString(), actorName(t, names, e.witnessStaffId()),
                            actorName(t, names, e.recordedBy()), nz(e.movementReason()), nz(e.patientName()), nz(e.patientAddress()), nz(e.prescriberName()),
                            nz(e.prescriberRegNo()), e.correctsSeq() == null ? "" : e.correctsSeq().toString()));
                    continue;
                }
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
            StringBuilder s = new StringBuilder(String.join(",", template ? TEMPLATE_COLUMNS : COLUMNS)).append("\r\n");
            for (List<String> row : table) {
                s.append(row.stream().map(ControlledRegisterService::csv).collect(Collectors.joining(","))).append("\r\n");
            }
            return new RegisterDtos.Export(base + ".csv", "text/csv; charset=utf-8", s.toString().getBytes(StandardCharsets.UTF_8));
        }
        List<String> lines = new ArrayList<>();
        lines.add(template ? TEMPLATE_TITLES.get(type) + "  " + f + " to " + u + "  (template layout, not yet checked against the regulator's own form)"
                : "Schedule " + type + " register  " + f + " to " + u);
        lines.add(String.join(" | ", template ? TEMPLATE_COLUMNS : COLUMNS));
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
        UUID witness = null;
        if (WITNESS_TYPES.contains(type)) {
            if ("qty".equals(req.field())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-correction", "Invalid correction",
                        "The quantity of this register is changed with a witnessed stock adjustment, not by correcting a row.");
            }
            witness = confirmWitness(actorId, req.witnessStaffId(), req.witnessPin());
        }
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
                o.id(), req.field(), req.reason().strip(), null, witness, null, null);
        ActorDirectory.Actor a = actors.findActor(t, actorId).orElseThrow(() -> ApiException.notFound("Staff not found."));
        audit.record(t, "staff", actorId, a.name(), a.role(), ip, "pharmacy.register_corrected", "controlled_register_entry", id, null,
                witness == null ? Map.of("registerType", type, "correctsEntryId", o.id(), "field", req.field())
                        : Map.of("registerType", type, "correctsEntryId", o.id(), "field", req.field(), "witnessStaffId", witness));
        return repo.one(t, type, id).map(r -> open(t, r)).orElseThrow();
    }

    /** PHL-024: register balance against batch on-hand per batch of one register; a flagged batch carries its open flag id. */
    @Transactional(readOnly = true)
    public List<RegisterDtos.Balance> balances(String type) {
        checkType(type);
        return repo.balances(tenant.current(), type).stream()
                .map(b -> new RegisterDtos.Balance(b.itemId(), b.itemName(), b.batchId(), b.batchNo(), b.registerBalance(), b.onHand(), b.registerBalance() == b.onHand(), b.flagId()))
                .toList();
    }

    /**
     * PHL-024: nightly. Every batch of a witness register whose register balance differs from its on-hand gets one open flag (not a second while one is open) and one
     * pharmacy.register.balance_mismatch event. Nothing is adjusted: the difference stays visible until a person finds the cause and resolves the flag. A broken hash chain is audited.
     * Joins the caller's transaction (TenantScope). Returns the flags raised.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int reconcile() {
        UUID t = tenant.current();
        int raised = 0;
        for (String type : new java.util.TreeSet<>(WITNESS_TYPES)) {
            for (ControlledRegisterRepository.Balance b : repo.balances(t, type)) {
                UUID flagId = UuidV7.next();
                if (b.registerBalance() != b.onHand() && repo.openFlag(flagId, t, type, b.itemId(), b.batchId(), b.registerBalance(), b.onHand(), clock.now())) {
                    events.publish(t, DomainEventType.PHARMACY_REGISTER_BALANCE_MISMATCH, flagId, Map.of("registerType", type, "itemId", b.itemId()));
                    audit.record(t, "system", null, "register reconciliation job", "System", null, "pharmacy.register_balance_mismatch", "controlled_register", flagId, null,
                            Map.of("registerType", type, "itemId", b.itemId(), "batchId", b.batchId(), "registerBalance", b.registerBalance(), "onHand", b.onHand()));
                    raised++;
                }
            }
            RegisterDtos.ChainCheck c = verifyChain(t, type);
            if (!c.intact()) {
                audit.record(t, "system", null, "register reconciliation job", "System", null, "pharmacy.register_chain_broken", "controlled_register", null, null,
                        Map.of("registerType", type, "brokenAtSeq", c.brokenAtSeq()));
            }
        }
        return raised;
    }

    /** Closes a mismatch flag with a note, once the register and the batch agree again; never changes either balance. */
    @Transactional
    public void resolveFlag(String type, UUID flagId, RegisterDtos.FlagResolution req, UUID actorId, String ip) {
        UUID t = tenant.current();
        checkType(type);
        int[] now = repo.lockOpenFlag(t, type, flagId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "No open mismatch flag found."));
        if (now[0] != now[1]) {
            throw new ApiException(HttpStatus.CONFLICT, "register-still-mismatched", "Register still differs from stock",
                    "The register balance still differs from the batch on hand. Record the missing movement with a witness first; the flag is not closed by editing figures.");
        }
        repo.resolveFlag(t, flagId, actorId, req.note().strip(), clock.now());
        ActorDirectory.Actor a = actors.findActor(t, actorId).orElseThrow(() -> ApiException.notFound("Staff not found."));
        audit.record(t, "staff", actorId, a.name(), a.role(), ip, "pharmacy.register_flag_resolved", "controlled_register", flagId, null, Map.of("registerType", type));
    }

    @Transactional(readOnly = true)
    public RegisterDtos.ChainCheck verifyChain(String type) {
        checkType(type);
        return verifyChain(tenant.current(), type);
    }

    /** Recomputes every hashed row of the register from its ledger fields and the previous hash; the first row that differs is where it was altered. */
    @Transactional(propagation = Propagation.MANDATORY)
    private RegisterDtos.ChainCheck verifyChain(UUID t, String type) {
        List<ControlledRegisterRepository.Link> links = repo.chain(t, type);
        String prev = links.isEmpty() ? "" : links.get(0).prevHash(); // the first kept row anchors the chain: the retention purge removes the oldest rows
        for (ControlledRegisterRepository.Link l : links) {
            String want = hash(prev, t, type, l.seq(), l.entryKind(), l.itemId(), l.batchId(), l.qty(), l.qtyDelta(), l.runningBalance(), l.witnessId(), l.recordedBy(),
                    l.recordedAt(), l.entryDate(), l.correctsId());
            if (!prev.equals(l.prevHash()) || !want.equals(l.rowHash())) {
                return new RegisterDtos.ChainCheck(false, links.size(), l.seq());
            }
            prev = l.rowHash();
        }
        return new RegisterDtos.ChainCheck(true, links.size(), null);
    }

    private String actorName(UUID t, Map<UUID, String> cache, UUID id) {
        return id == null ? "" : cache.computeIfAbsent(id, k -> actors.findActor(t, k).map(ActorDirectory.Actor::name).orElse(""));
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
        String c = !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 && !s.matches("-\\d+") ? "'" + s : s; // a signed integer (qty change) is a number, not a formula
        return "\"" + c.replace("\"", "\"\"") + "\"";
    }
}
