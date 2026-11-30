package com.nabd.hms.billing;

import com.nabd.hms.billing.api.PackageInvoicing;
import com.nabd.hms.billing.dto.PaymentRequest;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.organization.api.ClinicPolicies;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import com.nabd.hms.shared.money.Money;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * FIN-021: what happens to a held booking deposit. A cancel at least cancellation_window_hours before the start refunds it to the
 * original payment (WhatsApp confirmation when the refund.processed webhook lands); a later cancel leaves it held for the next
 * checkout. A no-show forfeits it into a taxed no-show fee invoice, paid from the deposit. Idempotent through the advance's status
 * (held -> refunded / forfeited) and the one-live-refund-per-advance index, so a repeated event does nothing.
 * shortcut: runs on the OPS-017 streams only (Valkey); without Valkey the outbox dispatcher has one handler per type and these
 * events already have theirs. Add an outbox handler if a Valkey-less clinic turns deposits on.
 */
@Component
class DepositEventsConsumer implements EventConsumer {

    private static final BigDecimal IN_SERVICE_GST = new BigDecimal("18"); // India has no single standard rate: GST on a cancellation fee

    private final GatewayRefundService refunds;
    private final GatewayRefundRepository advances;
    private final CheckoutService checkout;
    private final ClinicPolicies policies;
    private final RegionRules regions;
    private final TenantScope scope;
    private final ClinicClock clock;
    private final AuditService audit;

    DepositEventsConsumer(GatewayRefundService refunds, GatewayRefundRepository advances, CheckoutService checkout, ClinicPolicies policies,
                          RegionRules regions, TenantScope scope, ClinicClock clock, AuditService audit) {
        this.refunds = refunds;
        this.advances = advances;
        this.checkout = checkout;
        this.policies = policies;
        this.regions = regions;
        this.scope = scope;
        this.clock = clock;
        this.audit = audit;
    }

    @Override
    public String group() {
        return "billing-deposits";
    }

    @Override
    public Set<String> types() {
        return Set.of(DomainEventType.APPOINTMENT_CANCELLED.type(), DomainEventType.APPOINTMENT_NO_SHOW.type());
    }

    @Override
    public Idempotency idempotency() {
        return Idempotency.VALKEY_SET; // no transaction around handle: the gateway call must stay outside one
    }

    @Override
    public void handle(Event event) {
        JsonNode d = event.data();
        if (event.tenantId() == null || !d.hasNonNull("appointmentId")) return;
        UUID appointmentId = UUID.fromString(d.path("appointmentId").asString());
        if (DomainEventType.APPOINTMENT_NO_SHOW.type().equals(event.type())) {
            forfeit(event.tenantId(), appointmentId);
        } else {
            cancelled(event.tenantId(), appointmentId, d);
        }
    }

    private void cancelled(UUID tenantId, UUID appointmentId, JsonNode d) {
        if ("clinic_initiated".equals(d.path("reasonCode").asString(null)) || !d.hasNonNull("startTime")) return; // moved to an offered slot
        Instant start = Instant.parse(d.path("startTime").asString());
        Instant cancelledAt = d.hasNonNull("cancelledAt") ? Instant.parse(d.path("cancelledAt").asString()) : clock.now();
        long window = policies.policyValue(tenantId, "cancellation_window_hours").map(String::trim).filter(v -> v.matches("\\d{1,4}"))
                .map(Long::parseLong).orElse(2L);
        if (Duration.between(cancelledAt, start).compareTo(Duration.ofHours(window)) < 0) return; // late: stays held for the next checkout
        UUID advanceId = scope.run(tenantId, () -> advances.lockDeposit(tenantId, appointmentId)
                .filter(a -> "held".equals(a.status()) && a.heldMinor() > 0).map(GatewayRefundRepository.Advance::id).orElse(null));
        if (advanceId != null) refunds.refundAdvance(tenantId, advanceId);
    }

    private void forfeit(UUID tenantId, UUID appointmentId) {
        scope.run(tenantId, () -> {
            var adv = advances.lockDeposit(tenantId, appointmentId).orElse(null);
            if (adv == null || !"held".equals(adv.status()) || adv.heldMinor() <= 0) return;
            if (advances.refundInFlight(adv.id())) return; // FIN-021-D1: already on its way back to the patient
            UUID owner = advances.ownerStaff(tenantId).orElseThrow(() -> new IllegalStateException("no active owner to record the no-show fee"));
            BigDecimal standard = regions.region(clock.region(tenantId)).standardTaxRate();
            BigDecimal rate = standard != null ? standard : IN_SERVICE_GST;
            // shortcut: the line goes through the package sale path (category 'Package'); give fees their own category if reports need it.
            var issued = checkout.sellPackageComponents(tenantId, owner, adv.patientId(), true,
                    List.of(new PackageInvoicing.Component("NOSHOW", "No-show fee", 1, adv.heldMinor(), adv.heldMinor(), null, rate)));
            String key = "dep-forfeit-" + adv.id();
            long pay = Math.min(issued.totalMinor(), adv.heldMinor()); // a round-off can never take more than the deposit holds
            checkout.recordPayment(tenantId, issued.invoiceId(), owner,
                    new PaymentRequest("upi", new Money(pay, Currency.getInstance(adv.currency())).amount(), adv.gatewayRef()), key);
            advances.tagPayment(tenantId, key, adv.provider(), adv.gatewayRef());
            advances.moveAdvance(adv.id(), "held", "forfeited", issued.invoiceId(), clock.now());
            audit.record(tenantId, "system", null, "Deposit policy", "System", null, "billing.deposit_forfeited", "patient_advance", adv.id(),
                    null, Map.of("invoiceId", issued.invoiceId(), "amountMinor", pay, "appointmentId", appointmentId));
        });
    }
}
