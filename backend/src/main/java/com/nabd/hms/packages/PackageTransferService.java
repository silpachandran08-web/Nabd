package com.nabd.hms.packages;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.WhatsAppOtpSender;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.packages.PackageModels.InstanceItemRow;
import com.nabd.hms.packages.PackageModels.InstanceRow;
import com.nabd.hms.packages.PackageTransferRepository.Transfer;
import com.nabd.hms.packages.dto.PackageTransferDtos.ConfirmResponse;
import com.nabd.hms.packages.dto.PackageTransferDtos.TransferResponse;
import com.nabd.hms.patient.api.FamilyLinks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * FIN-029: the remaining sessions of one package instance move to a family-linked patient, once, after the holder's own
 * one-time code. The code is bound to the transfer (and so to the instance), stored only as a salted hash, never logged or
 * returned, used once, expires in five minutes and dies after five wrong tries. Validity, price paid and the invoice do not change.
 * Tenant: the request's transaction is already bound; nothing here sets it.
 */
@Service
public class PackageTransferService {

    private static final Logger log = LoggerFactory.getLogger(PackageTransferService.class);
    private static final Duration OTP_TTL = Duration.ofMinutes(5);
    private static final int MAX_ATTEMPTS = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final PackageRepository repo;
    private final PackageTransferRepository transfers;
    private final PackagePlanRepository plans;
    private final FamilyLinks family;
    private final WhatsAppOtpSender sender;
    private final ClinicClock clock;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;

    PackageTransferService(PackageRepository repo, PackageTransferRepository transfers, PackagePlanRepository plans, FamilyLinks family,
                           WhatsAppOtpSender sender, ClinicClock clock, ActorDirectory actors, AuditService audit, EventPublisher events) {
        this.repo = repo;
        this.transfers = transfers;
        this.plans = plans;
        this.family = family;
        this.sender = sender;
        this.clock = clock;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
    }

    @Transactional
    public TransferResponse request(UUID tenantId, UUID staffId, UUID instanceId, UUID recipientId) {
        if (!repo.lockInstance(tenantId, instanceId)) {
            throw ApiException.notFound();
        }
        InstanceRow instance = repo.findInstance(tenantId, instanceId).orElseThrow(ApiException::notFound);
        if (repo.transferCount(tenantId, instanceId) >= 1) {
            throw new ApiException(HttpStatus.CONFLICT, "transfer-limit", "Already transferred",
                    "This package has already been transferred once and cannot be transferred again.", Map.of("code", "TRANSFER_LIMIT"));
        }
        requireMovable(tenantId, instance);
        List<InstanceItemRow> items = repo.listInstanceItems(tenantId, instanceId);
        if (items.stream().mapToInt(i -> i.quantityTotal() - i.quantityConsumed()).sum() < 1) {
            throw new ApiException(HttpStatus.CONFLICT, "no-sessions-remaining", "No sessions remaining", "Every session has been used.");
        }
        if (!family.linked(instance.patientId(), recipientId)) { // also false for an unknown, inactive or the same patient: one answer for all
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "not-family-linked", "Not a linked family member",
                    "Sessions can only be transferred to a patient linked to the holder as family.", Map.of("code", "NOT_FAMILY_LINKED"));
        }
        String phone = family.contactPhone(instance.patientId()).orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT,
                "no-contact-number", "No number for the code", "The holder has no mobile number on file to send the code to.",
                Map.of("code", "NO_CONTACT_NUMBER")));
        transfers.cancelPending(tenantId, instanceId);
        UUID transferId = UUID.randomUUID();
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        Instant expires = clock.now().plus(OTP_TTL);
        transfers.insert(transferId, tenantId, instanceId, instance.patientId(), recipientId, hash(transferId, code), expires, staffId);
        record(tenantId, staffId, "packages.transfer_requested", instanceId, null, Map.of("transferId", transferId, "toPatientId", recipientId));
        try {
            // shortcut: sent inside the request transaction so a failed send leaves no open transfer; move after commit if the gateway gets slow
            sender.send(phone, code);
        } catch (RuntimeException e) {
            log.warn("package transfer code delivery failed");
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "otp-send-failed", "Code not sent", "We could not send the code. Try again in a moment.");
        }
        return new TransferResponse(transferId, mask(phone));
    }

    /** Wrong codes and expiry change the row, so those exceptions must not roll the attempt count back. */
    @Transactional(noRollbackFor = ApiException.class)
    public ConfirmResponse confirm(UUID tenantId, UUID staffId, UUID transferId, String otp) {
        Transfer t = transfers.find(tenantId, transferId).orElseThrow(ApiException::notFound);
        if (!repo.lockInstance(tenantId, t.instanceId())) {
            throw ApiException.notFound();
        }
        t = transfers.find(tenantId, transferId).orElseThrow(ApiException::notFound); // re-read under the lock
        if ("completed".equals(t.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "transfer-completed", "Already transferred", "This transfer is already done.", Map.of("code", "TRANSFER_COMPLETED"));
        }
        if (!"pending_otp".equals(t.status()) || !clock.now().isBefore(t.otpExpiresAt()) || t.otpAttempts() >= MAX_ATTEMPTS) {
            transfers.expire(tenantId, transferId);
            throw expired();
        }
        boolean ok = MessageDigest.isEqual(hash(transferId, otp).getBytes(StandardCharsets.UTF_8), t.otpRef().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            if (transfers.addAttempt(tenantId, transferId) >= MAX_ATTEMPTS) {
                transfers.expire(tenantId, transferId);
            }
            throw new ApiException(HttpStatus.UNAUTHORIZED, "otp-invalid", "Code not correct", "That code is not correct.", Map.of("code", "OTP_INVALID"));
        }
        InstanceRow instance = repo.findInstance(tenantId, t.instanceId()).orElseThrow(ApiException::notFound);
        if (!instance.patientId().equals(t.fromPatientId()) || repo.transferCount(tenantId, t.instanceId()) >= 1) {
            throw new ApiException(HttpStatus.CONFLICT, "transfer-limit", "Already transferred",
                    "This package has already been transferred once and cannot be transferred again.", Map.of("code", "TRANSFER_LIMIT"));
        }
        requireMovable(tenantId, instance);
        if (!family.linked(t.fromPatientId(), t.toPatientId())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "not-family-linked", "Not a linked family member",
                    "The family link no longer holds.", Map.of("code", "NOT_FAMILY_LINKED"));
        }
        if (!transfers.complete(tenantId, transferId) || repo.reassign(tenantId, t.instanceId(), t.toPatientId()) != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "transfer-limit", "Already transferred", "This package was already transferred.", Map.of("code", "TRANSFER_LIMIT"));
        }
        repo.insertEvent(tenantId, t.instanceId(), "transferred", "Remaining sessions moved to a linked family member", null, staffId);
        record(tenantId, staffId, "packages.transfer_confirmed", t.instanceId(),
                Map.of("patientId", t.fromPatientId()), Map.of("patientId", t.toPatientId(), "transferId", transferId));
        events.publish(tenantId, DomainEventType.PACKAGE_INSTANCE_TRANSFERRED, t.instanceId(), Map.of("instanceId", t.instanceId(),
                "fromPatientRef", t.fromPatientId(), "toPatientRef", t.toPatientId()));
        return new ConfirmResponse(t.toPatientId());
    }

    /** The desk's recipient picker: the holder's linked family, never raw ids typed by hand. */
    @Transactional(readOnly = true)
    public List<FamilyLinks.Member> candidates(UUID tenantId, UUID instanceId) {
        InstanceRow instance = repo.findInstance(tenantId, instanceId).orElseThrow(ApiException::notFound);
        return family.members(instance.patientId());
    }

    private void requireMovable(UUID tenantId, InstanceRow instance) {
        String status = PackageInstanceService.effectiveStatus(instance, clock.today(tenantId));
        if (!"active".equals(status) && !"grace".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "instance-not-active", "Package not active", "This package is " + status + ".", Map.of("code", "INSTANCE_NOT_ACTIVE"));
        }
        if (repo.hasPendingRefund(tenantId, instance.id())) {
            throw new ApiException(HttpStatus.CONFLICT, "refund-pending", "Refund pending", "A refund is awaiting approval for this package.");
        }
        var plan = plans.findPlan(tenantId, instance.id());
        if (plan.isPresent() && plans.listInstalments(tenantId, plan.get().id()).stream().anyMatch(i -> !"paid".equals(i.status()))) {
            throw new ApiException(HttpStatus.CONFLICT, "instalments-open", "Instalments still open", "Finish paying the instalment plan first.");
        }
    }

    private static ApiException expired() {
        return new ApiException(HttpStatus.GONE, "otp-expired", "Code expired", "That code has expired. Ask for a new one.", Map.of("code", "OTP_EXPIRED"));
    }

    private static String hash(UUID transferId, String code) {
        return OpaqueTokens.sha256Hex(transferId + ":" + code);
    }

    static String mask(String phone) {
        String digits = phone.replaceAll("[^0-9]", "");
        return "******" + (digits.length() <= 4 ? digits : digits.substring(digits.length() - 4));
    }

    private void record(UUID tenantId, UUID staffId, String action, UUID instanceId, Object before, Object after) {
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, action, "package_instance", instanceId, before, after);
    }
}
