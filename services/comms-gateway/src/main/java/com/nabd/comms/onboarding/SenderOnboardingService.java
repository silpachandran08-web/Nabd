package com.nabd.comms.onboarding;

import com.nabd.comms.onboarding.MetaGraph.MetaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * COM-017: a clinic connects its own WhatsApp number. {@link #start} exchanges Meta's Embedded Signup code, seals the business token in the
 * vault (the row keeps only the reference), creates the TENANT sender as 'pending' and runs the remaining Graph steps (register the number,
 * subscribe the WABA webhooks, submit the catalogue templates). Each finished step is recorded, so {@link #advance} resumes a half-done sender
 * and every step is safe to repeat (idempotent by phone_number_id). The sender is 'verifying' when all steps are done and 'active' when Meta
 * has approved the display name ({@link #poll}); until then senders for this clinic resolve to the shared Nabd number (SenderSelector).
 * Nothing here logs, returns or stores a token, a code or a PIN anywhere but the vault.
 */
public class SenderOnboardingService {

    private static final Logger log = LoggerFactory.getLogger(SenderOnboardingService.class);
    static final Pattern META_ID = Pattern.compile("^[0-9]{5,24}$");
    static final List<String> STEPS = List.of("token_stored", "registered", "subscribed", "templates_submitted");
    static final Set<String> NAME_OK = Set.of("APPROVED", "AVAILABLE_WITHOUT_REVIEW");
    static final Set<String> NAME_BAD = Set.of("DECLINED", "EXPIRED");
    private static final Pattern TEMPLATE_NAME = Pattern.compile("^[a-z0-9_]{1,512}$");

    public record Request(UUID tenantId, String code, String phoneNumberId, String wabaId, List<MetaGraph.Template> templates) {}

    public record Result(UUID senderAccountId, String status) {}

    public record View(UUID id, String kind, String displayPhone, String displayName, String status, String verificationStatus, String displayNameStatus,
                       String qualityRating, String tier, int templatesSubmitted, int templatesTotal, Instant onboardingStartedAt, Instant activatedAt) {}

    /** The refusals the internal API maps to HTTP statuses. */
    public static class OnboardingException extends RuntimeException {
        private final String code;

        public OnboardingException(String code) {
            super(code);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final MetaGraph meta;
    private final SenderTokenVault vault;
    private final SenderActivatedEvents events;
    private final Clock clock;
    private final String region;
    private final SecureRandom random = new SecureRandom();
    private final SenderSwitchover switchover;

    public SenderOnboardingService(JdbcTemplate jdbc, TransactionTemplate tx, MetaGraph meta, SenderTokenVault vault, SenderActivatedEvents events, Clock clock,
                                   String region) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.meta = meta;
        this.vault = vault;
        this.events = events;
        this.clock = clock;
        this.region = region;
        this.switchover = new SenderSwitchover(jdbc);
    }

    // ---------------------------------------------------------------- the owner's request

    public Result start(Request r) {
        if (r.code() == null || r.code().isBlank() || r.code().length() > 2048 || r.phoneNumberId() == null || !META_ID.matcher(r.phoneNumberId()).matches()
                || r.wabaId() == null || !META_ID.matcher(r.wabaId()).matches()) {
            throw new OnboardingException("INVALID_REQUEST");
        }
        List<MetaGraph.Template> templates = r.templates() == null ? List.of() : r.templates();
        for (MetaGraph.Template t : templates) {
            if (t.name() == null || !TEMPLATE_NAME.matcher(t.name()).matches() || t.language() == null || t.language().length() > 10 || t.body() == null
                    || t.body().isBlank() || !Set.of("UTILITY", "MARKETING", "AUTHENTICATION").contains(t.category())) {
                throw new OnboardingException("INVALID_REQUEST");
            }
        }
        // 1. an existing live number of this clinic: the same number is a replay (nothing exchanged twice), another one is refused
        Result existing = tx.execute(st -> {
            tenant(r.tenantId());
            return jdbc.queryForList("SELECT id, phone_number_id, status FROM sender_accounts WHERE tenant_id = ? AND kind = 'TENANT' AND status <> 'disabled'", r.tenantId())
                    .stream().findFirst().map(m -> {
                        if (!r.phoneNumberId().equals(m.get("phone_number_id"))) {
                            throw new OnboardingException("SENDER_EXISTS");
                        }
                        return new Result((UUID) m.get("id"), (String) m.get("status"));
                    }).orElse(null);
        });
        if (existing != null) {
            return existing;
        }
        // 2. the single-use code becomes the business token (no row, no secret exists yet, so a refusal leaves nothing behind)
        String token;
        try {
            token = meta.exchangeCode(r.code());
        } catch (MetaException e) {
            throw new OnboardingException(e.permanent() ? "META_CODE_INVALID" : "META_UNAVAILABLE");
        }
        // 3. sender row + sealed token + queued templates in one transaction
        UUID id = UUID.randomUUID();
        try {
            tx.executeWithoutResult(st -> {
                tenant(r.tenantId());
                jdbc.update("INSERT INTO sender_accounts (id, tenant_id, kind, provider, waba_id, phone_number_id, access_token_ref, status, region, onboarding_step, "
                                + "onboarding_started_at, entitlement_checked_at) VALUES (?,?,'TENANT','meta_cloud',?,?,?,'pending',?,'token_stored',?,?)",
                        id, r.tenantId(), r.wabaId(), r.phoneNumberId(), SenderTokenVault.tokenRef(id), region, now(), now());
                vault.put(id, SenderTokenVault.tokenRef(id), token);
                for (MetaGraph.Template t : templates) {
                    jdbc.update("INSERT INTO sender_template_submissions (sender_account_id, tenant_id, name, language, category, body_text) VALUES (?,?,?,?,?,?) "
                            + "ON CONFLICT DO NOTHING", id, r.tenantId(), t.name(), t.language(), t.category(), t.body());
                }
            });
        } catch (DuplicateKeyException e) { // another clinic holds this number, or a concurrent request of this clinic won
            throw new OnboardingException("SENDER_EXISTS");
        }
        // 4. the rest of the Graph steps; a transient failure leaves the sender 'pending' for the job to finish
        return new Result(id, advance(id));
    }

    // ---------------------------------------------------------------- resumable steps (the job and start)

    /** Runs every step not yet recorded; returns the sender's status afterwards. Never throws for a Meta failure (it is retried by the job). */
    public String advance(UUID senderId) {
        Row s = load(senderId);
        if (s == null || !"pending".equals(s.status) || s.step == null) {
            return s == null ? "disabled" : s.status;
        }
        String token = vault.get(s.tokenRef);
        try {
            if (STEPS.indexOf(s.step) < STEPS.indexOf("registered")) {
                String pin = pin(senderId);
                meta.registerPhone(token, s.phoneNumberId, pin);
                step(senderId, "registered");
            }
            if (STEPS.indexOf(load(senderId).step) < STEPS.indexOf("subscribed")) {
                meta.subscribeApp(token, s.wabaId);
                step(senderId, "subscribed");
            }
            submitTemplates(senderId, s.wabaId, token);
            step(senderId, "templates_submitted");
            MetaGraph.PhoneInfo info = meta.phoneInfo(token, s.phoneNumberId);
            admin(() -> jdbc.update("UPDATE sender_accounts SET status = 'verifying', display_phone = ?, display_name = ?, verification_status = ?, display_name_status = ?, "
                    + "updated_at = now() WHERE id = ? AND status = 'pending'", info.displayPhone(), info.displayName(), info.codeVerificationStatus(), info.nameStatus(), senderId));
        } catch (MetaException e) {
            log.warn("onboarding step failed for sender {} (http {}), will retry", senderId, e.httpStatus());
        }
        return load(senderId).status;
    }

    private void submitTemplates(UUID senderId, String wabaId, String token) {
        List<Map<String, Object>> queued = tx.execute(st -> {
            adminOn();
            return jdbc.queryForList("SELECT name, language, category, body_text FROM sender_template_submissions WHERE sender_account_id = ? AND status = 'queued' ORDER BY name, language", senderId);
        });
        for (Map<String, Object> q : queued) {
            String name = (String) q.get("name"), language = (String) q.get("language");
            String outcome = "submitted";
            String metaId = null;
            try {
                metaId = meta.createTemplate(token, wabaId, new MetaGraph.Template(name, language, (String) q.get("category"), (String) q.get("body_text")));
            } catch (MetaException e) {
                if (!e.permanent()) {
                    throw e; // transient: stop here, the job resumes with the templates still queued
                }
                outcome = "failed"; // Meta refused this one template; the sender still goes on (the owner fixes it in the template screen)
            }
            String o = outcome, mid = metaId;
            admin(() -> jdbc.update("UPDATE sender_template_submissions SET status = ?, meta_template_id = ?, submitted_at = now() WHERE sender_account_id = ? AND name = ? AND language = ?",
                    o, mid, senderId, name, language));
        }
        admin(() -> jdbc.update("UPDATE sender_accounts SET templates_submitted = (SELECT count(*) FROM sender_template_submissions WHERE sender_account_id = ? AND status = 'submitted') WHERE id = ?",
                senderId, senderId));
    }

    /** Verifying: refresh Meta's view of the number and name; approved name = 'active' (event published after commit), declined = 'restricted'.
     *  Becoming active also moves the clinic off the shared number in the same transaction (COM-019, SenderSwitchover). */
    public String poll(UUID senderId) {
        Row s = load(senderId);
        if (s == null || !"verifying".equals(s.status)) {
            return s == null ? "disabled" : s.status;
        }
        try {
            MetaGraph.PhoneInfo info = meta.phoneInfo(vault.get(s.tokenRef), s.phoneNumberId);
            String next = NAME_OK.contains(String.valueOf(info.nameStatus())) && "CONNECTED".equals(info.status()) ? "active"
                    : NAME_BAD.contains(String.valueOf(info.nameStatus())) ? "restricted" : "verifying";
            Instant at = clock.instant();
            admin(() -> {
                List<UUID> tenant = jdbc.queryForList("UPDATE sender_accounts SET status = ?, display_phone = ?, display_name = ?, verification_status = ?, display_name_status = ?, "
                                + "activated_at = CASE WHEN ? = 'active' THEN ? ELSE activated_at END, updated_at = now() WHERE id = ? AND status = 'verifying' RETURNING tenant_id",
                        UUID.class, next, info.displayPhone(), info.displayName(), info.codeVerificationStatus(), info.nameStatus(), next, Timestamp.from(at), senderId);
                if ("active".equals(next) && !tenant.isEmpty()) {
                    tenant(tenant.get(0));
                    switchover.run(tenant.get(0), senderId, at); // COM-019: commits with the activation or not at all
                }
            });
        } catch (MetaException e) {
            log.warn("status poll failed for sender {} (http {})", senderId, e.httpStatus());
        }
        publishActivated();
        return load(senderId).status;
    }

    /** Publishes comms.sender.activated.v1 for every active sender whose event is still owed (a failed publish is retried here). */
    public void publishActivated() {
        List<Map<String, Object>> owed = tx.execute(st -> {
            adminOn();
            return jdbc.queryForList("SELECT id, tenant_id, activated_at FROM sender_accounts WHERE kind = 'TENANT' AND status = 'active' AND activated_published_at IS NULL");
        });
        for (Map<String, Object> o : owed) {
            UUID id = (UUID) o.get("id");
            try {
                events.publish((UUID) o.get("tenant_id"), id, ((Timestamp) o.get("activated_at")).toInstant());
                admin(() -> jdbc.update("UPDATE sender_accounts SET activated_published_at = now() WHERE id = ?", id));
            } catch (RuntimeException e) {
                log.warn("activated event for sender {} not published, will retry: {}", id, e.getClass().getSimpleName());
            }
        }
    }

    /** Replaces a clinic's token after a rotation (Meta system-user token regenerated). The old value is overwritten, never kept. */
    public void rotateToken(UUID senderId, String newToken) {
        Row s = load(senderId);
        if (s == null) {
            throw new OnboardingException("NOT_FOUND");
        }
        vault.put(senderId, s.tokenRef, newToken);
    }

    /** Senders a job tick must look at: pending ones with a stored token, verifying ones, active ones whose event is owed. */
    public List<UUID> work() {
        return tx.execute(st -> {
            adminOn();
            return jdbc.queryForList("SELECT id FROM sender_accounts WHERE kind = 'TENANT' AND status IN ('pending','verifying') AND onboarding_step IS NOT NULL ORDER BY onboarding_started_at LIMIT 100", UUID.class);
        });
    }

    // ---------------------------------------------------------------- the owner's status view

    public List<View> views(UUID tenantId) {
        return tx.execute(st -> {
            tenant(tenantId);
            return jdbc.query("SELECT s.id, s.kind, s.display_phone, s.display_name, s.status, s.verification_status, s.display_name_status, s.quality_rating, "
                            + "s.messaging_limit_tier, s.templates_submitted, (SELECT count(*) FROM sender_template_submissions t WHERE t.sender_account_id = s.id) AS total, "
                            + "s.onboarding_started_at, s.activated_at FROM sender_accounts s WHERE s.tenant_id = ? AND s.status <> 'disabled' ORDER BY s.created_at, s.id",
                    (rs, i) -> new View(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                            rs.getString(8), rs.getString(9), rs.getInt(10), rs.getInt(11), instant(rs.getTimestamp(12)), instant(rs.getTimestamp(13))), tenantId);
        });
    }

    // ---------------------------------------------------------------- helpers

    private record Row(String status, String step, String tokenRef, String phoneNumberId, String wabaId) {}

    private Row load(UUID id) {
        return tx.execute(st -> {
            adminOn();
            return jdbc.query("SELECT status, onboarding_step, access_token_ref, phone_number_id, waba_id FROM sender_accounts WHERE id = ?",
                    (rs, i) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)), id).stream().findFirst().orElse(null);
        });
    }

    private void step(UUID id, String step) {
        admin(() -> jdbc.update("UPDATE sender_accounts SET onboarding_step = ?, updated_at = now() WHERE id = ?", step, id));
    }

    /** The two-step-verification PIN: made once, kept in the vault next to the token, never logged. */
    private String pin(UUID senderId) {
        try {
            return vault.get(SenderTokenVault.pinRef(senderId));
        } catch (IllegalStateException none) {
            String pin = String.format("%06d", random.nextInt(1_000_000));
            vault.put(senderId, SenderTokenVault.pinRef(senderId), pin);
            return pin;
        }
    }

    private void admin(Runnable r) {
        tx.executeWithoutResult(st -> {
            adminOn();
            r.run();
        });
    }

    private void adminOn() {
        jdbc.queryForObject("SELECT set_config('app.sender_admin', 'on', true)", String.class);
    }

    private void tenant(UUID tenantId) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
