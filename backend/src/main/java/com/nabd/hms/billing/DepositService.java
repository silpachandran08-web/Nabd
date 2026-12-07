package com.nabd.hms.billing;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.organization.api.ClinicPolicies;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.shared.booking.BookingDepositPort;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * FIN-021: asks for the clinic's booking deposit (policy booking_deposit_*, default off) through a FIN-020 payment link. The paid
 * intent becomes a held patient advance ({@link PaymentIntentService#applyPaid}). The gateway order is created between two short
 * tenant transactions, never inside one.
 */
@Service
class DepositService implements BookingDepositPort {

    private final List<PaymentGatewayPort> gateways;
    private final PaymentIntentRepository intents;
    private final GatewayRefundRepository advances;
    private final ClinicPolicies policies;
    private final TenantScope scope;
    private final ClinicClock clock;
    private final RegionRules regions;
    private final AuditService audit;

    DepositService(List<PaymentGatewayPort> gateways, PaymentIntentRepository intents, GatewayRefundRepository advances, ClinicPolicies policies,
                   TenantScope scope, ClinicClock clock, RegionRules regions, AuditService audit) {
        this.gateways = gateways;
        this.intents = intents;
        this.advances = advances;
        this.policies = policies;
        this.scope = scope;
        this.clock = clock;
        this.regions = regions;
        this.audit = audit;
    }

    /** What the policy decides for this booking: skip, reuse an open link, or create one with this gateway. */
    private record Plan(Offer existing, PaymentGatewayPort gw, String currency) {
    }

    @Override
    public Optional<Offer> offer(UUID tenantId, UUID appointmentId, UUID patientId) {
        long minor = amountMinor(tenantId);
        if (minor <= 0 || patientId == null || appointmentId == null) return Optional.empty();
        boolean newOnly = !"all".equals(policies.policyValue(tenantId, "booking_deposit_applies_to").map(String::trim).orElse("new"));
        Plan plan = scope.run(tenantId, () -> {
            if (newOnly && advances.hasInvoice(tenantId, patientId)) return null; // 'new': only patients never billed here
            Optional<PaymentIntentRepository.Intent> open = advances.depositIntent(tenantId, appointmentId).flatMap(intents::find);
            if (open.isPresent()) {
                var in = open.get();
                if (!"created".equals(in.status())) return null; // already paid
                if (in.expiresAt().isAfter(clock.now())) return new Plan(new Offer(in.id(), in.url(), in.amountMinor(), in.currency()), null, null);
            }
            PaymentGatewayPort gw = gateways.stream().filter(g -> g.connected(tenantId)).findFirst().orElse(null);
            return gw == null ? null : new Plan(null, gw, regions.region(clock.region(tenantId)).currency());
        });
        if (plan == null) return Optional.empty();
        if (plan.existing() != null) return Optional.of(plan.existing());
        UUID id = UUID.randomUUID();
        Instant expires = clock.now().plus(PaymentIntentService.LINK_TTL);
        PaymentGatewayPort.Order order = plan.gw().createOrder(tenantId, id, minor, plan.currency(), "link", expires);
        scope.run(tenantId, () -> {
            intents.insertDeposit(tenantId, id, appointmentId, "link", plan.gw().provider(), order.providerOrderId(), minor, plan.currency(),
                    patientId, order.url(), order.qrPayload(), expires);
            audit.record(tenantId, "system", null, "Booking deposit", "System", null, "billing.deposit_requested", "appointment", appointmentId,
                    null, Map.of("intentId", id, "amountMinor", minor));
        });
        return Optional.of(new Offer(id, order.url(), minor, plan.currency()));
    }

    /** CLN-058: the fee link of a video-consultation hold. Same two short tenant transactions around the gateway call as {@link #offer}. */
    @Override
    public Optional<Offer> offerFee(UUID tenantId, UUID appointmentId, UUID patientId, long amountMinor, Instant expiresAt) {
        if (amountMinor <= 0 || patientId == null || appointmentId == null) return Optional.empty();
        Plan plan = scope.run(tenantId, () -> {
            PaymentGatewayPort gw = gateways.stream().filter(g -> g.connected(tenantId)).findFirst().orElse(null);
            return gw == null ? null : new Plan(null, gw, regions.region(clock.region(tenantId)).currency());
        });
        if (plan == null) return Optional.empty();
        UUID id = UUID.randomUUID();
        PaymentGatewayPort.Order order = plan.gw().createOrder(tenantId, id, amountMinor, plan.currency(), "link", expiresAt);
        scope.run(tenantId, () -> {
            intents.insertDeposit(tenantId, id, appointmentId, "link", plan.gw().provider(), order.providerOrderId(), amountMinor, plan.currency(),
                    patientId, order.url(), order.qrPayload(), expiresAt);
            audit.record(tenantId, "system", null, "Teleconsult fee", "System", null, "billing.teleconsult_fee_requested", "appointment", appointmentId,
                    null, Map.of("intentId", id, "amountMinor", amountMinor));
        });
        return Optional.of(new Offer(id, order.url(), amountMinor, plan.currency()));
    }

    /** 0 when deposits are off or the amount is not set. */
    private long amountMinor(UUID tenantId) {
        if (!"true".equals(policies.policyValue(tenantId, "booking_deposit_enabled").map(String::trim).orElse("false"))) return 0;
        return policies.policyValue(tenantId, "booking_deposit_amount").map(String::trim).filter(v -> v.matches("\\d{1,12}"))
                .map(Long::parseLong).orElse(0L);
    }

    @Override
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // inside the reschedule tx
    public void appointmentMoved(UUID tenantId, UUID fromAppointmentId, UUID toAppointmentId) {
        int moved = advances.moveDeposits(tenantId, fromAppointmentId, toAppointmentId, clock.now());
        int links = advances.moveDepositIntents(tenantId, fromAppointmentId, toAppointmentId);
        if (moved + links == 0) return;
        audit.record(tenantId, "system", null, "Booking deposit", "System", null, "billing.deposit_moved", "appointment", toAppointmentId,
                Map.of("appointmentId", fromAppointmentId), Map.of("appointmentId", toAppointmentId, "advances", moved, "intents", links));
    }
}
