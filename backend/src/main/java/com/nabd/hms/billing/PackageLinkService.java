package com.nabd.hms.billing;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.shared.payments.PackageLinkPort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * COM-045: the payment link of a WhatsApp package order, a FIN-020 intent of purpose 'package'. The gateway order is created
 * between two short tenant transactions, never inside one (same shape as {@link DepositService}). Nothing is sold here: the
 * package, its invoice and the payment are made when the paid webhook reaches {@link PaymentIntentService#applyPaid}.
 */
@Service
class PackageLinkService implements PackageLinkPort {

    private final List<PaymentGatewayPort> gateways;
    private final PaymentIntentRepository intents;
    private final TenantScope scope;
    private final ClinicClock clock;
    private final AuditService audit;

    PackageLinkService(List<PaymentGatewayPort> gateways, PaymentIntentRepository intents, TenantScope scope, ClinicClock clock, AuditService audit) {
        this.gateways = gateways;
        this.intents = intents;
        this.scope = scope;
        this.clock = clock;
        this.audit = audit;
    }

    @Override
    public boolean gatewayConnected(UUID tenantId) {
        return gateways.stream().anyMatch(g -> g.connected(tenantId));
    }

    @Override
    public Link create(UUID tenantId, UUID orderId, UUID patientId, long amountMinor, String currency) {
        record Plan(Link existing, PaymentGatewayPort gw) {
        }
        Plan plan = scope.run(tenantId, () -> {
            Optional<PaymentIntentRepository.Intent> open = intents.packageIntent(orderId);
            if (open.isPresent() && "created".equals(open.get().status()) && open.get().expiresAt().isAfter(clock.now())) {
                return new Plan(link(open.get()), null);
            }
            PaymentGatewayPort gw = gateways.stream().filter(g -> g.connected(tenantId)).findFirst().orElse(null);
            return new Plan(null, gw);
        });
        if (plan.existing() != null) {
            return plan.existing();
        }
        if (plan.gw() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "gateway-not-connected", "No payment gateway connected",
                    "The clinic has no payment gateway connected.", Map.of("code", "GATEWAY_NOT_CONNECTED"));
        }
        UUID id = UUID.randomUUID();
        Instant expires = clock.now().plus(PaymentIntentService.LINK_TTL);
        PaymentGatewayPort.Order order = plan.gw().createOrder(tenantId, id, amountMinor, currency, "link", expires);
        scope.run(tenantId, () -> {
            intents.insertPackage(tenantId, id, orderId, "link", plan.gw().provider(), order.providerOrderId(), amountMinor, currency, patientId,
                    order.url(), order.qrPayload(), expires);
            audit.record(tenantId, "system", null, "Package order", "System", null, "billing.package_order_link_created", "package_order", orderId,
                    null, Map.of("intentId", id, "amountMinor", amountMinor));
        });
        return new Link(id, order.url(), expires);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Link> find(UUID intentId) {
        return intents.find(intentId).map(PackageLinkService::link);
    }

    private static Link link(PaymentIntentRepository.Intent in) {
        return new Link(in.id(), in.url(), in.expiresAt());
    }
}
