package com.nabd.hms.platform.billing;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.StepUpVerifier;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.platform.billing.dto.SubscriptionUpsertRequest;
import com.nabd.hms.platform.subscriptions.WhiteGloveService;
import io.swagger.v3.oas.annotations.media.Schema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PLG-LIVE: the owner pays for a plan through the provider's recurring checkout and the signed webhook turns the first successful
 * charge into the platform subscription (BillingService.upsert, the same door an operator uses). The owner's step-up is bound to
 * "subscription-checkout" and consumed once (unique per checkout). The webhook finds the clinic through the provider reference of a
 * checkout Nabd itself created and never trusts a clinic id in the payload; each provider event id is processed once. The network
 * call runs outside any transaction. Which Nabd plan maps to which provider plan, and every price, is configuration
 * (app.platform-billing.razorpay.plan-ids.&lt;planCode&gt;): nothing is priced in code.
 */
@Service
public class PlatformCheckoutService {

    private static final Logger log = LoggerFactory.getLogger(PlatformCheckoutService.class);
    public static final String STEP_UP_TARGET = "subscription-checkout";
    private static final Set<String> PAID_EVENTS = Set.of("subscription.activated", "subscription.charged");

    @Schema(name = "PlgCheckoutResponse")
    public record Started(UUID checkoutId, String payUrl, WhiteGloveService.Offer whiteGloveOffer) {
    }

    @Schema(name = "PlgCheckoutStatus")
    public record Status(UUID checkoutId, String status, String nextStep) {
    }

    private final PlatformCheckoutRepository repo;
    private final PlatformSubscriptionCheckout provider;
    private final TenantScope tenantScope;
    private final ActorDirectory actors;
    private final StepUpVerifier stepUp;
    private final AuditService audit;
    private final BillingService billing;
    private final WhiteGloveService whiteGlove;
    private final Environment env;
    private final ObjectMapper json;
    private final Clock clock;

    PlatformCheckoutService(PlatformCheckoutRepository repo, PlatformSubscriptionCheckout provider, TenantScope tenantScope, ActorDirectory actors,
                            StepUpVerifier stepUp, AuditService audit, BillingService billing, WhiteGloveService whiteGlove, Environment env,
                            ObjectMapper json, Clock clock) {
        this.repo = repo;
        this.provider = provider;
        this.tenantScope = tenantScope;
        this.actors = actors;
        this.stepUp = stepUp;
        this.audit = audit;
        this.billing = billing;
        this.whiteGlove = whiteGlove;
        this.env = env;
        this.json = json;
        this.clock = clock;
    }

    /** Not transactional on purpose: the provider call must not hold a database transaction. */
    public Started start(UUID tenantId, UUID staffId, String ip, UUID planId, String stepUpToken) {
        if (!provider.configured()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PROVIDER_NOT_CONFIGURED", "PROVIDER_NOT_CONFIGURED", "Online payment is not available yet.");
        }
        UUID checkoutId = UUID.randomUUID();
        String providerPlan = tenantScope.run(tenantId, () -> open(tenantId, staffId, ip, planId, checkoutId, stepUpToken));
        PlatformSubscriptionCheckout.Created created;
        try {
            created = provider.create(providerPlan, Map.of("checkout_id", checkoutId.toString()));
        } catch (RuntimeException e) { // the provider is down or refused: the owner can start again with a new confirmation
            tenantScope.run(tenantId, () -> repo.fail(checkoutId));
            log.warn("platform checkout {} could not be created at the provider", checkoutId);
            throw new ApiException(HttpStatus.BAD_GATEWAY, "PROVIDER_UNAVAILABLE", "PROVIDER_UNAVAILABLE", "The payment provider could not start the subscription. Try again.");
        }
        WhiteGloveService.Offer offer = tenantScope.run(tenantId, () -> {
            repo.bind(checkoutId, created.providerRef());
            return whiteGlove.view().offer();
        });
        return new Started(checkoutId, created.payUrl(), offer);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    String open(UUID tenantId, UUID staffId, String ip, UUID planId, UUID checkoutId, String stepUpToken) {
        ActorDirectory.Actor owner = actors.findActor(tenantId, staffId).filter(a -> "Owner".equals(a.role()))
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "NOT_OWNER", "NOT_OWNER", "Only the clinic owner can subscribe."));
        StepUpVerifier.StepUp su = stepUp.requireFor(stepUpToken, staffId, STEP_UP_TARGET);
        PlatformCheckoutRepository.PlanInfo plan = repo.plan(planId).filter(PlatformCheckoutRepository.PlanInfo::active)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The requested plan was not found."));
        String providerPlan = env.getProperty("app.platform-billing." + provider.provider() + ".plan-ids." + plan.code());
        if (!plan.currency().equals(repo.tenantCurrency(tenantId)) || providerPlan == null || providerPlan.isBlank()) {
            throw new ApiException(HttpStatus.CONFLICT, "PLAN_NOT_SELLABLE", "PLAN_NOT_SELLABLE", "This plan cannot be bought online for this clinic.");
        }
        if (!repo.insert(checkoutId, tenantId, planId, provider.provider(), staffId, su.assertionId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "STEP_UP_REUSED", "STEP_UP_REUSED", "This confirmation was already used. Confirm again.");
        }
        audit.record(tenantId, "staff", staffId, owner.name(), owner.role(), ip, "setup.subscription_checkout_started", "platform_checkout", checkoutId, null,
                Map.of("planCode", plan.code()));
        return providerPlan;
    }

    /** The owner's page polls this after paying; "whatsapp_signup" tells the wizard to show the embedded signup step (COM-017). */
    public Status status(UUID tenantId, UUID checkoutId) {
        return tenantScope.run(tenantId, () -> {
            PlatformCheckoutRepository.Checkout c = repo.mine(tenantId, checkoutId).orElseThrow(() -> ApiException.notFound("No such checkout."));
            return new Status(c.id(), c.status(), "activated".equals(c.status()) ? "whatsapp_signup" : null);
        });
    }

    /** Public webhook: the signature over the raw body is the only credential. 401 on a bad signature; 200 for anything verified (also unknown or repeated events). */
    @Transactional
    public void receive(byte[] body, String signature, String eventId) {
        if (!provider.signatureValid(body, signature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "bad-signature", "Bad signature", "The webhook signature is missing or wrong.", Map.of("code", "BAD_SIGNATURE"));
        }
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (RuntimeException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "bad-request", "Bad request", "The webhook body is not JSON.");
        }
        String type = root.path("event").asText("");
        String ref = root.path("payload").path("subscription").path("entity").path("id").asText("");
        if (eventId == null || eventId.isBlank() || ref.isBlank()) {
            return;
        }
        PlatformCheckoutRepository.Checkout c = repo.byRef(ref).orElse(null);
        if (c == null || !repo.firstDelivery(eventId, provider.provider(), c.tenantId(), type) || !PAID_EVENTS.contains(type)) {
            return;
        }
        // M2: the first paid event activates the checkout; every later new paid event (a renewal charge) extends the period to the provider's current_end.
        // A repeat of an event id never gets here (firstDelivery); a checkout that is neither created nor activated is left alone.
        boolean first = repo.activate(c.id());
        if (!first && !"activated".equals(c.status())) {
            return;
        }
        LocalDate end = periodEnd(root, repo.tenantZone(c.tenantId()));
        billing.upsert(c.tenantId(), new SubscriptionUpsertRequest(c.planId(), null, end, false), null, "0.0.0.0");
        log.info("platform checkout {} {} for tenant {}", c.id(), first ? "activated" : "renewed", c.tenantId());
    }

    /** current_end (epoch seconds) of the provider's subscription in the tenant's time zone; a month on when it is missing or not in the future. */
    private LocalDate periodEnd(JsonNode root, java.time.ZoneId zone) {
        long ts = root.path("payload").path("subscription").path("entity").path("current_end").asLong(0);
        if (ts > 0) {
            LocalDate d = java.time.Instant.ofEpochSecond(ts).atZone(zone).toLocalDate();
            if (d.isAfter(LocalDate.now(clock))) return d;
        }
        return LocalDate.now(clock).plusMonths(1);
    }
}
