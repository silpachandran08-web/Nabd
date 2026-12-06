package com.nabd.hms.lab;

import com.nabd.hms.auth.api.SecondSignOff;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabCollectionRepository.SampleRow;
import com.nabd.hms.lab.LabOrderRepository.OrderRow;
import com.nabd.hms.lab.LabValidationDtos.ValidationRequest;
import com.nabd.hms.lab.LabValidationRepository.Pending;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * PHL-048 AC4: a result whose QC run was rejected cannot be validated. No QC runs exist until PHL-054, so the gate is stubbed here
 * the way PHL-054 will answer it.
 */
class LabValidationQcTest {

    @Test
    void aRejectedQcRunBlocksValidationWithQcFailedForAnalyte() {
        UUID tenantId = UUID.randomUUID(), sampleId = UUID.randomUUID(), orderId = UUID.randomUUID(), resultId = UUID.randomUUID();
        UUID testId = UUID.randomUUID(), tech = UUID.randomUUID(), pathologist = UUID.randomUUID();
        LabValidationRepository repo = mock(LabValidationRepository.class);
        LabCollectionRepository samples = mock(LabCollectionRepository.class);
        LabOrderRepository orders = mock(LabOrderRepository.class);
        LabQcGate qc = mock(LabQcGate.class);
        SecondSignOff signOff = mock(SecondSignOff.class);
        TenantContext tenant = mock(TenantContext.class);
        EventPublisher events = mock(EventPublisher.class);
        when(tenant.current()).thenReturn(tenantId);
        when(samples.findById(tenantId, sampleId)).thenReturn(Optional.of(new SampleRow(sampleId, orderId, "L-1", "SST", "serum", tech, Instant.now(),
                null, false, "received", Instant.now())));
        when(orders.find(eq(tenantId), eq(orderId), anyBoolean())).thenReturn(Optional.of(new OrderRow(orderId, UUID.randomUUID(), null, null, "routine", "inhouse",
                "resulted", null, null, Instant.now())));
        when(repo.entered(tenantId, sampleId)).thenReturn(List.of(new Pending(resultId, sampleId, "L-1", orderId, UUID.randomUUID(), "routine",
                Instant.now(), testId, "K", "Potassium", new BigDecimal("4.1"), null, "mmol/L", "N", false, false, null, tech, UUID.randomUUID(), "entered")));
        when(qc.status(eq(tenantId), anyCollection())).thenReturn(Map.of(testId, LabQcGate.FAILED));

        LabValidationService service = new LabValidationService(repo, mock(LabResultRepository.class), mock(LabResultService.class), samples, orders, qc,
                signOff, tenant, mock(ActorDirectory.class), mock(AuditService.class), events, mock(LabReportService.class), mock(LabCriticalService.class));
        ApiException e = catchThrowableOfType(() -> service.validate(pathologist, "127.0.0.1", sampleId,
                new ValidationRequest(List.of(resultId), null, "0000")), ApiException.class);

        assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(e.typeSlug()).isEqualTo("qc-failed");
        assertThat(e.getMessage()).contains("QC failed for analyte Potassium");
        verifyNoInteractions(signOff, events);
        verify(repo, never()).release(any(), any(), any());
    }

    @Test
    void withoutQcRunsTheGateBlocksNothing() {
        assertThat(new LabQcGate(mock(LabQcRepository.class)).status(UUID.randomUUID(), List.of(UUID.randomUUID()))).isEmpty();
    }
}
