package com.nabd.hms.billing.document;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.patient.api.SecureDocumentLinks;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** FIN-012: the invoice / receipt PDF. */
@RestController
@RequestMapping("/v1/billing")
class InvoiceDocumentController {

    record SendRequest(UUID recipientPatientId, @Pattern(regexp = "^[a-z]{2,3}(-[A-Za-z0-9]{2,8})?$") String language) {
    }

    private final InvoiceDocumentService service;
    private final InvoiceSendService sender;

    InvoiceDocumentController(InvoiceDocumentService service, InvoiceSendService sender) {
        this.service = service;
        this.sender = sender;
    }

    /** IDC-015: the A4 invoice as an OTP-protected secure link to the patient (default) or their guardian / GUARDIAN-scope caregiver. */
    @Idempotent
    @PostMapping("/invoices/{id}/document/send")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('billing:view')")
    SecureDocumentLinks.Issued send(@AuthenticationPrincipal Jwt jwt, HttpServletRequest http, @PathVariable UUID id,
                                    @Valid @RequestBody(required = false) SendRequest req) {
        return sender.send(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id, req == null ? null : req.recipientPatientId(), req == null ? null : req.language());
    }

    @GetMapping(value = "/invoices/{id}/document", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("hasAuthority('billing:view')")
    ResponseEntity<byte[]> document(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                    @RequestParam(defaultValue = "a4") String layout, @RequestParam(defaultValue = "invoice") String kind) {
        byte[] pdf = service.document(id, layout, kind, UUID.fromString(jwt.getSubject()));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(kind + "-" + layout + ".pdf").build().toString())
                .body(pdf);
    }
}
