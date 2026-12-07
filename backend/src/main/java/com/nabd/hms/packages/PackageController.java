package com.nabd.hms.packages;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.packages.dto.ExpiringSoonResponse;
import com.nabd.hms.packages.dto.ExtendRequest;
import com.nabd.hms.packages.dto.InstanceResponse;
import com.nabd.hms.packages.dto.LiabilityResponse;
import com.nabd.hms.packages.dto.PackageResponse;
import com.nabd.hms.packages.dto.PackageSettingsResponse;
import com.nabd.hms.packages.dto.PackageSettingsWriteRequest;
import com.nabd.hms.packages.dto.PackageTransferDtos;
import com.nabd.hms.packages.dto.PackageWriteRequest;
import com.nabd.hms.packages.dto.RefundPreviewResponse;
import com.nabd.hms.packages.dto.RefundRequestRequest;
import com.nabd.hms.packages.dto.RefundResponse;
import com.nabd.hms.packages.dto.SellPackageRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1/packages")
public class PackageController {

    private final PackageCatalogueService catalogueService;
    private final PackageInstanceService instanceService;
    private final PackagePlanService planService;

    private final PackageTransferService transferService;
    private final PackageChangeService changeService;

    PackageController(PackageCatalogueService catalogueService, PackageInstanceService instanceService, PackagePlanService planService,
                      PackageTransferService transferService, PackageChangeService changeService) {
        this.transferService = transferService;
        this.changeService = changeService;
        this.planService = planService;
        this.catalogueService = catalogueService;
        this.instanceService = instanceService;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('packages:view')")
    public List<PackageResponse> list(@CurrentTenant UUID tenantId) {
        return catalogueService.list(tenantId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('packages:create')")
    public PackageResponse create(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @Valid @RequestBody PackageWriteRequest req,
                                  jakarta.servlet.http.HttpServletRequest http) {
        return catalogueService.create(tenantId, staffId, req, com.nabd.hms.common.RequestMeta.clientIp(http));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('packages:view')")
    public PackageResponse get(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        return catalogueService.get(tenantId, id);
    }

    @PatchMapping("/{id}")
    @PreAuthorize("hasAuthority('packages:edit')")
    public PackageResponse update(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                                  @Valid @RequestBody PackageWriteRequest req, jakarta.servlet.http.HttpServletRequest http) {
        return catalogueService.update(tenantId, staffId, id, req, com.nabd.hms.common.RequestMeta.clientIp(http));
    }

    @PostMapping("/{id}/activate")
    @PreAuthorize("hasAuthority('packages:edit')")
    public PackageResponse activate(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        return catalogueService.activate(tenantId, id);
    }

    @PostMapping("/{id}/deactivate")
    @PreAuthorize("hasAuthority('packages:edit')")
    public PackageResponse deactivate(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        return catalogueService.deactivate(tenantId, id);
    }

    @GetMapping("/settings")
    @PreAuthorize("hasAuthority('packages:view')")
    public PackageSettingsResponse getSettings(@CurrentTenant UUID tenantId) {
        return catalogueService.getSettings(tenantId);
    }

    @PatchMapping("/settings")
    @PreAuthorize("hasAuthority('packages:edit')")
    public PackageSettingsResponse updateSettings(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId,
                                                  @Valid @RequestBody PackageSettingsWriteRequest req) {
        return catalogueService.updateSettings(tenantId, staffId, req);
    }

    /** FIN-025: the price-list heads a package component can be linked to (its tax class comes from the head). */
    @GetMapping("/charge-heads")
    @PreAuthorize("hasAuthority('packages:view')")
    public List<com.nabd.hms.packages.dto.ChargeHeadResponse> chargeHeads(@CurrentTenant UUID tenantId) {
        return catalogueService.chargeHeads(tenantId);
    }

    @PostMapping("/sell")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('packages:create')")
    public InstanceResponse sell(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @Valid @RequestBody SellPackageRequest req,
                                 jakarta.servlet.http.HttpServletRequest http) {
        return instanceService.sell(tenantId, staffId, req, com.nabd.hms.common.RequestMeta.clientIp(http));
    }

    /** FIN-026: the patient agrees the instalment schedule (desk, or the patient-edge relay with channel 'whatsapp'). */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/instances/{id}/plan/agree")
    @PreAuthorize("hasAuthority('packages:create')")
    public java.util.Map<String, Object> agreePlan(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                                                   @Valid @RequestBody com.nabd.hms.packages.dto.PaymentPlanRequests.Agree req) {
        return planService.agree(tenantId, staffId, id, req);
    }

    /** FIN-026: collect instalment {seq} (in order), by any method. */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/instances/{id}/plan/instalments/{seq}/pay")
    @PreAuthorize("hasAuthority('packages:create')")
    public com.nabd.hms.packages.dto.PaymentPlanResponse payInstalment(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId,
            @PathVariable UUID id, @PathVariable int seq, @Valid @RequestBody com.nabd.hms.packages.dto.PaymentPlanRequests.PayInstalment req) {
        return planService.payInstalment(tenantId, staffId, id, seq, req);
    }

    @GetMapping("/instances")
    @PreAuthorize("hasAuthority('packages:view')")
    public List<InstanceResponse> listInstances(@CurrentTenant UUID tenantId,
                                                @RequestParam(required = false) UUID patientId) {
        return instanceService.list(tenantId, patientId);
    }

    @GetMapping("/instances/{id}")
    @PreAuthorize("hasAuthority('packages:view')")
    public InstanceResponse getInstance(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        return instanceService.detail(tenantId, id);
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/instances/items/{itemId}/book")
    @PreAuthorize("hasAuthority('packages:edit')")
    public InstanceResponse book(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID itemId) {
        return instanceService.book(tenantId, staffId, itemId);
    }

    @PostMapping("/instances/items/{itemId}/redeem")
    @PreAuthorize("hasAuthority('packages:edit')")
    public InstanceResponse redeem(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID itemId) {
        return instanceService.redeem(tenantId, staffId, itemId);
    }

    @PostMapping("/instances/{id}/extend")
    @PreAuthorize("hasAuthority('packages:approve')")
    public InstanceResponse extend(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody ExtendRequest req) {
        return instanceService.extend(tenantId, staffId, id, req);
    }

    @GetMapping("/expiring-soon")
    @PreAuthorize("hasAuthority('packages:view')")
    public List<ExpiringSoonResponse> expiringSoon(@CurrentTenant UUID tenantId) {
        return instanceService.expiringSoon(tenantId);
    }

    @PostMapping("/instances/{id}/send-reminder")
    @PreAuthorize("hasAuthority('packages:edit')")
    public InstanceResponse sendReminder(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id) {
        return instanceService.sendReminder(tenantId, staffId, id);
    }

    @GetMapping("/instances/{id}/refund-preview")
    @PreAuthorize("hasAuthority('packages:view')")
    public RefundPreviewResponse refundPreview(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        return instanceService.refundPreview(tenantId, id);
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/instances/{id}/refund")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('packages:edit')")
    public RefundResponse requestRefund(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody RefundRequestRequest req) {
        return instanceService.requestRefund(tenantId, staffId, id, req);
    }

    @GetMapping("/refunds")
    @PreAuthorize("hasAuthority('packages:view')")
    public List<RefundResponse> listRefunds(@CurrentTenant UUID tenantId) {
        return instanceService.listRefunds(tenantId);
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/refunds/{id}/approve")
    @PreAuthorize("hasAuthority('packages:approve')")
    public RefundResponse approveRefund(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                                        @Valid @RequestBody(required = false) com.nabd.hms.packages.dto.ApproveRefundRequest req) {
        return instanceService.approveRefund(tenantId, staffId, id, req == null ? null : req.expectedAmount());
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/refunds/{id}/reject")
    @PreAuthorize("hasAuthority('packages:approve')")
    public RefundResponse rejectRefund(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                                       @Valid @RequestBody com.nabd.hms.packages.dto.RejectRefundRequest req) {
        return instanceService.rejectRefund(tenantId, staffId, id, req.reason());
    }

    @GetMapping("/liability")
    @PreAuthorize("hasAuthority('packages:view')")
    public LiabilityResponse liability(@CurrentTenant UUID tenantId) {
        return instanceService.liability(tenantId);
    }

    /** FIN-029: ask to move the remaining sessions to a family member; the holder's code goes to the holder's own number. */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/instances/{id}/transfers")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('packages:edit')")
    public PackageTransferDtos.TransferResponse requestTransfer(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId,
            @PathVariable UUID id, @Valid @RequestBody PackageTransferDtos.TransferRequest req) {
        return transferService.request(tenantId, staffId, id, req.recipientPatientId());
    }

    /** FIN-029: the holder's code completes the transfer (single use). */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/transfers/{id}/confirm")
    @PreAuthorize("hasAuthority('packages:edit')")
    public PackageTransferDtos.ConfirmResponse confirmTransfer(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId,
            @PathVariable UUID id, @Valid @RequestBody PackageTransferDtos.ConfirmRequest req) {
        return transferService.confirm(tenantId, staffId, id, req.otp());
    }

    /** FIN-029: the holder's linked family, for the recipient picker. */
    @GetMapping("/instances/{id}/transfer-candidates")
    @PreAuthorize("hasAuthority('packages:view')")
    public List<com.nabd.hms.patient.api.FamilyLinks.Member> transferCandidates(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        return transferService.candidates(tenantId, id);
    }

    /** FIN-029: upgrade or downgrade to another package, crediting the unused sessions. */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/instances/{id}/change")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('packages:create')")
    public PackageTransferDtos.ChangeResponse change(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId,
            @PathVariable UUID id, @Valid @RequestBody PackageTransferDtos.ChangeRequest req) {
        return changeService.change(tenantId, staffId, id, req);
    }

    /** FIN-029: the credit preview shown before a change is confirmed. */
    @GetMapping("/instances/{id}/change-preview")
    @PreAuthorize("hasAuthority('packages:create')")
    public PackageTransferDtos.ChangePreview changePreview(@CurrentTenant UUID tenantId, @PathVariable UUID id, @RequestParam UUID targetPackageId) {
        return changeService.preview(tenantId, id, targetPackageId);
    }
}
