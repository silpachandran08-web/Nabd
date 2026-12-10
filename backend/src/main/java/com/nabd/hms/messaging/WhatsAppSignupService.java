package com.nabd.hms.messaging;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.api.Entitlements;
import com.nabd.hms.organization.api.SetupStepReporter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * COM-017: the clinic connects its own WhatsApp number through Meta's embedded signup. Core checks the owner, the step-up (controller)
 * and the {@value #MODULE} entitlement, builds the clinic's template list from its catalogue (COM-012, no patient data) and hands
 * Meta's code to the Comms Gateway, which keeps the token. Until the sender is active the shared sender carries the clinic's messages.
 * Not transactional: the gateway call stays outside any transaction; the audit row has its own.
 */
@Service
public class WhatsAppSignupService {

    public static final String MODULE = "own_whatsapp_number";
    public static final String STEP_UP_TARGET = "whatsapp-signup";
    private static final int MAX_TEMPLATES = 100;

    public record Started(UUID senderAccountId, String status) {
    }

    public record Sender(UUID id, String kind, String displayPhone, String displayName, String status, String qualityRating, String tier,
                         Integer templatesSubmitted, Integer templatesTotal) {
    }

    /** entitled false = the connect button is shown disabled with upgradePlan (null when no plan unlocks it); sharedFallback is what the clinic uses meanwhile. */
    public record Overview(boolean entitled, String upgradePlan, boolean signupAvailable, String metaAppId, String metaConfigId,
                           boolean sharedFallback, List<Sender> senders) {
    }

    private final CommsOnboardingClient gateway;
    private final WhatsAppTemplateService templates;
    private final Entitlements entitlements;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final TransactionTemplate tx;
    private final String appId;
    private final String configId;
    private final com.nabd.hms.common.SandboxMessagingLock sandbox;
    private final com.nabd.hms.common.TenantContext tenant;
    private final SetupStepReporter setupSteps;

    WhatsAppSignupService(CommsOnboardingClient gateway, WhatsAppTemplateService templates, Entitlements entitlements, AuditService audit,
                          ActorDirectory actors, PlatformTransactionManager txManager, com.nabd.hms.common.SandboxMessagingLock sandbox, com.nabd.hms.common.TenantContext tenant, SetupStepReporter setupSteps,
                          @Value("${app.whatsapp.embedded-signup.app-id:}") String appId, @Value("${app.whatsapp.embedded-signup.config-id:}") String configId) {
        this.sandbox = sandbox;
        this.setupSteps = setupSteps;
        this.tenant = tenant;
        this.gateway = gateway;
        this.templates = templates;
        this.entitlements = entitlements;
        this.audit = audit;
        this.actors = actors;
        this.tx = new TransactionTemplate(txManager);
        this.appId = appId;
        this.configId = configId;
    }

    public Overview overview(UUID tenantId) {
        if (!entitlements.has(MODULE)) {
            return new Overview(false, entitlements.planUnlocking(MODULE).orElse(null), false, null, null, true, List.of());
        }
        List<Sender> senders = gateway.senders(tenantId).stream().map(s -> new Sender(s.id(), s.kind(), s.displayPhone(), s.displayName(), s.status(),
                s.qualityRating(), s.tier(), s.templatesSubmitted(), s.templatesTotal())).toList();
        boolean live = senders.stream().anyMatch(s -> "active".equals(s.status()));
        boolean available = !appId.isBlank() && !configId.isBlank();
        return new Overview(true, null, available, available ? appId : null, available ? configId : null, !live, senders);
    }

    public Started signup(UUID tenantId, UUID staffId, String ip, String code, String phoneNumberId, String wabaId) {
        requireEntitled();
        CommsOnboardingClient.Started r;
        try {
            r = gateway.start(tenantId, new CommsOnboardingClient.Signup(code, phoneNumberId, wabaId, catalogue()));
        } catch (RuntimeException e) {
            if (!(e instanceof ApiException a) || a.status().is5xxServerError()) { // RC8 m4: the owner's own bad input (4xx) is not a failed step
                recordFailure(tenantId, e);
            }
            throw e;
        }
        Started started = new Started(r.senderAccountId(), r.status());
        Map<String, Object> after = new LinkedHashMap<>(); // ids only: never the code or a token
        after.put("senderAccountId", started.senderAccountId().toString());
        after.put("phoneNumberId", phoneNumberId);
        after.put("wabaId", wabaId);
        tx.executeWithoutResult(s -> {
            ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
            audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), ip, "whatsapp.signup_started", "sender_account", started.senderAccountId(), null, after);
        });
        return started;
    }

    /** ADM-005: a failed verification attempt is kept in the activation funnel in its own transaction (the second one opens an operator
     * ticket). Only the error code is stored, never Meta's code, the number or any patient data; a failure to record never hides the real error. */
    private void recordFailure(UUID tenantId, RuntimeException e) {
        String code = e instanceof ApiException a ? a.typeSlug().toUpperCase(Locale.ROOT).replace('-', '_') : "UNEXPECTED";
        try {
            tx.executeWithoutResult(s -> setupSteps.failed(tenantId, "whatsapp", code.length() > 40 ? code.substring(0, 40) : code));
        } catch (RuntimeException ignored) { // best effort: the owner still gets the gateway's own answer
        }
    }

    /** 403 NOT_ENTITLED; the controller asks before it spends the owner's step-up. */
    public void requireEntitled() {
        if (tx.execute(st -> sandbox.active(tenant.current())) == Boolean.TRUE) { // PLG-OTP: COM-017 waits until the trial is converted
            throw new ApiException(HttpStatus.FORBIDDEN, "sandbox-locked", "SANDBOX_LOCKED", "Connecting your own WhatsApp number opens when your trial is converted to a paid plan.");
        }
        if (!entitlements.has(MODULE)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "not-entitled", "NOT_ENTITLED", "Your plan does not include connecting your own WhatsApp number.");
        }
    }

    /** The clinic's active catalogue templates in Meta's shape: lower-case snake name, upper-case category. No patient data is in a template. */
    private List<CommsOnboardingClient.Template> catalogue() {
        Map<String, CommsOnboardingClient.Template> out = new LinkedHashMap<>();
        for (WhatsAppTemplateService.TemplateResponse t : templates.list()) {
            if (!t.active() || t.body() == null || t.body().isBlank()) continue;
            String name = t.name().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
            out.putIfAbsent(name + "|" + t.language(), new CommsOnboardingClient.Template(name, t.language(), t.category().toUpperCase(Locale.ROOT), t.body()));
            if (out.size() >= MAX_TEMPLATES) break;
        }
        return List.copyOf(out.values());
    }
}
