package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.RegisterDtos;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PHL-022: the statutory controlled-drug registers (Schedule H1 and the other types), for the pharmacist and the inspector. */
@RestController
@RequestMapping("/v1/pharmacy/registers/{type}")
public class ControlledRegisterController {

    private final ControlledRegisterService service;

    ControlledRegisterController(ControlledRegisterService service) {
        this.service = service;
    }

    /** Entries in statutory order (seq) whose entry date is in [from, to] (default: the last 30 days); 404 for an unknown register type. */
    @GetMapping
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:register')")
    public RegisterDtos.Page list(@AuthenticationPrincipal Jwt jwt, HttpServletRequest http, @PathVariable String type, @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                  @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit) {
        return service.list(type, from, to, cursor, limit, UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }

    /** The inspector's copy: format=pdf (statutory column order) or csv. */
    @GetMapping("/export")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:register')")
    public ResponseEntity<byte[]> export(@AuthenticationPrincipal Jwt jwt, HttpServletRequest http, @PathVariable String type, @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                         @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                         @RequestParam(defaultValue = "pdf") String format) {
        RegisterDtos.Export x = service.export(type, from, to, format, UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
        return ResponseEntity.ok().header("Content-Type", x.contentType())
                .header("Content-Disposition", "attachment; filename=\"" + x.filename() + "\"").body(x.body());
    }

    /** A correcting entry that references the original (the original is never changed); 404 when the original is not in this register. */
    @Idempotent
    @PostMapping("/corrections")
    @ResponseStatus(HttpStatus.CREATED)
    @com.nabd.hms.organization.api.RequiresEntitlement("pharmacy_inhouse")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:register')")
    public RegisterDtos.Entry correct(@AuthenticationPrincipal Jwt jwt, @PathVariable String type, @Valid @RequestBody RegisterDtos.CorrectionRequest req,
                                      HttpServletRequest http) {
        return service.correct(type, req, UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }

    /** PHL-024: per batch, the register's running balance against the stock on hand; flagId is set while a nightly mismatch is open. */
    @GetMapping("/balances")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:register')")
    public List<RegisterDtos.Balance> balances(@PathVariable String type) {
        return service.balances(type);
    }

    /** PHL-024: recomputes the register's hash chain; brokenAtSeq names the first row altered behind the application's back. */
    @GetMapping("/verify")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:register')")
    public RegisterDtos.ChainCheck verify(@PathVariable String type) {
        return service.verifyChain(type);
    }

    /** PHL-024: closes a mismatch flag with a note; 409 while the register and the batch still differ. */
    @PostMapping("/flags/{flagId}/resolve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:register')")
    public void resolve(@AuthenticationPrincipal Jwt jwt, HttpServletRequest http, @PathVariable String type, @PathVariable UUID flagId,
                        @Valid @RequestBody RegisterDtos.FlagResolution req) {
        service.resolveFlag(type, flagId, req, UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }
}
