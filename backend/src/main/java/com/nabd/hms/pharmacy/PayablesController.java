package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.PayablesDtos;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PHL-028: what is owed to each supplier. pharmacy:payables is derived from pharmacy approve (the owner); External-mode clinics get 403. */
@RestController
@RequestMapping("/v1/pharmacy")
public class PayablesController {

    private final PayablesService service;

    PayablesController(PayablesService service) {
        this.service = service;
    }

    /** Balance and ageing per supplier (suppliers whose balance is not 0), the largest first. */
    @GetMapping("/payables")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:payables')")
    public List<PayablesDtos.SupplierPayable> payables(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return service.payables(asOf);
    }

    @GetMapping("/payables/{supplierId}/bills")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:payables')")
    public List<PayablesDtos.Bill> bills(@PathVariable UUID supplierId, @RequestParam(defaultValue = "false") boolean openOnly) {
        return service.bills(supplierId, openOnly);
    }

    /** Month ledger (bills, payments, debit notes) as CSV for the owner's accountant. */
    @GetMapping("/payables/export")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:payables')")
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "text/csv", schema = @Schema(type = "string")))
    public ResponseEntity<String> export(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String month, HttpServletRequest http) {
        String csv = service.export(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), month);
        String name = month == null || month.isBlank() ? "month" : month.replaceAll("[^0-9-]", "");
        return ResponseEntity.ok().contentType(MediaType.valueOf("text/csv"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"supplier-payables-" + name + ".csv\"").body(csv);
    }

    /** Records the supplier's invoice total on the receipt and returns it matched (matched, mismatch). */
    @PutMapping("/receipts/{receiptId}/supplier-bill")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:payables')")
    public PayablesDtos.Bill recordBill(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID receiptId, @Valid @RequestBody PayablesDtos.BillRequest req,
                                        HttpServletRequest http) {
        return service.recordBill(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), receiptId, req);
    }

    /** 422 over-allocation when an allocation is more than its bill has left, or the allocations are more than the payment. */
    @Idempotent
    @PostMapping("/supplier-payments")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:payables')")
    public ResponseEntity<PayablesDtos.Payment> pay(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PayablesDtos.PaymentRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.recordPayment(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req));
    }
}
