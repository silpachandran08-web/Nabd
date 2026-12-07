package com.nabd.hms.clinical;

import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.clinical.dto.DoseCalculationResponse;
import com.nabd.hms.clinical.dto.PrescriptionAllergySnapshotResponse;
import com.nabd.hms.clinical.dto.PrescriptionWarningResponse;
import com.nabd.hms.clinical.dto.FavouriteRxSetItemResponse;
import com.nabd.hms.clinical.dto.FavouriteRxSetRequest;
import com.nabd.hms.clinical.dto.FavouriteRxSetResponse;
import com.nabd.hms.clinical.dto.FavouriteRxSetUpdateRequest;
import com.nabd.hms.clinical.dto.PrescriptionItemRequest;
import com.nabd.hms.clinical.dto.PrescriptionItemResponse;
import com.nabd.hms.clinical.dto.RxHerbalLineResponse;
import com.nabd.hms.clinical.dto.PrescriptionResponse;
import com.nabd.hms.clinical.dto.TeleRxContextResponse;
import com.nabd.hms.clinical.dto.RxDecisionView;
import com.nabd.hms.clinical.dto.RxLineValidityResponse;
import com.nabd.hms.clinical.dto.RxValidityRulesResponse;
import com.nabd.hms.clinical.dto.RxReasonOption;
import com.nabd.hms.clinical.dto.RxWarningDecision;
import com.nabd.hms.clinical.dto.RxWarningResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.nabd.hms.clinical.AllergyModels.AllergyRow;
import static com.nabd.hms.clinical.AllergyModels.AssessmentRow;
import static com.nabd.hms.clinical.NoteModels.QueueEntryOwner;
import static com.nabd.hms.clinical.PrescriptionModels.FavouriteSetItemRow;
import static com.nabd.hms.clinical.PrescriptionModels.FavouriteSetRow;
import static com.nabd.hms.clinical.PrescriptionModels.PrescriptionItemRow;
import static com.nabd.hms.clinical.PrescriptionModels.PrescriptionRow;

/**
 * NB-109/105: free-text drug pad, no coded formulary (NB-010 doesn't exist). The allergy check is a
 * case-insensitive match of the drug name against the patient's own recorded allergy substances (plus a
 * short illustrative drug-class list for penicillin / sulfa / NSAID), not a real drug-interaction database.
 *
 * DOC-031/032 decision flow. Every safety warning on a line (allergy, pregnancy/lactation, controlled
 * substance) is returned as a structured warnings[] entry, recomputed on every read. A warning that
 * requiresDecision (a severe allergy match, a pregnancy/lactation caution, a controlled substance) must
 * carry a named reason from a fixed list before the prescription can be SIGNED. Saving a draft with an
 * unresolved warning is allowed so the doctor can see and decide; signing re-checks everything server-side
 * against the current allergies, so an allergy recorded after the draft was saved still blocks. A decision
 * records who and when, is audited when made, is kept on later saves while the same warning applies, and is
 * never silently cleared. Moderate and mild allergy matches stay advisory (NB-107).
 *
 * CLN-032: coded lines also get drug-drug interaction (ddi) and duplicate-therapy (duplicate) warnings from the licensed
 * knowledge base (RxInteractionChecker). They ride the same warnings[] and decision flow: contraindicated and major need
 * a recorded decision, moderate and minor are advisory. A decision on one of them is bound to its own `matched`.
 */
@Service
public class PrescriptionService {

    /** Role-matrix permission (module `clinical`, action `approve`) that lets someone other than the visit's doctor
     * record a warning decision or sign a prescription. */
    public static final String PERMISSION_CLINICAL_APPROVE = "clinical:approve";

    private static final String DOSE_RULE_SOURCE = "Weight-based mg/kg calculation v1 (clinician-supplied rate; no coded per-drug formulary)";

    private final PrescriptionRepository repo;
    private final AllergyRepository allergyRepo;
    private final VitalsRepository vitalsRepo;
    private final AuditService auditService;
    private final TenantContext tenantContext;

    private final ClinicClock clock;
    private final ObjectMapper objectMapper;
    private final SafetyDictionaryService dictionaries;
    private final ClinicalAuthority clinicalAuthority;
    private final EventPublisher eventPublisher;

    /** CLN-005: published on every successful sign (pharmacy worklist, comms, clinical-intelligence consume it). */
    public static final String SIGNED_EVENT = "clinical.prescription.signed.v1";

    private final ActorDirectory actors;
    private final DrugCoding coding;
    private final RxSafetyService safety;
    private final RxDocumentService rxDocuments;
    private final PrescriptionPrintRepository printRepo;
    private final RxValidityRules validity;
    private final RxInteractionChecker interactions;
    private final AlertTierService alertTiers;

    private final SensitivityLabeler labeler;
    private final PrescriptionRoutingService routing;
    private final AyushLines ayush;
    private final TeleRxHardStopRecorder hardStopRecorder;

    PrescriptionService(PrescriptionRepository repo, AllergyRepository allergyRepo, VitalsRepository vitalsRepo,
                         AuditService auditService, TenantContext tenantContext, ClinicClock clock, ObjectMapper objectMapper,
                         SafetyDictionaryService dictionaries, ClinicalAuthority clinicalAuthority, EventPublisher eventPublisher, ActorDirectory actors,
                         DrugCoding coding, RxSafetyService safety, RxDocumentService rxDocuments, PrescriptionPrintRepository printRepo,
                         RxValidityRules validity, RxInteractionChecker interactions, AlertTierService alertTiers, SensitivityLabeler labeler,
                         PrescriptionRoutingService routing, AyushLines ayush, TeleRxHardStopRecorder hardStopRecorder) {
        this.hardStopRecorder = hardStopRecorder;
        this.routing = routing;
        this.ayush = ayush;
        this.labeler = labeler;
        this.interactions = interactions;
        this.alertTiers = alertTiers;
        this.validity = validity;
        this.rxDocuments = rxDocuments;
        this.printRepo = printRepo;
        this.safety = safety;
        this.actors = actors;
        this.coding = coding;
        this.dictionaries = dictionaries;
        this.clinicalAuthority = clinicalAuthority;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.repo = repo;
        this.allergyRepo = allergyRepo;
        this.vitalsRepo = vitalsRepo;
        this.auditService = auditService;
        this.tenantContext = tenantContext;
    }

    /** NB-112: dose derives from the patient's latest recorded weight (NB-106); the "rule" is a named,
     * versioned formula rather than a per-drug database this app has no source for. */
    @Transactional
    public DoseCalculationResponse calculateDose(UUID tenantId, UUID patientId, BigDecimal mgPerKg) {
        tenantContext.set(tenantId);
        if (mgPerKg == null || mgPerKg.signum() <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Invalid dose rate",
                    "mgPerKg must be a positive number.");
        }
        LocalDate dob = vitalsRepo.findPatientDob(tenantId, patientId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Patient not found", "No such patient."));
        java.time.ZoneId zone = clock.zone(tenantId);
        LocalDate today = clock.today(zone);
        if (DoseWeightPolicy.isAdult(dob, today)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "adult-patient", "Adult patient",
                    "Weight-based mg/kg dosing is for patients under 18; use the drug reference for adult doses.");
        }
        VitalsRepository.WeightReading reading = vitalsRepo.findLatestWeight(tenantId, patientId)
                .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "no-weight-recorded", "No weight recorded",
                        "Record this patient's weight in vitals before calculating a weight-based dose."));
        BigDecimal weightKg = reading.weightKg();
        BigDecimal totalDoseMg = weightKg.multiply(mgPerKg).setScale(2, RoundingMode.HALF_UP);
        return new DoseCalculationResponse(weightKg, mgPerKg, totalDoseMg, DOSE_RULE_SOURCE, reading.recordedAt(),
                DoseWeightPolicy.isStale(reading.recordedAt(), dob, today, zone));
    }

    /** CLN-005: what the consult screen needs to show or hide Sign. reason is null when the caller may sign. */
    @Transactional
    public Map<String, Object> signingAuthority(UUID tenantId, UUID queueEntryId, UUID callerStaffId, boolean callerCanApprove) {
        tenantContext.set(tenantId);
        QueueEntryOwner owner = repo.findQueueEntryOwner(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        String reason = clinicalAuthority.refusal(tenantId, owner.doctorId(), callerStaffId, callerCanApprove);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("canSign", reason == null);
        out.put("reason", reason);
        return out;
    }

    @Transactional
    public PrescriptionResponse get(UUID tenantId, UUID queueEntryId) {
        tenantContext.set(tenantId);
        return toResponse(tenantId, repo.findByQueueEntry(tenantId, queueEntryId).orElseThrow(ApiException::notFound));
    }

    @Transactional
    public List<PrescriptionResponse> previousForPatient(UUID tenantId, UUID patientId) {
        tenantContext.set(tenantId);
        return repo.findSignedByPatient(tenantId, patientId).stream().map(p -> toResponse(tenantId, p)).toList();
    }

    public PrescriptionResponse upsert(UUID tenantId, UUID queueEntryId, UUID callerStaffId, boolean callerCanApprove,
                                        String ipAddress, List<PrescriptionItemRequest> items) {
        return upsert(tenantId, queueEntryId, callerStaffId, callerCanApprove, ipAddress, items, null);
    }

    @Transactional
    public PrescriptionResponse upsert(UUID tenantId, UUID queueEntryId, UUID callerStaffId, boolean callerCanApprove,
                                        String ipAddress, List<PrescriptionItemRequest> items, String teleModality) {
        tenantContext.set(tenantId);
        QueueEntryOwner owner = repo.findQueueEntryOwner(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        boolean mayDecide = mayDecide(owner, callerStaffId, callerCanApprove);

        // V1-004: serialise against sign() and against allergy-register writes for this patient. Lock order is
        // always register first, then the prescription row. Everything below runs inside the lock, so the
        // "already signed" check and the allergy snapshot can no longer go stale before the items are replaced.
        allergyRepo.lockRegister(tenantId, owner.patientId());
        UUID prescriptionId = repo.ensureDraft(tenantId, queueEntryId, owner.patientId(), owner.doctorId());
        PrescriptionRow current = repo.lockByQueueEntry(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        if ("signed".equals(current.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "prescription-signed", "Prescription already signed",
                    "This prescription is signed and can no longer be edited.");
        }
        labeler.label(tenantId, SensitivityLabeler.Resource.PRESCRIPTIONS, prescriptionId); // IDC-028: the visit department's floor
        if (teleModality != null && repo.teleFacts(tenantId, prescriptionId).map(PrescriptionRepository.TeleFacts::teleconsult).orElse(false)) {
            repo.setTeleContext(tenantId, prescriptionId, teleModality.toLowerCase(java.util.Locale.ROOT), null); // CLN-060: the doctor's declaration, draft only
        }

        List<AllergyRow> allergies = allergyRepo.findActiveByPatient(tenantId, owner.patientId());
        PrescriptionRepository.PatientProfile profile = repo.findPatientProfile(tenantId, owner.patientId()).orElse(null);
        SafetyDictionary dict = dictionaryFor(tenantId);
        LocalDate today = clock.today(tenantId);
        List<PrescriptionItemRow> existing = repo.findItems(tenantId, prescriptionId);
        ActorDirectory.Actor actor = actors.findActor(tenantId, callerStaffId).orElseThrow(ApiException::notFound);
        RxValidityRules.RuleSet rules = validity.effective(dict.region(), dict.version());

        // CLN-032: interaction and duplicate-therapy findings of every coded line against the lines above it and the
        // patient's active medicines (nothing when no knowledge base is active for the region).
        RxInteractionChecker.Result crossResult = interactions.check(tenantId, owner.patientId(), prescriptionId, items.stream()
                .map(i -> new RxInteractionChecker.Line(blankToNull(i.drugId()), lineName(i.drugName(), i.brandName()), i.sigPattern())).toList(),
                today, null);
        List<List<RxSafetyService.Finding>> cross = crossResult.findings();
        AlertTierService.Tiers tiers = alertTiers.forRegion(dict.region());
        List<DecisionMade> made = new ArrayList<>();
        List<PrescriptionItemRow> rows = new ArrayList<>();
        List<StoredDecision> kept = new ArrayList<>();
        int lineNo = 0;
        for (PrescriptionItemRequest asSent : items) {
            // CLN-057: an AYUSH line is validated against its kind and takes the remedy / formulation name as its drugName
            AyushLines.Resolved line = ayush.resolve(tenantId, asSent);
            boolean isAyush = AyushLines.isAyush(line.lineKind());
            PrescriptionItemRequest item = isAyush ? withName(asSent, line.drugName()) : asSent;
            List<StoredDecision> decisions = new ArrayList<>();
            // CLN-021: a drug master id must exist (404 DRUG_NOT_FOUND); its ingredients and classes join the text checks.
            String drugId = blankToNull(item.drugId());
            DrugCoding.Codes codes = drugId == null ? null : coding.resolve(drugId).codes();
            if (item.overrides() != null && item.overrides().stream()
                    .anyMatch(o -> RxInteractionRules.isInteractionKind(o.kind()) && blankToNull(o.matched()) == null)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-override-match", "Name the warning",
                        "A decision on an interaction or duplicate-therapy warning must name the warning it is for.");
            }
            List<RxSafetyService.Finding> findings = new ArrayList<>(safety.checkLine(item.drugName(), isAyush ? line.extraAllergyText() : item.brandName(), codes, allergies, profile, dict, today));
            findings.addAll(cross.get(lineNo++));
            if (isAyush) {
                findings.removeIf(f -> !RxSafetyChecks.KIND_ALLERGY.equals(f.kind())); // CLN-057: allopathic rules skipped, the allergy text match stays
            }
            for (RxSafetyService.Finding d : findings.stream().map(tiers::apply).toList()) {
                if (!d.requiresDecision()) {
                    continue;
                }
                RxWarningDecision requested = item.overrides() == null ? null : item.overrides().stream()
                        .filter(o -> d.kind().equals(o.kind()) && (o.matched() == null || RxSafetyService.sameMatch(o.matched(), d.matched())))
                        .findFirst().orElse(null);
                StoredDecision prior = findStored(existing, item.drugName(), d.kind(), d.matched());
                if (requested != null) {
                    if (RxSafetyChecks.reasonLabel(d.kind(), requested.reasonCode()) == null) {
                        throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-override-reason", "Invalid reason",
                                "'" + requested.reasonCode() + "' is not an accepted reason for a " + d.kind() + " warning.");
                    }
                    String note = requested.note() == null || requested.note().isBlank() ? null : requested.note().trim();
                    if (prior != null && prior.reasonCode().equals(requested.reasonCode()) && Objects.equals(prior.note(), note)) {
                        decisions.add(prior);
                    } else {
                        if (!mayDecide) {
                            throw notPrescriber("record a warning decision on");
                        }
                        // CLN-005: an override decision carries the same licence rule as signing.
                        clinicalAuthority.require(tenantId, owner.doctorId(), callerStaffId, callerCanApprove,
                                "record a warning decision on this prescription");
                        StoredDecision fresh = new StoredDecision(d.kind(), requested.reasonCode(), note, d.matched(), d.severity(),
                                callerStaffId.toString(), actor.name(), clock.now().toString(), d.tier(),
                                ruleId(d.kind(), d.severity(), d.matched()), crossResult.kb(), dict.label());
                        decisions.add(fresh);
                        auditDecision(tenantId, callerStaffId, actor, ipAddress, prescriptionId, item.drugName(), item.dosage(), item.frequency(), item.duration(), fresh);
                        made.add(new DecisionMade(alertOf(item.drugName(), d.kind(), d.severity(), d.matched(), d.tier()), fresh));
                    }
                } else if (prior != null) {
                    decisions.add(prior);
                }
            }
            kept.addAll(decisions);
            // CLN-024: 422 when the input breaks the line's class rule; a fixed (controlled) class keeps no input (its values apply at sign)
            RxValidityRules.Applied applied = RxValidityRules.apply(RxValidityRules.ruleFor(rules,
                    validity.keys(dict, item.drugName(), item.brandName(), drugId, codes)), item.validityDays(), item.refills());
            if (applied.violation() != null) {
                throw RxValidityRules.refusal(item.drugName(), applied);
            }
            boolean fixed = applied.rule() != null && applied.rule().fixed();
            rows.add(new PrescriptionItemRow(null, prescriptionId, item.drugName(), item.dosage(), item.frequency(),
                    item.duration(), item.instructions(), allergyLabel(decisions), 0, toJson(decisions),
                    blankToNull(item.brandName()), blankToNull(item.sigPattern()), blankToNull(item.route()),
                    item.quantity(), blankToNull(item.quantityUnit()), drugId, null,
                    fixed ? null : item.validityDays(), fixed ? 0 : applied.refills(), Boolean.TRUE.equals(item.noSubstitution()),
                    line.lineKind(), line.remedyJson(), line.herbalJson()));
        }
        // A decision that no longer applies (drug changed or removed, warning gone) is withdrawn on the record, not dropped silently.
        for (PrescriptionItemRow old : existing) {
            for (StoredDecision d : parseDecisions(old.overridesJson())) {
                boolean stillHeld = kept.stream().anyMatch(k -> k.kind().equals(d.kind()) && k.at().equals(d.at())
                        && Objects.equals(k.matched(), d.matched()));
                if (!stillHeld) {
                    auditWithdrawn(tenantId, callerStaffId, actor, ipAddress, prescriptionId, old.drugName(), d);
                }
            }
        }

        repo.replaceItems(tenantId, prescriptionId, rows);
        PrescriptionResponse saved = toResponse(tenantId, repo.findByQueueEntry(tenantId, queueEntryId).orElseThrow(ApiException::notFound), dict);
        syncAlerts(tenantId, saved, dict.label(), callerStaffId);
        for (DecisionMade m : made) {
            repo.recordAlertDecision(tenantId, prescriptionId, null, m.alert(), m.decision().reasonCode(), callerStaffId, m.decision().kbVersion(), dict.label());
            publishAlert(tenantId, prescriptionId, m.alert().ruleId(), m.alert().tier(), "overridden", m.decision().reasonCode());
        }
        return saved;
    }

    /** CLN-033: a decision made in this save, for its rx_alert_events row. */
    private record DecisionMade(PrescriptionRepository.AlertShown alert, StoredDecision decision) {
    }

    /** CLN-033: POST .../items/{itemId}/decisions. The one decision on one warning of one line: the licence rule of a PATCH
     * decision, the same stored form and audit, plus the rx_alert_events row and event. 422 REASON_NOT_ALLOWED when the reason
     * is not on the warning's list (an advisory warning takes none); repeating the same decision changes nothing. */
    @Transactional
    public Map<String, Object> decide(UUID tenantId, UUID queueEntryId, UUID itemId, UUID callerStaffId, boolean callerCanApprove,
                                      String ipAddress, String warningKey, String reasonCode, String note) {
        QueueEntryOwner owner = repo.findQueueEntryOwner(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        if (!mayDecide(owner, callerStaffId, callerCanApprove)) {
            throw notPrescriber("record a warning decision on");
        }
        clinicalAuthority.require(tenantId, owner.doctorId(), callerStaffId, callerCanApprove, "record a warning decision on this prescription");
        allergyRepo.lockRegister(tenantId, owner.patientId());
        PrescriptionRow row = repo.lockByQueueEntry(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        if ("signed".equals(row.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "prescription-signed", "Prescription already signed",
                    "This prescription is signed and can no longer be edited.");
        }
        SafetyDictionary dict = dictionaryFor(tenantId);
        PrescriptionResponse current = toResponse(tenantId, row, dict);
        PrescriptionItemResponse item = current.items().stream().filter(i -> itemId.equals(i.id())).findFirst()
                .orElseThrow(ApiException::notFound);
        RxWarningResponse w = item.warnings().stream().filter(x -> x.warningKey().equals(warningKey)).findFirst()
                .orElseThrow(() -> ApiException.notFound("No such warning on this line."));
        if (w.reasonOptions().stream().noneMatch(o -> o.code().equals(reasonCode))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "REASON_NOT_ALLOWED", "Reason not allowed",
                    "'" + reasonCode + "' is not an accepted reason for this warning.");
        }
        String cleanNote = note == null || note.isBlank() ? null : note.trim();
        if (w.decision() != null && reasonCode.equals(w.decision().reasonCode()) && Objects.equals(cleanNote, w.decision().note())) {
            return Map.of("warningKey", warningKey, "resolved", true);
        }
        ActorDirectory.Actor actor = actors.findActor(tenantId, callerStaffId).orElseThrow(ApiException::notFound);
        PrescriptionItemRow stored = repo.findItems(tenantId, row.id()).stream().filter(i -> itemId.equals(i.id())).findFirst()
                .orElseThrow(ApiException::notFound);
        StoredDecision fresh = new StoredDecision(w.kind(), reasonCode, cleanNote, w.matched(), w.severity(), callerStaffId.toString(),
                actor.name(), clock.now().toString(), w.tier(), ruleId(w.kind(), w.severity(), w.matched()),
                current.interactionKb(), dict.label());
        List<StoredDecision> decisions = new ArrayList<>(parseDecisions(stored.overridesJson()).stream()
                .filter(d -> !(d.kind().equals(w.kind()) && RxSafetyService.sameMatch(d.matched(), w.matched()))).toList());
        decisions.add(fresh);
        repo.updateOverrides(tenantId, itemId, toJson(decisions), allergyLabel(decisions));
        auditDecision(tenantId, callerStaffId, actor, ipAddress, row.id(), stored.drugName(), stored.dosage(), stored.frequency(), stored.duration(), fresh);
        PrescriptionRepository.AlertShown alert = alertOf(stored.drugName(), w.kind(), w.severity(), w.matched(), w.tier());
        repo.recordAlertDecision(tenantId, row.id(), itemId, alert, reasonCode, callerStaffId, fresh.kbVersion(), dict.label());
        publishAlert(tenantId, row.id(), alert.ruleId(), alert.tier(), "overridden", reasonCode);
        return Map.of("warningKey", warningKey, "resolved", true);
    }

    /** CLN-033: GET /v1/clinical/alert-tiers for the clinic's region. */
    @Transactional
    public Map<String, Object> alertTiers(UUID tenantId) {
        return alertTiers.effective(dictionaryFor(tenantId).region());
    }

    // ── CLN-033: rx_alert_events ─────────────────────────────────────────

    /** Rule id of a warning: kind and severity, or the pair for an interaction or duplicate (the knowledge base's own names,
     * so it carries nothing of the patient; an allergen or a drug-master match would). Safe for the event schema's pattern. */
    static String ruleId(String kind, String severity, String matched) {
        String tail = RxInteractionRules.isInteractionKind(kind) && matched != null
                ? matched.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9 +/_.,()-]", "_") : severity;
        return kind + ":" + (tail.length() > 160 ? tail.substring(0, 160) : tail);
    }

    /** The key of a warning on its line, shown to the client and used by the decision endpoint. */
    static String warningKey(String kind, String matched) {
        return kind + ":" + (matched == null ? "" : matched.trim().toLowerCase(java.util.Locale.ROOT));
    }

    private static PrescriptionRepository.AlertShown alertOf(String drugName, String kind, String severity, String matched, String tier) {
        return new PrescriptionRepository.AlertShown(drugName.trim().toLowerCase(java.util.Locale.ROOT), warningKey(kind, matched),
                ruleId(kind, severity, matched), kind, severity, tier);
    }

    /** Opens a row for every warning of the saved prescription and closes the rows of warnings that are gone. */
    @Transactional(propagation = Propagation.MANDATORY)
    private void syncAlerts(UUID tenantId, PrescriptionResponse saved, String dictionaryVersion, UUID by) {
        // CLN-060: a tele-Rx hard stop is not a decidable CDS alert (no rx_alert_events row); the sign gate refuses it
        List<PrescriptionRepository.AlertShown> shown = saved.items().stream().flatMap(i -> i.warnings().stream()
                .filter(w -> !TeleRxRules.isHardStop(w.tier())).map(w -> alertOf(i.drugName(), w.kind(), w.severity(), w.matched(), w.tier()))).toList();
        repo.openAlerts(tenantId, saved.id(), shown, saved.interactionKb(), dictionaryVersion);
        String[] live = shown.stream().map(a -> a.lineKey() + (char) 31 + a.warningKey()).toArray(String[]::new);
        String[] lines = saved.items().stream().map(i -> i.drugName().trim().toLowerCase(java.util.Locale.ROOT)).toArray(String[]::new);
        repo.closeGoneAlerts(tenantId, saved.id(), live, lines, by)
                .forEach(c -> publishAlert(tenantId, saved.id(), c.ruleId(), c.tier(), c.decision(), null));
    }

    private void publishAlert(UUID tenantId, UUID prescriptionId, String ruleId, String tier, String decision, String reasonCode) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ruleId", ruleId);
        data.put("tier", tier);
        data.put("decision", decision);
        if (reasonCode != null) {
            data.put("reasonCode", reasonCode);
        }
        eventPublisher.publish(tenantId, com.nabd.hms.common.DomainEventType.RX_ALERT_DECIDED, prescriptionId, data);
    }

    /** NB-114 / DOC-035: a doctor's saved combo of drugs. scope "mine" (default) is private, "shared" is visible to the
     * clinic, "standard" is a clinic standard with no owner and needs clinical:approve. Items keep brand/sig/route/quantity. */
    @Transactional
    public FavouriteRxSetResponse createSet(UUID tenantId, UUID doctorId, boolean callerCanApprove, String ipAddress,
                                            FavouriteRxSetRequest req) {
        tenantContext.set(tenantId);
        String scope = req.scope() == null ? "mine" : req.scope();
        if (req.items().isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "empty-set", "Nothing to save", "Add at least one medicine to the set.");
        }
        if ("standard".equals(scope) && !callerCanApprove) {
            throw setForbidden("create a clinic standard");
        }
        requireKnownDrugs(req.items());
        UUID setId = repo.insertSet(tenantId, "standard".equals(scope) ? null : doctorId, req.name().trim(), "shared".equals(scope));
        repo.insertSetItems(tenantId, setId, req.items());
        // DOC-R2: creation is audited like update and delete (same before/after shape).
        ActorDirectory.Actor actor = actors.findActor(tenantId, doctorId).orElseThrow(ApiException::notFound);
        auditService.record(tenantId, "staff", doctorId, actor.name(), actor.role(), ipAddress, "rx_set.created", "rx_set", setId,
                null, Map.of("name", req.name().trim(), "shared", "shared".equals(scope), "standard", "standard".equals(scope),
                        "itemCount", req.items().size()));
        return toSetResponse(tenantId, repo.findSet(tenantId, setId).orElseThrow(ApiException::notFound), doctorId, callerCanApprove,
                repo.activePharmacyNames(tenantId));
    }

    @Transactional
    public List<FavouriteRxSetResponse> listSets(UUID tenantId, UUID doctorId, boolean callerCanApprove) {
        tenantContext.set(tenantId);
        java.util.Set<String> master = repo.activePharmacyNames(tenantId);
        return repo.listSets(tenantId, doctorId).stream().map(s -> toSetResponse(tenantId, s, doctorId, callerCanApprove, master)).toList();
    }

    /** DOC-035: owner-only edit, or clinical:approve (which is also what a clinic standard needs). */
    @Transactional
    public FavouriteRxSetResponse updateSet(UUID tenantId, UUID setId, UUID callerStaffId, boolean callerCanApprove, String ipAddress,
                                             FavouriteRxSetUpdateRequest req) {
        tenantContext.set(tenantId);
        FavouriteSetRow set = repo.findSet(tenantId, setId).orElseThrow(ApiException::notFound);
        requireVisible(set, callerStaffId);
        requireCanManage(set, callerStaffId, callerCanApprove, "change");
        if (req.items() != null && req.items().isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "empty-set", "Nothing to save", "A set needs at least one medicine; delete it instead.");
        }
        String name = req.name() == null || req.name().isBlank() ? set.name() : req.name().trim();
        UUID owner = set.doctorId();
        boolean shared = set.shared();
        if (req.scope() != null) {
            switch (req.scope()) {
                case "standard" -> {
                    if (!callerCanApprove) {
                        throw setForbidden("make a set a clinic standard");
                    }
                    owner = null;
                    shared = false;
                }
                case "shared", "mine" -> {
                    if ("mine".equals(req.scope()) && owner != null && !owner.equals(callerStaffId)) {
                        throw setForbidden("make another doctor's shared set private"); // would hide it from its own owner
                    }
                    owner = owner == null ? callerStaffId : owner;
                    shared = "shared".equals(req.scope());
                }
                default -> throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-scope", "Invalid scope", "Scope must be mine, shared or standard.");
            }
        }
        repo.updateSet(tenantId, setId, name, owner, shared);
        if (req.items() != null) {
            requireKnownDrugs(req.items());
            repo.deleteSetItems(tenantId, setId);
            repo.insertSetItems(tenantId, setId, req.items());
        }
        ActorDirectory.Actor actor = actors.findActor(tenantId, callerStaffId).orElseThrow(ApiException::notFound);
        auditService.record(tenantId, "staff", callerStaffId, actor.name(), actor.role(), ipAddress, "rx_set.updated", "rx_set", setId,
                Map.of("name", set.name(), "shared", set.shared(), "standard", set.doctorId() == null),
                Map.of("name", name, "shared", shared, "standard", owner == null, "itemsReplaced", req.items() != null));
        return toSetResponse(tenantId, repo.findSet(tenantId, setId).orElseThrow(ApiException::notFound), callerStaffId, callerCanApprove,
                repo.activePharmacyNames(tenantId));
    }

    @Transactional
    public void deleteSet(UUID tenantId, UUID setId, UUID callerStaffId, boolean callerCanApprove, String ipAddress) {
        tenantContext.set(tenantId);
        FavouriteSetRow set = repo.findSet(tenantId, setId).orElseThrow(ApiException::notFound);
        requireVisible(set, callerStaffId);
        requireCanManage(set, callerStaffId, callerCanApprove, "delete");
        ActorDirectory.Actor actor = actors.findActor(tenantId, callerStaffId).orElseThrow(ApiException::notFound);
        repo.deleteSet(tenantId, setId); // items go with it (ON DELETE CASCADE); prescriptions already built from it are unaffected
        auditService.record(tenantId, "staff", callerStaffId, actor.name(), actor.role(), ipAddress, "rx_set.deleted", "rx_set", setId,
                Map.of("name", set.name(), "shared", set.shared(), "standard", set.doctorId() == null), null);
    }

    @Transactional
    public PrescriptionResponse applySet(UUID tenantId, UUID queueEntryId, UUID setId, UUID callerStaffId,
                                          boolean callerCanApprove, String ipAddress) {
        tenantContext.set(tenantId);
        FavouriteSetRow set = repo.findSet(tenantId, setId).orElseThrow(ApiException::notFound);
        requireVisible(set, callerStaffId);
        // Brand, sig, route and quantity travel with the line: upsert() runs the allergy/pregnancy/controlled checks on
        // drug AND brand exactly as for hand-typed lines, so a brand that carries an allergen is flagged on apply.
        List<PrescriptionItemRequest> items = repo.findSetItems(tenantId, setId).stream()
                .map(i -> new PrescriptionItemRequest(i.drugName(), i.dosage(), i.frequency(), i.duration(),
                        i.instructions(), null, i.brandName(), i.sigPattern(), i.route(), i.quantity(), i.quantityUnit(), i.drugId()))
                .toList();
        PrescriptionResponse result = upsert(tenantId, queueEntryId, callerStaffId, callerCanApprove, ipAddress, items);
        repo.markSetUsed(tenantId, setId);
        return result;
    }

    /** DOC-035 / DOC-R2 "Repeat last prescription": replace the draft with the lines of this patient's most recent SIGNED
     * prescription from another visit, keeping brand, sig, route and quantity. Earlier warning decisions are NOT carried
     * over: upsert() re-runs every allergy, pregnancy and controlled-substance check against the current register, so a
     * line that needs a decision needs a fresh one on this prescription. 404 no-previous-prescription when there is none.
     * CLN-022: sourcePrescriptionId (optional) pins the one the doctor previewed; it must be one of this patient's signed
     * prescriptions from another visit, otherwise the same 404 (no probing of other patients' prescriptions).
     * T1-BUG-1: a revoked prescription (CLN-023) is never a source: the default skips it, a pinned one is 409 prescription-revoked. */
    @Transactional
    public PrescriptionResponse repeatLast(UUID tenantId, UUID queueEntryId, UUID callerStaffId, boolean callerCanApprove,
                                            String ipAddress, UUID sourcePrescriptionId) {
        tenantContext.set(tenantId);
        QueueEntryOwner owner = repo.findQueueEntryOwner(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        PrescriptionRow last = repo.findSignedByPatient(tenantId, owner.patientId()).stream()
                .filter(p -> !p.queueEntryId().equals(queueEntryId))
                // T1-BUG-1: the default source skips a revoked Rx; a pinned one is found and refused below
                .filter(p -> sourcePrescriptionId == null ? p.revokedAt() == null : p.id().equals(sourcePrescriptionId))
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "no-previous-prescription", "No previous prescription",
                        "This patient has no signed prescription from an earlier visit to repeat."));
        if (last.revokedAt() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "prescription-revoked", "Prescription revoked",
                    "This prescription was revoked by the prescriber and cannot be repeated.");
        }
        List<PrescriptionItemRequest> items = repo.findItems(tenantId, last.id()).stream()
                .map(i -> new PrescriptionItemRequest(i.drugName(), i.dosage(), i.frequency(), i.duration(),
                        i.instructions(), null, i.brandName(), i.sigPattern(), i.route(), i.quantity(), i.quantityUnit(), i.drugId(),
                        null, null, i.noSubstitution(), i.lineKind(), AyushLines.remedy(i.remedyJson()), herbalRequest(i.herbalJson())))
                .toList();
        PrescriptionResponse result = upsert(tenantId, queueEntryId, callerStaffId, callerCanApprove, ipAddress, items);
        ActorDirectory.Actor actor = actors.findActor(tenantId, callerStaffId).orElseThrow(ApiException::notFound);
        auditService.record(tenantId, "staff", callerStaffId, actor.name(), actor.role(), ipAddress, "prescription.repeated_last",
                "prescription", result.id(), null, Map.of("queueEntryId", queueEntryId.toString(),
                        "sourcePrescriptionId", last.id().toString(), "itemCount", items.size()));
        return result;
    }

    /** Another doctor's private set does not exist for this caller (404, no existence probe), approvers included:
     * clinical:approve only reaches shared and standard sets. */
    private void requireVisible(FavouriteSetRow set, UUID callerStaffId) {
        if (set.doctorId() != null && !set.shared() && !set.doctorId().equals(callerStaffId)) {
            throw ApiException.notFound();
        }
    }

    private void requireCanManage(FavouriteSetRow set, UUID callerStaffId, boolean callerCanApprove, String verb) {
        if (!canManage(set, callerStaffId, callerCanApprove)) {
            throw setForbidden(verb);
        }
    }

    private static boolean canManage(FavouriteSetRow set, UUID callerStaffId, boolean callerCanApprove) {
        return callerCanApprove || (set.doctorId() != null && set.doctorId().equals(callerStaffId));
    }

    private ApiException setForbidden(String what) {
        return new ApiException(HttpStatus.FORBIDDEN, "rx-set-owner-only", "Not your set",
                "Only the doctor who owns this set, or a clinician with prescription approval rights, can " + what + " it.");
    }

    private FavouriteRxSetResponse toSetResponse(UUID tenantId, FavouriteSetRow s, UUID callerStaffId, boolean callerCanApprove,
                                                  java.util.Set<String> pharmacyMaster) {
        List<FavouriteSetItemRow> rows = repo.findSetItems(tenantId, s.id());
        Map<String, Integer> stock = new java.util.HashMap<>(); // drugId -> in-house units, null value = not dispensed here
        for (FavouriteSetItemRow r : rows) {
            if (r.drugId() != null && !stock.containsKey(r.drugId())) {
                stock.put(r.drugId(), repo.inHouseStock(tenantId, r.drugId()));
            }
        }
        List<FavouriteRxSetItemResponse> items = rows.stream()
                .map(i -> {
                    String reason = staleReason(i, pharmacyMaster, stock);
                    // a coded item is always judged (drug master + stock); an uncoded one only against a pharmacy master
                    Boolean stale = i.drugId() != null || !pharmacyMaster.isEmpty() ? reason != null : null;
                    FavouriteRxSetItemResponse.CodeSuggestion replacement = i.drugId() == null || reason == null ? null
                            : coding.replacement(i.drugId()).map(x -> new FavouriteRxSetItemResponse.CodeSuggestion(x.drugId(), x.display())).orElse(null);
                    return new FavouriteRxSetItemResponse(i.drugName(), i.dosage(), i.frequency(), i.duration(),
                            i.instructions(), i.brandName(), i.sigPattern(), i.route(), i.quantity(), i.quantityUnit(),
                            stale, i.drugId(), i.genericName(),
                            i.drugId() != null ? null : coding.suggest(i.drugName())
                                    .map(x -> new FavouriteRxSetItemResponse.CodeSuggestion(x.drugId(), x.display())).orElse(null),
                            reason, replacement);
                })
                .toList();
        String scope = s.doctorId() == null ? "standard" : s.doctorId().equals(callerStaffId) ? "mine" : "shared";
        int stale = (int) items.stream().filter(i -> Boolean.TRUE.equals(i.stale())).count();
        boolean checkable = items.stream().allMatch(i -> i.stale() != null);
        return new FavouriteRxSetResponse(s.id(), s.doctorId(), s.name(), s.createdAt(), items, scope, s.shared(), s.ownerName(),
                s.updatedAt(), s.lastUsedAt(), checkable, stale, canManage(s, callerStaffId, callerCanApprove));
    }

    /** CLN-022: why a saved item can no longer be prescribed as saved, null when it can (or when that is unknown). A coded
     * item: "retired" when its product is retired (or no longer in this region's master), "out_of_stock" when the clinic
     * dispenses it in-house and has none left. An uncoded item: "not_in_master" (DOC-035 name check against the pharmacy). */
    private String staleReason(FavouriteSetItemRow i, java.util.Set<String> pharmacyMaster, Map<String, Integer> inHouseStock) {
        if (i.drugId() != null) {
            if (!"active".equals(coding.status(i.drugId()).orElse(null))) {
                return "retired";
            }
            Integer units = inHouseStock.get(i.drugId());
            return units != null && units <= 0 ? "out_of_stock" : null;
        }
        return !pharmacyMaster.isEmpty() && isStale(i, pharmacyMaster) ? "not_in_master" : null;
    }

    /** Stale = the tenant has an active pharmacy item master and neither the drug nor the brand text is in it. */
    static boolean isStale(FavouriteSetItemRow i, java.util.Set<String> master) {
        String drug = i.drugName() == null ? "" : i.drugName().trim().toLowerCase(java.util.Locale.ROOT);
        String brand = i.brandName() == null ? "" : i.brandName().trim().toLowerCase(java.util.Locale.ROOT);
        return !(master.contains(drug) || (!brand.isEmpty() && master.contains(brand)));
    }

    /** Server-side gate: signing re-checks every line against the current allergy register and patient profile and
     * refuses while any warning still needs a decision, whatever the client showed. */
    @Transactional
    public PrescriptionResponse sign(UUID tenantId, UUID queueEntryId, UUID callerStaffId, boolean callerCanApprove,
                                      String ipAddress) {
        try (CdsRun cds = CdsRun.begin()) { // CLN-035: where this signing's safety checks came from, stamped on the row
            return sign(tenantId, queueEntryId, callerStaffId, callerCanApprove, ipAddress, cds);
        }
    }

    @Transactional // runs inside the caller's transaction (REQUIRED); marks the repository calls as transactional for TenancyRulesTest
    private PrescriptionResponse sign(UUID tenantId, UUID queueEntryId, UUID callerStaffId, boolean callerCanApprove,
                                      String ipAddress, CdsRun cds) {
        tenantContext.set(tenantId);
        QueueEntryOwner owner = repo.findQueueEntryOwner(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        // V1-007 + CLN-005: the visit's doctor or a clinical:approve holder, who is also a registered clinician with an
        // in-date licence and clinical:edit (ClinicalAuthority). Checked before anything else, including "already signed".
        ClinicalAuthority.Licence licence = clinicalAuthority.require(tenantId, owner.doctorId(), callerStaffId, callerCanApprove,
                "sign this prescription");
        // V1-004: same lock order as upsert (register, then the prescription row). Warnings are evaluated and the
        // status flipped while holding the row lock, so a concurrent save cannot slip an unresolved line in between.
        allergyRepo.lockRegister(tenantId, owner.patientId());
        PrescriptionRow row = repo.lockByQueueEntry(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        if ("signed".equals(row.status())) {
            return toResponse(tenantId, row); // idempotent: already signed, nothing more to record
        }
        // CLN-004: one dictionary snapshot for the gate below and for the version stamped on the signed row.
        SafetyDictionary dict = dictionaryFor(tenantId);
        PrescriptionResponse current = toResponse(tenantId, row, dict);
        if (current.items().isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "empty-prescription", "Nothing to sign",
                    "Add at least one medicine before signing.");
        }
        // CLN-060: a tele-Rx hard stop is not a warning to decide on; it cannot be overridden, so nothing is signed until the line is removed.
        String stopped = current.items().stream().filter(i -> i.warnings().stream().anyMatch(w -> TeleRxRules.isHardStop(w.tier())))
                .map(PrescriptionItemResponse::drugName).collect(java.util.stream.Collectors.joining(", "));
        if (!stopped.isEmpty()) {
            // Opus #13: the refusal rolls this transaction back, so the audit row goes in its own (rx id, reasons, modality; no drug text)
            ActorDirectory.Actor who = actors.findActor(tenantId, callerStaffId).orElse(null);
            hardStopRecorder.record(tenantId, callerStaffId, who == null ? "Unknown" : who.name(), who == null ? "Unknown" : who.role(), ipAddress,
                    row.id(), current.teleRx() == null ? null : current.teleRx().modality(), current.items().stream()
                            .flatMap(i -> i.warnings().stream()).filter(w -> TeleRxRules.isHardStop(w.tier())).map(w -> TeleRxRules.reason(w.message()))
                            .distinct().sorted().toList());
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "TELE_RX_HARD_STOP", "Not permitted on this teleconsult",
                    "These medicines may not be prescribed on this teleconsult (TPG 2020 drug lists) and cannot be overridden: " + stopped + ". Remove them to sign.");
        }
        if (current.unresolvedWarnings() > 0) {
            String lines = current.items().stream()
                    .filter(i -> i.warnings().stream().anyMatch(w -> w.requiresDecision() && !w.resolved()))
                    .map(i -> i.drugName() + " (" + i.warnings().stream().filter(w -> w.requiresDecision() && !w.resolved())
                            .map(RxWarningResponse::kind).distinct().collect(java.util.stream.Collectors.joining(", ")) + ")")
                    .collect(java.util.stream.Collectors.joining("; "));
            throw new ApiException(HttpStatus.CONFLICT, "warning-unresolved", "Resolve the warning first",
                    "These medicines carry a safety warning that needs a recorded decision before signing: " + lines + ".");
        }
        // DOC-R3: capture the allergy statement the gate above just checked (still under the register lock) and store
        // it with the status flip, so the printout shows what the prescriber signed against, not the register at print time.
        StoredAllergySnapshot snapshot = captureAllergySnapshot(tenantId, owner.patientId());
        // CLN-024: each line gets the validity and refills of the rules active NOW (a version activated after the draft was saved
        // applies to it, never to an already signed prescription); an input the current rule no longer allows refuses the sign.
        RxValidityRules.RuleSet rules = validity.effective(dict.region(), dict.version());
        for (PrescriptionItemRow i : repo.findItems(tenantId, row.id())) {
            RxValidityRules.Applied applied = appliedValidity(i, dict, rules);
            if (applied.violation() != null) {
                throw RxValidityRules.refusal(i.drugName(), applied);
            }
            repo.applyValidity(tenantId, i.id(), applied.days(), applied.refills());
        }
        routing.stampDispenseHere(tenantId, row.id()); // CLN-025: while the Rx is still a draft
        if (current.teleRx() != null) { // CLN-060: the signed record keeps the modality and consult type the lists were applied under
            repo.setTeleContext(tenantId, row.id(), current.teleRx().modality(), current.teleRx().consultType());
        }
        if (repo.sign(tenantId, row.id(), toJson(snapshot), dict.label(), callerStaffId, licence.registrationNo(),
                cds.source(), toJson(cds.ruleVersions())) == 0) {
            // Cannot happen while we hold the row lock on a draft; never write a "signed" audit row for a no-op.
            return toResponse(tenantId, repo.findByQueueEntry(tenantId, queueEntryId).orElseThrow(ApiException::notFound));
        }
        syncAlerts(tenantId, current, dict.label(), callerStaffId);
        repo.ignoreAdvisories(tenantId, row.id(), callerStaffId)
                .forEach(c -> publishAlert(tenantId, row.id(), c.ruleId(), c.tier(), c.decision(), null));
        ActorDirectory.Actor actor = actors.findActor(tenantId, callerStaffId).orElseThrow(ApiException::notFound);
        List<Map<String, Object>> finalItems = current.items().stream().map(i -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("drugName", i.drugName());
            m.put("dosage", i.dosage());
            m.put("frequency", i.frequency());
            m.put("duration", i.duration());
            m.put("brandName", i.brandName());
            m.put("route", i.route());
            m.put("sigPattern", i.sigPattern());
            m.put("quantity", i.quantity() == null ? null : i.quantity().toPlainString());
            m.put("quantityUnit", i.quantityUnit());
            m.put("validityDays", i.validity().days());
            m.put("refills", i.validity().refills());
            m.put("decisions", i.warnings().stream().filter(w -> w.decision() != null)
                    .map(w -> Map.of("kind", w.kind(), "reasonCode", w.decision().reasonCode(), "by", String.valueOf(w.decision().by()))).toList());
            return m;
        }).toList();
        auditService.record(tenantId, "staff", callerStaffId, actor.name(), actor.role(), ipAddress,
                "prescription.signed", "prescription", row.id(), null, Map.of("queueEntryId", queueEntryId.toString(), "items", finalItems,
                        "signedByVisitDoctor", owner.doctorId().equals(callerStaffId), "licenceNo", licence.registrationNo(),
                        "allergySnapshotState", snapshot.state(), "allergySnapshotActiveCount", snapshot.allergies().size(),
                        "safetyDictionaryVersion", dict.label(),
                        "cdsSource", cds.source(), "cdsRequestHashes", cds.requestHashes(),
                        // CLN-032: what the interaction check ran against; "not_checked" = no knowledge base was active
                        "interactionKb", current.interactionKb() == null ? "not_checked" : current.interactionKb()));
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("tenantId", tenantId.toString());
        event.put("prescriptionId", row.id().toString());
        event.put("queueEntryId", queueEntryId.toString());
        event.put("signedBy", callerStaffId.toString());
        event.put("dictionaryVersion", dict.label()); // CLN-004's safety dictionary the sign was checked against
        // CLN-023: the signed QR token is issued with the sign; events carry its payload hash, never the token itself
        PrescriptionPrintRepository.Header header = printRepo.findHeader(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        PrescriptionPrintRepository.Token token = rxDocuments.issue(tenantId, header, queueEntryId);
        routing.publishToNetwork(tenantId, header, token.validUntil()); // PHL-034: the manifest another clinic's pharmacy verifies against
        event.put("validUntil", token.validUntil() == null ? null : token.validUntil().toString());
        event.put("rxTokenRef", token.payloadSha256());
        eventPublisher.publish(tenantId, SIGNED_EVENT, event);
        eventPublisher.publish(tenantId, com.nabd.hms.common.DomainEventType.RX_SIGNED, row.id(), Map.of("prescriptionId", row.id(),
                "queueEntryId", queueEntryId, "signedBy", callerStaffId, "status", "signed")); // OPS-015; SIGNED_EVENT above is deprecated
        return toResponse(tenantId, repo.findByQueueEntry(tenantId, queueEntryId).orElseThrow(ApiException::notFound));
    }

    /** V1-007: the visit's own doctor, or someone holding the explicit clinical:approve grant. Draft editing stays
     * open to clinical:edit (a nurse may prepare a line); recording a warning decision and signing do not. */
    private static boolean mayDecide(QueueEntryOwner owner, UUID callerStaffId, boolean callerCanApprove) {
        return mayActAsVisitDoctor(owner.doctorId(), callerStaffId, callerCanApprove);
    }

    /** The same rule for other legal-weight outputs of a visit (clinical documents): the visit's doctor or clinical:approve. */
    public static boolean mayActAsVisitDoctor(UUID visitDoctorId, UUID callerStaffId, boolean callerCanApprove) {
        return callerCanApprove || (visitDoctorId != null && visitDoctorId.equals(callerStaffId));
    }

    private ApiException notPrescriber(String what) {
        return new ApiException(HttpStatus.FORBIDDEN, "not-prescriber", "Prescriber only",
                "Only the doctor on this visit, or a clinician with prescription approval rights, can " + what
                        + " this prescription.");
    }

    private SafetyDictionary dictionaryFor(UUID tenantId) {
        return dictionaries.forTenantRegion(repo.findTenantRegion(tenantId).orElse("IN"));
    }

    private PrescriptionResponse toResponse(UUID tenantId, PrescriptionRow p) {
        return toResponse(tenantId, p, dictionaryFor(tenantId));
    }

    private PrescriptionResponse toResponse(UUID tenantId, PrescriptionRow p, SafetyDictionary dict) {
        List<AllergyRow> allergies = allergyRepo.findActiveByPatient(tenantId, p.patientId());
        PrescriptionRepository.PatientProfile profile = repo.findPatientProfile(tenantId, p.patientId()).orElse(null);
        LocalDate today = clock.today(tenantId);
        int[] unresolved = {0};
        int[] itemNo = {0};
        boolean signed = "signed".equals(p.status());
        RxValidityRules.RuleSet rules = signed ? null : validity.effective(dict.region(), dict.version());
        List<PrescriptionWarningResponse> flat = new ArrayList<>();
        TeleRxContextResponse tele = teleContext(tenantId, p, signed);
        // CLN-033: a signed prescription keeps the built-in rules (its stored decisions say which tier they were made under)
        AlertTierService.Tiers tiers = signed ? AlertTierService.Tiers.BASELINE : alertTiers.forRegion(dict.region());
        List<PrescriptionItemRow> rows = repo.findItems(tenantId, p.id());
        // CLN-032: a signed prescription is checked as of its signing day against what was signed before it.
        RxInteractionChecker.Result cross = interactions.check(tenantId, p.patientId(), p.id(), rows.stream()
                .map(i -> new RxInteractionChecker.Line(i.drugId(), lineName(i.drugName(), i.brandName()), i.sigPattern())).toList(),
                signed && p.signedAt() != null ? p.signedAt().atZone(clock.zone(tenantId)).toLocalDate() : today,
                signed ? p.signedAt() : null);
        List<PrescriptionItemResponse> items = rows.stream()
                .map(i -> {
                    int lineIndex = itemNo[0];
                    List<StoredDecision> stored = parseDecisions(i.overridesJson());
                    List<RxWarningResponse> warnings = new ArrayList<>();
                    String allergyWarning = null;
                    String pregnancyWarning = null;
                    String controlledWarning = null;
                    DrugCoding.Codes codes = coding.codes(i.drugId()).orElse(null);
                    boolean ayushLine = AyushLines.isAyush(i.lineKind());
                    RxHerbalLineResponse herbal = AyushLines.herbal(i.herbalJson());
                    List<RxSafetyService.Finding> findings = new ArrayList<>(safety.checkLine(i.drugName(), ayushLine ? (herbal == null ? null : AyushLines.allergyText(herbal.anupana())) : i.brandName(), codes, allergies, profile, dict, today));
                    findings.addAll(cross.findings().get(lineIndex));
                    if (ayushLine) {
                        findings.removeIf(f -> !RxSafetyChecks.KIND_ALLERGY.equals(f.kind())); // CLN-057
                    }
                    if (tele != null && !signed) { // CLN-060: lists apply to new teleconsult prescriptions; a signed one keeps its record
                        TeleRxRules.Context teleCtx = new TeleRxRules.Context(tele.modality(), tele.consultType(), coding.teleRxListsApply(dict.region()));
                        // an AYUSH line skips lists O/A/B but never the Prohibited list (its free-text name is checked as typed)
                        RxSafetyService.Finding stop = ayushLine ? TeleRxRules.evaluateProhibitedOnly(dict, i.drugName(), i.brandName(), teleCtx)
                                : TeleRxRules.evaluate(dict, i.drugName(), i.brandName(), i.genericName(), teleCtx);
                        if (stop != null) {
                            findings.add(stop);
                        }
                    }
                    for (RxSafetyService.Finding d : findings.stream().map(f -> TeleRxRules.isHardStop(f.tier()) ? f : tiers.apply(f)).toList()) {
                        boolean hardStop = TeleRxRules.isHardStop(d.tier());
                        StoredDecision held = !d.requiresDecision() ? null : stored.stream()
                                .filter(s -> s.kind().equals(d.kind()) && RxSafetyService.sameMatch(s.matched(), d.matched())
                                        && RxSafetyChecks.reasonLabel(d.kind(), s.reasonCode()) != null)
                                .findFirst().orElse(null);
                        boolean resolved = !hardStop && (!d.requiresDecision() || held != null);
                        if (!resolved && !hardStop) {
                            unresolved[0]++;
                        }
                        RxInteractionRules.Detail x = d.interaction();
                        warnings.add(new RxWarningResponse(d.kind(), d.severity(), d.message(), d.matched(), d.requiresDecision(), resolved,
                                d.requiresDecision() ? RxSafetyChecks.reasonOptions(d.kind()) : List.<RxReasonOption>of(), held == null ? null : view(held),
                                x == null ? null : x.otherLineRef(), x == null ? null : x.otherDrug(), x == null ? null : x.otherFrom(),
                                x == null ? null : x.mechanism(), x == null ? null : x.management(), x == null ? null : x.source(),
                                x == null ? null : x.sourceRef(), x == null ? null : x.totalDailyDose(),
                                held != null && held.tier() != null ? held.tier() : d.tier(), warningKey(d.kind(), d.matched())));
                        switch (d.kind()) {
                            case RxSafetyChecks.KIND_ALLERGY -> allergyWarning = d.message();
                            case RxSafetyChecks.KIND_PREGNANCY -> pregnancyWarning = d.message();
                            case RxSafetyChecks.KIND_CONTROLLED -> controlledWarning = d.message();
                            default -> { } // CLN-032 ddi / duplicate: in warnings[] only, no plain-text twin
                        }
                    }
                    for (RxWarningResponse w : warnings) {
                        flat.add(new PrescriptionWarningResponse(itemNo[0], w.kind(), w.severity(), w.message()));
                    }
                    itemNo[0]++;
                    RxLineValidityResponse lineValidity;
                    if (signed) {
                        lineValidity = new RxLineValidityResponse(i.validityDays(), null, i.refillsAllowed(), null, null, null,
                                i.validityDays() == null || p.signedAt() == null ? null : p.signedAt().plus(java.time.Duration.ofDays(i.validityDays())));
                    } else {
                        RxValidityRules.Applied a = appliedValidity(i, dict, rules);
                        RxValidityRules.Rule r = a.rule();
                        lineValidity = new RxLineValidityResponse(a.days(), r == null ? null : r.maxDays(), a.refills(),
                                r == null ? null : r.maxRefills(), r == null ? null : r.fixed(), r == null ? null : r.classId(), null);
                    }
                    return new PrescriptionItemResponse(i.id(), i.drugName(), i.dosage(), i.frequency(), i.duration(),
                            i.instructions(), i.allergyOverrideReason(), i.displayOrder(), allergyWarning,
                            pregnancyWarning, controlledWarning, warnings, i.brandName(), i.sigPattern(), i.route(),
                            i.quantity(), i.quantityUnit(), i.drugId(), i.drugId() != null, i.genericName(),
                            i.validityDays(), i.refillsAllowed(), lineValidity,
                            ayushLine ? "not_applicable" : cross.kb() == null ? null : cross.checked().get(lineIndex) ? "checked" : "not_checked",
                            i.noSubstitution(), i.lineKind() == null ? AyushLines.ALLOPATHIC : i.lineKind(), AyushLines.remedy(i.remedyJson()), herbal);
                })
                .toList();
        String signedByName = p.signedBy() == null ? null : actors.findActor(tenantId, p.signedBy()).map(ActorDirectory.Actor::name).orElse(null);
        return new PrescriptionResponse(p.id(), p.queueEntryId(), p.patientId(), p.doctorId(), p.status(),
                p.createdAt(), p.signedAt(), items, unresolved[0], readAllergySnapshot(p.allergySnapshotJson()), flat,
                p.safetyDictionaryVersion(), p.signedBy(), p.signedByRegistrationNo(), signedByName, p.revokedAt(), cross.kb(),
                p.cdsSource(), readRuleVersions(p.cdsRuleVersionsJson()), tele);
    }

    /** CLN-060: null on an ordinary visit. Draft: the declared modality (a visit booked as video counts as video, CLN-058) and the consult type
     * derived now (follow-up only when this doctor signed a prescription for the patient within the follow-up window; else first, the strict
     * answer). Signed: what was stamped at signing. */
    @Transactional(propagation = Propagation.MANDATORY)
    private TeleRxContextResponse teleContext(UUID tenantId, PrescriptionRow p, boolean signed) {
        PrescriptionRepository.TeleFacts f = repo.teleFacts(tenantId, p.id()).orElse(null);
        if (f == null || !f.teleconsult()) {
            return null;
        }
        String modality = f.modality(); // null = unknown, which TeleRxRules treats as audio (fail closed)
        if (signed) {
            return new TeleRxContextResponse(modality, f.consultType() == null ? TeleRxRules.FIRST : f.consultType());
        }
        java.time.ZoneId zone = clock.zone(tenantId);
        java.time.Instant since = clock.today(zone).minusMonths(TeleRxRules.FOLLOW_UP_MONTHS).atStartOfDay(zone).toInstant();
        boolean followUp = p.doctorId() != null && repo.hasSignedBySameDoctorSince(tenantId, p.patientId(), p.doctorId(), p.id(), since);
        return new TeleRxContextResponse(modality, followUp ? TeleRxRules.FOLLOW_UP : TeleRxRules.FIRST);
    }

    /** CLN-057: the request line with the remedy / formulation name as its drugName. */
    private static PrescriptionItemRequest withName(PrescriptionItemRequest r, String drugName) {
        return new PrescriptionItemRequest(drugName, r.dosage(), r.frequency(), r.duration(), r.instructions(), r.overrides(), r.brandName(),
                r.sigPattern(), r.route(), r.quantity(), r.quantityUnit(), r.drugId(), r.validityDays(), r.refills(), r.noSubstitution(),
                r.lineKind(), r.remedy(), r.herbal());
    }

    private static com.nabd.hms.clinical.dto.RxHerbalLine herbalRequest(String json) {
        RxHerbalLineResponse h = AyushLines.herbal(json);
        return h == null ? null : new com.nabd.hms.clinical.dto.RxHerbalLine(h.formulationId(), h.dose(), h.anupana(), h.timing(), h.duration());
    }

    /** CLN-032: how a line is named to the prescriber in a finding on another line: the brand when there is one. */
    private static String lineName(String drugName, String brandName) {
        return brandName == null || brandName.isBlank() ? drugName : brandName.trim();
    }

    /** CLN-024: a stored line against a rule set (its stored input as the request). */
    private RxValidityRules.Applied appliedValidity(PrescriptionItemRow i, SafetyDictionary dict, RxValidityRules.RuleSet rules) {
        DrugCoding.Codes codes = coding.codes(i.drugId()).orElse(null);
        return RxValidityRules.apply(RxValidityRules.ruleFor(rules, validity.keys(dict, i.drugName(), i.brandName(), i.drugId(), codes)),
                i.validityDays(), i.refillsAllowed());
    }

    /** CLN-024: the validity / refill rules in effect for the caller's region (the active dictionary version's, or the latest before it). */
    @Transactional
    public RxValidityRulesResponse validityRules(UUID tenantId) {
        SafetyDictionary dict = dictionaryFor(tenantId);
        RxValidityRules.RuleSet set = validity.effective(dict.region(), dict.version());
        return new RxValidityRulesResponse(dict.region(), set.version(), set.rules().stream()
                .map(r -> new RxValidityRulesResponse.Rule(r.classId(), r.defaultDays(), r.maxDays(), r.maxRefills(), r.fixed())).toList());
    }

    // ── DOC-R3: allergy statement snapshotted at signing ─────────────────

    /** Stored form in prescriptions.allergy_snapshot. Timestamps and ids are strings, like StoredDecision. */
    record StoredAllergySnapshot(String state, List<StoredSnapshotAllergy> allergies, String documentedBy,
                                 String documentedByName, String documentedAt) {
    }

    record StoredSnapshotAllergy(String substance, String severity, String reaction) {
    }

    /** Same rule as AllergyService.status(): any active entry = "recorded"; otherwise a "no known allergies" statement
     * = "none_documented"; otherwise "not_assessed". Caller must hold the patient's allergy-register lock. */
    private StoredAllergySnapshot captureAllergySnapshot(UUID tenantId, UUID patientId) {
        List<AllergyRow> active = allergyRepo.findActiveByPatient(tenantId, patientId);
        if (!active.isEmpty()) {
            List<StoredSnapshotAllergy> list = active.stream()
                    .map(a -> new StoredSnapshotAllergy(a.substance(), a.severity(), a.reaction())).toList();
            return new StoredAllergySnapshot("recorded", list, null, null, null);
        }
        AssessmentRow a = allergyRepo.findAssessment(tenantId, patientId).orElse(null);
        if (a == null) {
            return new StoredAllergySnapshot("not_assessed", List.of(), null, null, null);
        }
        String name = allergyRepo.findStaffNames(tenantId, java.util.Set.of(a.documentedBy())).get(a.documentedBy());
        return new StoredAllergySnapshot("none_documented", List.of(), a.documentedBy().toString(), name,
                a.documentedAt().toString());
    }

    /** Null in, null out: a draft or a prescription signed before V79 has no snapshot and must stay distinguishable. */
    /** CLN-035: the stored rule versions (rule id or "kb"/"localDictionary" to version); null on a draft and on a row signed before V5180. */
    private Map<String, String> readRuleVersions(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, new tools.jackson.core.type.TypeReference<java.util.TreeMap<String, String>>() { });
        } catch (JacksonException e) {
            throw new IllegalStateException("stored prescription rule versions are unreadable", e);
        }
    }

    private PrescriptionAllergySnapshotResponse readAllergySnapshot(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        StoredAllergySnapshot s;
        try {
            s = objectMapper.readValue(json, StoredAllergySnapshot.class);
        } catch (JacksonException e) {
            // Never print a guessed statement: an unreadable snapshot is surfaced as an error, not as "none".
            throw new IllegalStateException("stored prescription allergy snapshot is unreadable", e);
        }
        List<PrescriptionAllergySnapshotResponse.Allergy> allergies = s.allergies() == null ? List.of() : s.allergies().stream()
                .map(x -> new PrescriptionAllergySnapshotResponse.Allergy(x.substance(), x.severity(), x.reaction())).toList();
        return new PrescriptionAllergySnapshotResponse(s.state(), allergies,
                s.documentedBy() == null ? null : UUID.fromString(s.documentedBy()), s.documentedByName(),
                s.documentedAt() == null ? null : Instant.parse(s.documentedAt()));
    }

    // ── warning detection and stored decisions ───────────────────────────

    /** Decision as stored in prescription_items.overrides (by/at are stamped by the server, never by the client). */
    record StoredDecision(String kind, String reasonCode, String note, String matched, String severity, String by,
                           String byName, String at,
                           // CLN-033: what the decision was made under; null on a decision stored before it
                           String tier, String ruleId, String kbVersion, String dictionaryVersion) {
    }

    private static final TypeReference<List<StoredDecision>> DECISIONS = new TypeReference<>() {
    };

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private void requireKnownDrugs(List<PrescriptionItemRequest> items) {
        items.stream().map(i -> blankToNull(i.drugId())).filter(Objects::nonNull).distinct().forEach(coding::resolve);
    }

    private StoredDecision findStored(List<PrescriptionItemRow> existing, String drugName, String kind, String matched) {
        return existing.stream().filter(r -> r.drugName().trim().equalsIgnoreCase(drugName.trim()))
                .flatMap(r -> parseDecisions(r.overridesJson()).stream())
                .filter(d -> d.kind().equals(kind) && RxSafetyService.sameMatch(d.matched(), matched)
                        && RxSafetyChecks.reasonLabel(kind, d.reasonCode()) != null)
                .findFirst().orElse(null);
    }

    private RxDecisionView view(StoredDecision d) {
        UUID by = null;
        try {
            by = d.by() == null ? null : UUID.fromString(d.by());
        } catch (IllegalArgumentException ignored) {
            // keep null: the name snapshot is still shown
        }
        return new RxDecisionView(d.kind(), d.reasonCode(), RxSafetyChecks.reasonLabel(d.kind(), d.reasonCode()), d.note(), by,
                d.byName(), d.at() == null ? null : Instant.parse(d.at()));
    }

    private String allergyLabel(List<StoredDecision> decisions) {
        return decisions.stream().filter(d -> RxSafetyChecks.KIND_ALLERGY.equals(d.kind()))
                .map(d -> RxSafetyChecks.reasonLabel(d.kind(), d.reasonCode())).findFirst().orElse(null);
    }

    private List<StoredDecision> parseDecisions(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, DECISIONS);
        } catch (JacksonException e) {
            return List.of();
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException("prescription decision is not serializable", e);
        }
    }

    private void auditDecision(UUID tenantId, UUID staffId, ActorDirectory.Actor actor, String ip, UUID prescriptionId,
                               String drugName, String dosage, String frequency, String duration, StoredDecision d) {
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("drugName", drugName);
        after.put("dosage", dosage);
        after.put("frequency", frequency);
        after.put("duration", duration);
        after.put("tier", d.tier());
        after.put("ruleId", d.ruleId());
        after.put("warningKind", d.kind());
        after.put("matched", d.matched());
        after.put("severity", d.severity());
        after.put("reasonCode", d.reasonCode());
        after.put("reasonLabel", RxSafetyChecks.reasonLabel(d.kind(), d.reasonCode()));
        after.put("note", d.note());
        after.put("decidedAt", d.at());
        String action = switch (d.kind()) {
            case RxSafetyChecks.KIND_ALLERGY -> "prescription.allergy_override";
            case RxSafetyChecks.KIND_PREGNANCY -> "prescription.pregnancy_override";
            case RxInteractionRules.KIND_DDI -> "prescription.interaction_override";
            case RxInteractionRules.KIND_DUPLICATE -> "prescription.duplicate_override";
            default -> "prescription.controlled_acknowledged";
        };
        auditService.record(tenantId, "staff", staffId, actor.name(), actor.role(), ip, action, "prescription", prescriptionId, null, after);
    }

    private void auditWithdrawn(UUID tenantId, UUID staffId, ActorDirectory.Actor actor, String ip, UUID prescriptionId, String drugName,
                                StoredDecision d) {
        auditService.record(tenantId, "staff", staffId, actor.name(), actor.role(), ip, "prescription.warning_decision_withdrawn",
                "prescription", prescriptionId, Map.of("drugName", drugName, "warningKind", d.kind(), "reasonCode", d.reasonCode(),
                        "decidedBy", String.valueOf(d.by()), "decidedAt", String.valueOf(d.at())), null);
    }
}
