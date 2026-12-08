package com.nabd.hms.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OPS-015: one log-only OutboxEventHandler bean per {@link DomainEventType}, so the dispatcher marks those rows done
 * instead of retrying 'no handler' forever. OPS-016: kept on purpose for regions without Valkey (no stream exists, dev,
 * most test contexts). With Valkey the dispatcher never claims domain rows (OutboxRepository, V1680) and only the
 * Streams relay (shared.relay.OutboxRelay) finishes them, after a successful XADD, so these handlers never run there.
 */
@Configuration
class DomainEventHandlers {

    private static final Logger log = LoggerFactory.getLogger(DomainEventHandlers.class);

    @Bean
    static BeanDefinitionRegistryPostProcessor domainEventLogHandlers() {
        return new BeanDefinitionRegistryPostProcessor() {
            @Override
            public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
                for (DomainEventType t : DomainEventType.values()) {
                    if (t == DomainEventType.ORGANIZATION_CONFIG_CHANGED || t == DomainEventType.CATALOGUE_CHANGED) {
                        continue; // OPS-020: TenantConfigEvictions consumes it (cache invalidation on every instance; OPS-021 also the catalogue event)
                    }
                    if (t == DomainEventType.NOTIFICATION_REQUESTED) {
                        continue; // COM-004: messaging.NotificationRequestedHandler consumes it
                    }
                    if (t == DomainEventType.LAB_RESULT_VALIDATED) {
                        continue; // CLN-015: clinical.ResultsInboxConsumer files released results in the ordering doctor's inbox
                    }
                    if (t == DomainEventType.RX_SIGNED) {
                        continue; // PHL-012: pharmacy.RxSignedWorklistConsumer creates the worklist entry
                    }
                    if (t == DomainEventType.RX_DISPENSE_CLAIMED) {
                        continue; // PHL-034: clinical.RxNetworkClaimConsumer audits the claim on the issuer's side
                    }
                    if (t == DomainEventType.QUEUE_ENTRY_CHANGED) {
                        continue; // FEF-048: queue.PatientReadyPushConsumer sends the doctor's "patient ready" push
                    }
                    if (t == DomainEventType.INVOICE_SETTLED) {
                        continue; // PLT-035: queue.InvoiceSettledConsumer completes the visit
                    }
                    if (t == DomainEventType.LICENCE_EXPIRING || t == DomainEventType.LICENCE_LAPSED) {
                        continue; // ADM-032: organization.licence.LicenceEvents
                    }
                    if (t == DomainEventType.PLATFORM_MAINTENANCE_SCHEDULED) {
                        continue; // PLT-060: platform.maintenance.MaintenanceScheduledNotifier
                    }
                    if (t == DomainEventType.PLATFORM_INCIDENT_OPENED || t == DomainEventType.AUDIT_CHAIN_VERIFY_FAILED) {
                        continue; // PLT-051: platform.incident.DpoPager pages the DPO / AuditChainFailureIntake opens the case
                    }
                    if (t == DomainEventType.BREAK_GLASS_ACTIVATED) {
                        continue; // PLT-012: auth.BreakGlassOwnerNotifier.InApp alerts every Owner
                    }
                    if (t == DomainEventType.PACKAGE_SOLD || t == DomainEventType.MESSAGE_STATUS_CHANGED) {
                        continue; // COM-044: packages.PackageSoldConsumer (card request) / PackageMessageStatusConsumer (delivery status on the ledger)
                    }
                    if (t == DomainEventType.PACKAGE_INSTANCE_TRANSFERRED) {
                        continue; // FIN-029: packages.PackageTransferredConsumer sends the recipient's card
                    }
                    if (t == DomainEventType.PHARMACY_STOCK_BATCH_CHANGED) {
                        continue; // PHL-025: pharmacy.DailySalesProjector keeps the daily sales rollup of the reorder suggestions
                    }
                    if (t == DomainEventType.LAB_REPORT_RELEASED) {
                        continue; // PHL-051: exchange.LabExchangeConsumer queues the report for ABDM / the HL7 health exchanges
                    }
                    if (t == DomainEventType.VISIT_COMPLETED || t == DomainEventType.APPOINTMENT_NO_SHOW) {
                        continue; // IDC-014: patient.proxy.VisitInstructionsConsumer / MissedVisitAlertConsumer (care fan-out)
                    }
                    if (t == DomainEventType.SPECIALTY_SESSION_COMPLETED) {
                        continue; // CLN-048: patient.proxy.ProcedurePostCareConsumer sends the post-care secure link
                    }
                    registry.registerBeanDefinition("domainEventLogHandler." + t.type(),
                            new RootBeanDefinition(LogOnly.class, () -> new LogOnly(t.type())));
                }
            }

            @Override
            public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
            }
        };
    }

    record LogOnly(String eventType) implements OutboxEventHandler {
        @Override
        public void handle(OutboxEvent event) {
            log.debug("{} {} delivered (tenant {})", event.eventType(), event.id(), event.tenantId()); // ids only
        }
    }
}
