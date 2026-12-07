package com.nabd.hms.platform.trial;

import com.google.i18n.phonenumbers.NumberParseException;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.PhoneNumbers;
import com.nabd.hms.common.TrialOtpSender;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.platform.provisioning.TrialProvisioner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ADM-003 (part): public trial sign-up up to a verified mobile. Stores the mobile only as an HMAC, pins the region from the
 * phone's country, refuses a second trial per mobile for 90 days, limits sign-ups per IP, and checks the OTP with an attempt cap.
 * Verify queues the self-serve provisioning job (TrialProvisioner, seed_demo included). PLG-OTP: OTP delivery is the comms-gateway
 * sender, a phone gets 3 codes per 24 h, the captcha check is fail-closed, and the owner's first login is TrialLoginService.
 */
@Service
public class TrialService {

    static final Duration OTP_TTL = Duration.ofMinutes(10);
    static final Duration IP_WINDOW = Duration.ofHours(1);
    static final int IP_LIMIT = 5;
    static final Duration TRIAL_PERIOD = Duration.ofDays(90);
    static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);
    static final int MAX_OTP_ATTEMPTS = 5;
    static final Duration PHONE_WINDOW = Duration.ofHours(24);
    static final int PHONE_LIMIT = 3;
    static final Set<String> EDITIONS = Set.of("clinic", "polyclinic", "pharmacy", "lab");
    static final Set<String> SPECIALTIES = Set.of("dermatology", "dental", "general_practice", "paediatrics");

    record Started(UUID signupId, String otpChannel) {
    }

    record Verified(UUID signupId, UUID jobId, String status, String claimToken) {
    }

    private final TrialRepository repo;
    private final RegionRules regions;
    private final ObjectProvider<TrialOtpSender> sender;
    private final Clock clock;
    private final TrialProvisioner provisioner;
    private final String pepper;
    private final TrialCaptchaVerifier captcha;
    private final SecureRandom random = new SecureRandom();

    TrialService(TrialRepository repo, RegionRules regions, ObjectProvider<TrialOtpSender> sender, Clock clock, TrialProvisioner provisioner,
                 @Value("${app.trial.hash-pepper:}") String pepper, TrialCaptchaVerifier captcha) {
        this.captcha = captcha;
        this.repo = repo;
        this.regions = regions;
        this.sender = sender;
        this.clock = clock;
        this.provisioner = provisioner;
        this.pepper = pepper;
    }

    @Transactional
    Started start(String clinicName, String specialty, String edition, String mobile, String market, boolean consentToContact, String captchaToken, String clientIp) {
        TrialOtpSender otp = sender.getIfAvailable();
        if (pepper.isBlank() || otp == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "trial-signup-unavailable", "Sign-up unavailable", "Trial sign-up is not available right now.");
        }
        captcha.verify(captchaToken, clientIp); // PLG-OTP: fail-closed bot check before anything is stored or sent
        String ed = edition == null || edition.isBlank() ? "clinic" : edition;
        if (!EDITIONS.contains(ed)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Pick an edition from the list.");
        }
        if (!consentToContact || clinicName == null || clinicName.isBlank() || clinicName.length() > 120 || !SPECIALTIES.contains(specialty)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                    "Give a clinic name, a specialty from the list, and agree to be contacted.");
        }
        Instant now = clock.instant();
        String ipHash = hmac("ip:" + clientIp);
        List<Instant> recent = repo.ipAttempts(ipHash, now.minus(IP_WINDOW));
        if (recent.size() >= IP_LIMIT) {
            throw new TrialRateLimitException(Math.max(1, Duration.between(now, recent.get(recent.size() - IP_LIMIT).plus(IP_WINDOW)).toSeconds() + 1));
        }
        String e164 = PhoneNumbers.e164OrNull(mobile, market == null || market.isBlank() ? null : market.trim().toUpperCase(java.util.Locale.ROOT));
        if (e164 == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-mobile", "Invalid mobile", "Enter a valid mobile number.", Map.of("code", "INVALID_MOBILE"));
        }
        String region = regionOf(e164);
        if (market != null && !market.isBlank() && !market.trim().equalsIgnoreCase(region)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "market-mismatch", "Market does not match the mobile", "The mobile number belongs to a different market.",
                    Map.of("code", "MARKET_MISMATCH"));
        }
        String mobileHash = hmac("mobile:" + e164);
        if (repo.verifiedSince(mobileHash, now.minus(TRIAL_PERIOD))) {
            throw new ApiException(HttpStatus.CONFLICT, "trial-exists", "Trial already started", "This mobile already has a trial; sign in to it.", Map.of("code", "TRIAL_EXISTS"));
        }
        if (repo.otpSentSince(mobileHash, now.minus(RESEND_COOLDOWN))) {
            throw new TrialRateLimitException(RESEND_COOLDOWN.toSeconds());
        }
        List<Instant> sends = repo.otpSends(mobileHash, now.minus(PHONE_WINDOW)); // PLG-OTP: 3 codes per mobile per 24 h
        if (sends.size() >= PHONE_LIMIT) {
            throw new TrialRateLimitException(Math.max(1, Duration.between(now, sends.get(sends.size() - PHONE_LIMIT).plus(PHONE_WINDOW)).toSeconds() + 1));
        }
        UUID id = UUID.randomUUID();
        String code = String.format("%06d", random.nextInt(1_000_000));
        repo.insert(id, mobileHash, ipHash, region, region, clinicName.trim(), specialty, ed, hmac("otp:" + id + ":" + code), now);
        otp.send(e164, code, "whatsapp");
        return new Started(id, "whatsapp");
    }

    /** noRollbackFor: a wrong code must still count against the attempt cap. */
    @Transactional(noRollbackFor = ApiException.class)
    Verified verify(UUID signupId, String code) {
        var s = repo.find(signupId).orElseThrow(TrialService::expired);
        Instant now = clock.instant();
        if ("verified".equals(s.status()) || "provisioning".equals(s.status()) || "ready".equals(s.status())) {
            return new Verified(s.id(), s.jobId(), s.status(), null);
        }
        if (!"otp_sent".equals(s.status()) || now.isAfter(s.createdAt().plus(OTP_TTL)) || s.otpAttempts() >= MAX_OTP_ATTEMPTS) {
            repo.markExpired(s.id());
            throw expired();
        }
        boolean ok = code != null && MessageDigest.isEqual(hmac("otp:" + s.id() + ":" + code).getBytes(StandardCharsets.UTF_8), s.otpHash().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            repo.failedAttempt(s.id());
            throw new ApiException(HttpStatus.BAD_REQUEST, "otp-invalid", "Code not correct", "That code is not correct.", Map.of("code", "OTP_INVALID"));
        }
        repo.markVerified(s.id());
        UUID jobId = provisioner.start(s.id(), s.clinicName(), s.region(), s.specialty(), s.edition()); // the region pinned at sign-up, never one from this request
        repo.markProvisioning(s.id(), jobId);
        byte[] raw = new byte[24]; // proves, later, that the browser asking for the owner's login code is the one that verified the OTP
        random.nextBytes(raw);
        String claim = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        repo.setClaimHash(s.id(), hmac("claim:" + s.id() + ":" + claim));
        return new Verified(s.id(), jobId, "provisioning", claim);
    }

    record Status(String status, String step) {
    }

    /** ready once the job is done; "failed" when the job stopped on an error (the visitor is told to contact support, nothing is retried here). */
    @Transactional
    Status status(UUID signupId) {
        var s = repo.find(signupId).orElseThrow(TrialService::expired);
        if (s.jobId() == null || "ready".equals(s.status())) {
            return new Status(s.status(), null);
        }
        var p = provisioner.progress(s.jobId());
        if ("done".equals(p.status())) {
            repo.markReady(s.id());
            return new Status("ready", null);
        }
        return new Status("failed".equals(p.status()) || "rolled_back".equals(p.status()) ? "failed" : "provisioning", p.step());
    }

    /** The region pinned at sign-up: the ISO country of the number, which must be an active region of ours. */
    private String regionOf(String e164) {
        try {
            String iso = PhoneNumberUtil.getInstance().getRegionCodeForNumber(PhoneNumberUtil.getInstance().parse(e164, null));
            if (iso != null && regions.all().stream().anyMatch(r -> r.active() && r.code().equals(iso))) {
                return iso;
            }
        } catch (NumberParseException ignored) {
            // falls through to the same refusal
        }
        throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "market-unsupported", "Market not supported", "Nabd is not available for this mobile number's country yet.",
                Map.of("code", "MARKET_UNSUPPORTED"));
    }

    static ApiException expired() {
        return new ApiException(HttpStatus.GONE, "signup-expired", "Sign-up expired", "This sign-up has expired; start again.", Map.of("code", "SIGNUP_EXPIRED"));
    }

    String hmac(String v) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(v.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
