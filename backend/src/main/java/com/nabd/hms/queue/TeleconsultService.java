package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.iam.api.ServiceIdentity;
import com.nabd.hms.iam.api.StaffLicenceSync;
import com.nabd.hms.organization.api.ChargeCatalogue;
import com.nabd.hms.organization.api.Entitlements;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.patient.api.ProxyAccess;
import com.nabd.hms.queue.dto.AppointmentResponse;
import com.nabd.hms.queue.dto.AppointmentWriteRequest;
import com.nabd.hms.shared.booking.BookingDepositPort;
import com.nabd.hms.shared.booking.TeleconsultPayments;
import com.nabd.hms.shared.money.Money;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * CLN-058: prepaid video consultations. The clinic switches the feature on (off by default, the owner acknowledges the telemedicine
 * obligations), each doctor gets a fee (a price-master charge code) and a duration, and a patient on WhatsApp books a slot that is HELD for
 * 15 minutes while a payment link is open. Payment turns the hold into a booked visit (class teleconsult); no payment releases the slot.
 * The joining link is requested only for a paid visit, and delivered 10 minutes before the start. Messages are sent by a job, never inside
 * the payment or the release transaction, so a missing template cannot undo either.
 * shortcut: the hold length (15) and the link lead (10) are constants from the story, not clinic settings; make them policies if clinics ask.
 */
@Service
class TeleconsultService implements TeleconsultPayments {

    private static final Logger log = LoggerFactory.getLogger(TeleconsultService.class);
    static final Duration HOLD = Duration.ofMinutes(15);
    static final Duration JOIN_LEAD = Duration.ofMinutes(10);
    /** The obligations text the owner acknowledges is versioned: a changed text is a new version and asks again. */
    static final String ACK_VERSION = "tele-obligations-v1";
    static final String CLASS = "teleconsult";

    @io.swagger.v3.oas.annotations.media.Schema(name = "TeleconsultSettingsView")
    record TenantView(boolean enabled, boolean entitled, Instant acknowledgedAt, String ackVersion, String requiredAckVersion, List<DoctorView> doctors) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "TeleconsultDoctorView")
    record DoctorView(UUID doctorId, String name, boolean enabled, String feeChargeCode, BigDecimal feeAmount, Integer slotMinutes) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "InternalTeleconsultOffer")
    record Offered(UUID doctorId, String name, long feeMinor, String currency, int slotMinutes) {
    }

    private record Held(UUID appointmentId, UUID patientId, long feeMinor, Instant holdUntil, Instant start) {
    }

    private final TeleconsultRepository repo;
    private final TenantScope scope;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final Entitlements entitlements;
    private final ChargeCatalogue charges;
    private final RegionRules regions;
    private final AppointmentService appointments;
    private final PatientRefs patientRefs;
    private final ProxyAccess proxy;
    private final StaffLicenceSync staffSync;
    private final ScheduleRepository schedule;
    private final BookingDepositPort deposits;
    private final NotificationPort notifications;
    private final ObjectProvider<TeleconsultVideo> video;

    TeleconsultService(TeleconsultRepository repo, TenantScope scope, TenantContext tenantContext, ClinicClock clock, AuditService audit,
                       ActorDirectory actors, Entitlements entitlements, ChargeCatalogue charges, RegionRules regions, AppointmentService appointments,
                       PatientRefs patientRefs, ProxyAccess proxy, StaffLicenceSync staffSync, ScheduleRepository schedule, BookingDepositPort deposits,
                       NotificationPort notifications, ObjectProvider<TeleconsultVideo> video) {
        this.repo = repo;
        this.scope = scope;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.entitlements = entitlements;
        this.charges = charges;
        this.regions = regions;
        this.appointments = appointments;
        this.patientRefs = patientRefs;
        this.proxy = proxy;
        this.staffSync = staffSync;
        this.schedule = schedule;
        this.deposits = deposits;
        this.notifications = notifications;
        this.video = video;
    }

    // ---- staff: the clinic switch and the doctors' fees ---------------------------------------------------------------

    @Transactional(readOnly = true)
    public TenantView view() {
        UUID tenantId = tenantContext.current();
        var ts = repo.tenantSettings(tenantId);
        Map<UUID, TeleconsultRepository.DoctorSettings> byDoctor = new LinkedHashMap<>();
        repo.allDoctorSettings(tenantId).forEach(d -> byDoctor.put(d.staffId(), d));
        var names = actors.findActors(tenantId, schedule.doctorsWithHours(tenantId));
        List<DoctorView> doctors = new ArrayList<>();
        names.values().stream().sorted(java.util.Comparator.comparing(ActorDirectory.Actor::name)).forEach(a -> {
            var d = byDoctor.get(a.id());
            doctors.add(new DoctorView(a.id(), a.name(), d != null && d.enabled(), d == null ? null : d.feeChargeCode(),
                    d == null || d.feeChargeCode() == null ? null : charges.activeByCode(d.feeChargeCode()).map(ChargeCatalogue.Charge::baseAmount).orElse(null),
                    d == null ? null : d.slotMinutes()));
        });
        return new TenantView(ts.map(TeleconsultRepository.TenantSettings::enabled).orElse(false), entitlements.has("teleconsult"),
                ts.map(TeleconsultRepository.TenantSettings::acknowledgedAt).orElse(null), ts.map(TeleconsultRepository.TenantSettings::ackVersion).orElse(null),
                ACK_VERSION, doctors);
    }

    /** Owner only (the same built-in-role rule as the booking deposit): the acknowledgement is theirs, and is audited with its version. */
    @Transactional
    public TenantView setEnabled(boolean enabled, boolean acknowledged, UUID actorId, String ip) {
        UUID tenantId = tenantContext.current();
        var actor = actors.findActor(tenantId, actorId).filter(a -> "Owner".equals(a.role()))
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "NOT_OWNER", "Owner only", "Only the clinic owner can switch video consultations on or off."));
        if (enabled && !acknowledged) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "ack-required", "Acknowledgement required",
                    "Confirm that you have read the telemedicine obligations before switching video consultations on.", Map.of("code", "ACK_REQUIRED"));
        }
        boolean before = repo.tenantSettings(tenantId).map(TeleconsultRepository.TenantSettings::enabled).orElse(false);
        repo.upsertTenant(tenantId, enabled, actorId, clock.now(), ACK_VERSION);
        audit.record(tenantId, "staff", actorId, actor.name(), actor.role(), ip, "teleconsult.clinic_switch_changed", "tenant", tenantId,
                Map.of("enabled", before), enabled ? Map.of("enabled", true, "acknowledged", true, "ackVersion", ACK_VERSION) : Map.of("enabled", false));
        return view();
    }

    /** Idempotent: the same body twice leaves the same row. 422 when the fee code is not an active price-master head or the duration is outside 5-120 minutes. */
    @Transactional
    public DoctorView putDoctor(UUID doctorId, boolean enabled, String feeChargeCode, Integer slotMinutes, UUID actorId, String ip) {
        UUID tenantId = tenantContext.current();
        var doc = actors.findActor(tenantId, doctorId).filter(a -> a.clinician() || schedule.doctorsWithHours(tenantId).contains(doctorId))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The requested resource was not found."));
        BigDecimal fee = null;
        if (enabled || feeChargeCode != null) {
            if (feeChargeCode == null || feeChargeCode.isBlank()) {
                throw invalid("Choose the price-list charge that is this doctor's video consultation fee.");
            }
            fee = charges.activeByCode(feeChargeCode).map(ChargeCatalogue.Charge::baseAmount).orElseThrow(() ->
                    invalid("That charge code is not an active item of the price list."));
            if (fee.signum() <= 0) throw invalid("The fee must be above zero.");
        }
        if (enabled && (slotMinutes == null || slotMinutes < 5 || slotMinutes > 120)) {
            throw invalid("A video consultation lasts from 5 to 120 minutes.");
        }
        var before = repo.doctorSettings(tenantId, doctorId).orElse(null);
        repo.upsertDoctor(tenantId, doctorId, enabled, feeChargeCode, slotMinutes, actorId, clock.now());
        var who = actors.findActor(tenantId, actorId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", actorId, who[0], who[1], ip, "teleconsult.doctor_settings_changed", "staff", doctorId,
                before == null ? Map.of() : Map.of("enabled", before.enabled(), "feeChargeCode", String.valueOf(before.feeChargeCode()), "slotMinutes", String.valueOf(before.slotMinutes())),
                Map.of("enabled", enabled, "feeChargeCode", String.valueOf(feeChargeCode), "slotMinutes", String.valueOf(slotMinutes)));
        return new DoctorView(doctorId, doc.name(), enabled, feeChargeCode, fee, slotMinutes);
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "out-of-range", "Out of range", detail);
    }

    // ---- patient edge: what to offer, and the held booking ---------------------------------------------------------------

    /** Video is offered only when the plan has it, the owner switched it on, and the doctor is enabled with a priced fee; otherwise the list is empty and the bot shows no video option. */
    List<Offered> offered(UUID tid) {
        return scope.run(tid, () -> offeredInTx(tid));
    }

    @Transactional(propagation = Propagation.MANDATORY) // marker: always called inside the caller's tenant transaction
    private List<Offered> offeredInTx(UUID tid) {
        if (!entitlements.hasFor(tid, "teleconsult") || !repo.tenantSettings(tid).map(TeleconsultRepository.TenantSettings::enabled).orElse(false)) return List.of();
        var hidden = staffSync.hiddenFromOnlineBooking(); // a lapsed licence is not offered online
        List<TeleconsultRepository.DoctorSettings> on = repo.enabledDoctors(tid).stream().filter(d -> !hidden.contains(d.staffId())).toList();
        if (on.isEmpty()) return List.of();
        var names = actors.findActors(tid, on.stream().map(TeleconsultRepository.DoctorSettings::staffId).toList());
        String currency = regions.region(clock.region(tid)).currency();
        List<Offered> out = new ArrayList<>();
        for (var d : on) {
            var name = names.get(d.staffId());
            var fee = d.feeChargeCode() == null ? Optional.<ChargeCatalogue.Charge>empty() : charges.activeByCode(d.feeChargeCode());
            if (name == null || fee.isEmpty() || d.slotMinutes() == null) continue;
            out.add(new Offered(d.staffId(), name.name(), Money.of(fee.get().baseAmount(), currency).amountMinor(), currency, d.slotMinutes()));
        }
        out.sort(java.util.Comparator.comparing(Offered::name));
        return out;
    }

    /**
     * Holds the slot, then asks billing for the fee link OUTSIDE any transaction (it calls the gateway). When the link cannot be made the hold
     * is released at once, so a patient is never left on a slot nobody can pay for. 409 SLOT_TAKEN comes from the same database constraint as any booking.
     */
    Map<String, Object> book(UUID tid, ServiceIdentity edge, String patientRef, UUID doctorId, Instant start, String actedByRef) {
        Held h = scope.run(tid, () -> hold(tid, edge, patientRef, doctorId, start, actedByRef));
        BookingDepositPort.Offer offer;
        try {
            offer = deposits.offerFee(tid, h.appointmentId(), h.patientId(), h.feeMinor(), h.holdUntil()).orElse(null);
        } catch (RuntimeException e) {
            release(tid, h.appointmentId());
            log.warn("teleconsult payment link failed; hold released: {}", e.getClass().getName()); // log-phi-ok: exception class and appointment id
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "payment-unavailable", "Payment unavailable", "The payment link could not be made. Please try again in a moment.");
        }
        if (offer == null) {
            release(tid, h.appointmentId());
            throw new ApiException(HttpStatus.CONFLICT, "gateway-not-connected", "Payments not set up",
                    "This clinic cannot take online payments yet, so video consultations cannot be booked on WhatsApp.", Map.of("code", "GATEWAY_NOT_CONNECTED"));
        }
        scope.run(tid, () -> repo.setIntent(tid, h.appointmentId(), offer.intentId()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appointmentId", h.appointmentId());
        out.put("status", "held");
        out.put("holdExpiresAt", h.holdUntil());
        out.put("paymentLinkId", offer.intentId());
        out.put("paymentUrl", offer.url());
        out.put("amountMinor", offer.amountMinor());
        out.put("currency", offer.currency());
        return out;
    }

    @Transactional(propagation = Propagation.MANDATORY) // marker: always called inside the caller's tenant transaction
    private Held hold(UUID tid, ServiceIdentity edge, String patientRef, UUID doctorId, Instant start, String actedByRef) {
        UUID patientId = patientRefs.patientIdFor(patientRef).orElseThrow(TeleconsultService::notOwner);
        Offered o = offeredInTx(tid).stream().filter(x -> x.doctorId().equals(doctorId)).findFirst().orElseThrow(() ->
                new ApiException(HttpStatus.CONFLICT, "teleconsult-not-offered", "Video consultation not available",
                        "This clinic or doctor does not offer video consultations right now.", Map.of("code", "TELECONSULT_NOT_OFFERED")));
        var by = actedByRef == null ? null : proxy.resolve(actedByRef, patientId);
        AppointmentResponse a = appointments.book(tid, null, new AppointmentWriteRequest(patientId, doctorId, start, false,
                by == null ? null : by.patientId(), by == null ? null : by.relation()));
        Instant until = clock.now().plus(HOLD);
        try {
            repo.stampHold(tid, a.id(), start.plus(Duration.ofMinutes(o.slotMinutes())), until);
        } catch (DataIntegrityViolationException | org.springframework.dao.PessimisticLockingFailureException e) { // the video duration runs into the next booking
            throw SlotValidator.slotTakenOrRethrow(e);
        }
        repo.insertVisit(tid, a.id(), patientId, doctorId, start, o.feeMinor(), o.currency());
        audit.record(tid, "system", null, InternalSchedulingService.ACTOR, edge.serviceId(), null, "teleconsult.hold_created", "appointment", a.id(), null,
                Map.of("holdMinutes", HOLD.toMinutes(), "feeMinor", o.feeMinor(), "patientRef", patientRef));
        return new Held(a.id(), patientId, o.feeMinor(), until, start);
    }

    private void release(UUID tid, UUID appointmentId) {
        scope.run(tid, () -> {
            if (repo.markExpired(tid, appointmentId, clock.now()) == 1) {
                appointments.releaseHold(tid, appointmentId);
                repo.markExpiredNotified(tid, appointmentId, clock.now()); // the patient was never told anything about this hold: no "expired" notice
            }
        });
    }

    private static ApiException notOwner() { // an unknown reference answers like a foreign one: no way to probe which references exist
        return new ApiException(HttpStatus.FORBIDDEN, "not-your-appointment", "Not your appointment", "That reference does not belong to this patient.");
    }

    // ---- payment: hold -> booked -------------------------------------------------------------------------------------------

    /** Runs in billing's payment transaction. Only state changes here; the confirmation and the link request are the job's. */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void paid(UUID tenantId, UUID appointmentId) {
        if (repo.markPaid(tenantId, appointmentId, clock.now()) == 1) {
            repo.clearHold(tenantId, appointmentId);
            audit.record(tenantId, "system", null, "Payment gateway", "System", null, "teleconsult.paid", "appointment", appointmentId, null, Map.of("state", "paid"));
        } else if ("expired".equals(repo.state(tenantId, appointmentId).orElse(null))) {
            // The slot was already released. The money sits as a held advance (same as a deposit); the clinic refunds or re-books by hand.
            audit.record(tenantId, "system", null, "Payment gateway", "System", null, "teleconsult.paid_after_release", "appointment", appointmentId, null, Map.of("state", "expired"));
        }
    }

    // ---- jobs: expiry and notices --------------------------------------------------------------------------------------------

    /** Releases the holds that ran out, then sends the notices. Returns how many holds were released. */
    int sweep(UUID tid) {
        int released = scope.run(tid, () -> {
            int n = 0;
            for (UUID id : repo.dueHolds(tid, clock.now())) {
                if (repo.markExpired(tid, id, clock.now()) == 1) { // 0: paid in the same instant, the payment wins
                    appointments.releaseHold(tid, id);
                    audit.record(tid, "system", null, "Teleconsult hold", "System", null, "teleconsult.hold_expired", "appointment", id, null, Map.of("state", "expired"));
                    n++;
                }
            }
            for (UUID id : repo.cancelledHolds(tid)) { // staff cancelled the held slot: nothing to release and nothing to tell
                if (repo.markExpired(tid, id, clock.now()) == 1) repo.markExpiredNotified(tid, id, clock.now());
            }
            return n;
        });
        notifyPaid(tid);
        notifyExpired(tid);
        return released;
    }

    private void notifyPaid(UUID tid) {
        for (var v : scope.run(tid, () -> repo.paidUnnotified(tid))) {
            // payment-before-link: a visit is listed here only when its state is 'paid'; the partner is asked now, outside any transaction
            Optional<String> url = video.getIfAvailable() == null ? Optional.empty() : video.getIfAvailable().joinUrl(tid, v.appointmentId(), v.startsAt());
            try {
                scope.run(tid, () -> {
                    ZoneIdFormats f = ZoneIdFormats.of(clock.zone(tid));
                    notifications.request(new NotificationRequest(NotificationPurpose.TELECONSULT_CONFIRMED, "appointment", v.appointmentId(), v.patientId(), null, null,
                            List.of(f.date(v.startsAt()), f.time(v.startsAt())), null, null, null, "tele-confirm-" + v.appointmentId()));
                    if (url.isPresent()) {
                        Instant notBefore = v.startsAt().minus(JOIN_LEAD);
                        notifications.request(new NotificationRequest(NotificationPurpose.TELECONSULT_JOIN, "appointment", v.appointmentId(), v.patientId(), null, null,
                                List.of(f.time(v.startsAt()), url.get()), null, notBefore.isAfter(clock.now()) ? notBefore : null, v.startsAt(), "tele-join-" + v.appointmentId()));
                    } else {
                        audit.record(tid, "system", null, "Teleconsult", "System", null, "teleconsult.join_link_unavailable", "appointment", v.appointmentId(), null, Map.of("reason", "no video partner"));
                    }
                    repo.markConfirmNotified(tid, v.appointmentId(), clock.now(), url.isPresent());
                });
            } catch (RuntimeException e) { // e.g. TEMPLATE_NOT_SENDABLE or no consent: record it and stop retrying this visit
                log.warn("teleconsult confirmation not sent for {}: {}", v.appointmentId(), e.getClass().getName()); // log-phi-ok: exception class and appointment id
                scope.run(tid, () -> {
                    audit.record(tid, "system", null, "Teleconsult", "System", null, "teleconsult.notice_not_sent", "appointment", v.appointmentId(), null, Map.of("notice", "confirmed"));
                    repo.markConfirmNotified(tid, v.appointmentId(), clock.now(), false);
                });
            }
        }
    }

    private void notifyExpired(UUID tid) {
        for (var v : scope.run(tid, () -> repo.expiredUnnotified(tid))) {
            try {
                scope.run(tid, () -> {
                    notifications.request(new NotificationRequest(NotificationPurpose.TELECONSULT_HOLD_EXPIRED, "appointment", v.appointmentId(), v.patientId(), null, null,
                            List.of(), null, null, null, "tele-expired-" + v.appointmentId()));
                    repo.markExpiredNotified(tid, v.appointmentId(), clock.now());
                });
            } catch (RuntimeException e) {
                log.warn("teleconsult expiry notice not sent for {}: {}", v.appointmentId(), e.getClass().getName()); // log-phi-ok: exception class and appointment id
                scope.run(tid, () -> {
                    audit.record(tid, "system", null, "Teleconsult", "System", null, "teleconsult.notice_not_sent", "appointment", v.appointmentId(), null, Map.of("notice", "expired"));
                    repo.markExpiredNotified(tid, v.appointmentId(), clock.now());
                });
            }
        }
    }

    /** Clinic-local labels for the English templates (a date like "12 Mar" and a time like "10:30"). */
    private record ZoneIdFormats(java.time.ZoneId zone) {
        static ZoneIdFormats of(java.time.ZoneId z) {
            return new ZoneIdFormats(z);
        }

        String date(Instant at) {
            return DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH).withZone(zone).format(at);
        }

        String time(Instant at) {
            return DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH).withZone(zone).format(at);
        }
    }
}
