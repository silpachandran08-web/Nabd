package com.nabd.hms.platform.trial;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TrialOwnerSessions;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/**
 * PLG-OTP (DECISIONS #847): the owner's first login after a self-serve sign-up. Once the clinic is ready, the browser that verified the OTP
 * (it holds the claim token) is handed a one-time code; exchanging it mints the owner's session. The code is random, stored only as an
 * HMAC, valid for 2 minutes, single use, capped at 5 wrong tries and 5 issues per sign-up. Never logged. The owner has no PIN: this
 * session is the sandbox owner's only way in until DECISIONS says otherwise.
 */
@Service
public class TrialLoginService {

    static final Duration CODE_TTL = Duration.ofMinutes(2);
    static final int MAX_ATTEMPTS = 5;
    static final int MAX_ISSUES = 5;

    record Issued(String loginCode, long expiresInSeconds) {
    }

    private final TrialRepository repo;
    private final TrialService trials;
    private final TrialOwnerSessions sessions;
    private final AuditService audit;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    TrialLoginService(TrialRepository repo, TrialService trials, TrialOwnerSessions sessions, AuditService audit, Clock clock) {
        this.repo = repo;
        this.trials = trials;
        this.sessions = sessions;
        this.audit = audit;
        this.clock = clock;
    }

    /** A fresh code for the claiming browser once the sign-up is ready; empty for a wrong claim, a clinic still provisioning, or a login already done. */
    @Transactional
    java.util.Optional<Issued> issue(UUID signupId, String claim) {
        var l = repo.findLogin(signupId).orElse(null);
        if (l == null || claim == null || l.claimHash() == null || !"ready".equals(l.status()) || l.usedAt() != null || l.issues() >= MAX_ISSUES
                || !same(trials.hmac("claim:" + signupId + ":" + claim), l.claimHash()) || repo.refs(signupId).isEmpty()) {
            return java.util.Optional.empty();
        }
        byte[] raw = new byte[24];
        random.nextBytes(raw);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        repo.setLoginCode(signupId, trials.hmac("login:" + signupId + ":" + code), clock.instant().plus(CODE_TTL));
        return java.util.Optional.of(new Issued(code, CODE_TTL.toSeconds()));
    }

    /** noRollbackFor: a wrong code must still count against the attempt cap. Every refusal is the same 401. */
    @Transactional(noRollbackFor = ApiException.class)
    public Object exchange(UUID signupId, String code, String ip, String device, String userAgent) {
        Instant now = clock.instant();
        var l = repo.findLogin(signupId).orElseThrow(TrialLoginService::refused);
        if (l.codeHash() == null || l.usedAt() != null || l.expiresAt() == null || now.isAfter(l.expiresAt())) {
            throw refused();
        }
        if (l.attempts() >= MAX_ATTEMPTS) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "rate-limited", "Too many attempts", "Too many wrong codes; start the sign-in again.", Map.of("code", "LOGIN_CODE_LOCKED"));
        }
        if (code == null || !same(trials.hmac("login:" + signupId + ":" + code), l.codeHash())) {
            repo.failedLogin(signupId);
            throw refused();
        }
        var refs = repo.refs(signupId).orElseThrow(TrialLoginService::refused);
        repo.consumeLoginCode(signupId, now); // single use: gone before the session is minted
        Object session = sessions.enter(refs.ownerId(), refs.tenantId(), ip, device, userAgent);
        audit.record(refs.tenantId(), "system", null, "Trial sign-up", "System", ip, "trial.owner_first_login", "trial_signup", signupId, null, Map.of("signupId", signupId.toString()));
        return session;
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static ApiException refused() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "login-code-invalid", "Code not valid", "That sign-in code is not valid or has expired.", Map.of("code", "LOGIN_CODE_INVALID"));
    }
}
