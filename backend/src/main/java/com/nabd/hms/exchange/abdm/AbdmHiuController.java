package com.nabd.hms.exchange.abdm;

import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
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
import com.nabd.hms.common.TenantContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * IDC-059: the doctor's side of an ABDM HIU request: raise it (idempotent per Idempotency-Key), follow its status, and read what came back in a read-only panel.
 * Only a doctor (a clinician) raises one; the record panel is read-only and tags every item "ABDM". The clinic's ABDM switch, a verified facility id and the
 * patient's ABHA address are checked when the request is raised (409 abdm-not-enabled / hfr-not-verified, 422 no-abha).
 */
@RestController
@RequestMapping("/v1/exchange/abdm/consent-requests")
class AbdmHiuController {

    private static final JsonMapper JSON = new JsonMapper();

    @Schema(name = "Idc059ConsentRequestCreate")
    record CreateRequest(@NotNull UUID patientId, @NotNull @Pattern(regexp = "^[A-Za-z0-9_.-]{1,64}$", flags = Pattern.Flag.CASE_INSENSITIVE) String purpose,
                         @NotEmpty @Size(max = 7) List<@NotNull String> hiTypes, @NotNull Instant from, @NotNull Instant to, @NotNull Instant expiry) {
    }

    @Schema(name = "Idc059ConsentRequestCreated")
    record Created(UUID requestId) {
    }

    @Schema(name = "Idc059ConsentRequestView")
    record RequestView(UUID id, UUID patientId, String purpose, List<String> hiTypes, Instant dataFrom, Instant dataTo, Instant expiry, String status, String failureCode,
                       Instant eraseAt, Instant receivedAt, Instant recordsErasedAt, Instant createdAt) {
    }

    @Schema(name = "Idc059OutsideItem")
    record ItemView(UUID id, String source, String careContext, String resourceType, String title, Instant effectiveAt, JsonNode resource) {
    }

    @Schema(name = "Idc059OutsideRecords")
    record RecordsView(UUID requestId, UUID patientId, String status, Instant eraseAt, List<ItemView> items) {
    }

    private final AbdmHiuService service;
    private final TenantContext tenantContext;

    AbdmHiuController(AbdmHiuService service, TenantContext tenantContext) {
        this.service = service;
        this.tenantContext = tenantContext;
    }

    @Idempotent
    @PostMapping
    @PreAuthorize("hasAuthority('clinical:edit')")
    @ResponseStatus(HttpStatus.CREATED)
    Created create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateRequest req) {
        UUID tenant = tenantContext.current();
        UUID id = service.create(UUID.fromString(jwt.getSubject()), new AbdmHiuService.CreateCmd(req.patientId(), req.purpose(), req.hiTypes(), req.from(), req.to(), req.expiry()));
        service.startSend(tenant, id); // the request is saved; the gateway call (and its retries) run outside the request's transaction
        return new Created(id);
    }

    @GetMapping
    @PreAuthorize("hasAuthority('clinical:view')")
    @PhiRead(value = "abdm_hiu_request_list", key = "patientId")
    List<RequestView> list(@RequestParam(required = false) UUID patientId) {
        return service.list(patientId).stream().map(AbdmHiuController::view).toList();
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('clinical:view')")
    @PhiRead(value = "abdm_hiu_request", key = "patientId")
    RequestView get(@PathVariable UUID id) {
        return view(service.get(id));
    }

    @GetMapping("/{id}/records")
    @PreAuthorize("hasAuthority('clinical:view')")
    @PhiRead(value = "abdm_hiu_records", key = "patientId")
    RecordsView records(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        AbdmHiuService.Viewed v = service.view(id, UUID.fromString(jwt.getSubject()));
        return new RecordsView(id, v.request().patientId(), v.request().status(), v.request().eraseAt(),
                v.items().stream().map(i -> new ItemView(i.id(), "ABDM", i.careContext(), i.resourceType(), i.title(), i.effectiveAt(), JSON.readTree(i.body()))).toList());
    }

    private static RequestView view(HiuStore.Row r) {
        return new RequestView(r.id(), r.patientId(), r.purposeCode(), r.hiTypes(), r.from(), r.to(), r.expiry(), r.status(), r.failureCode(), r.eraseAt(), r.receivedAt(),
                r.recordsErasedAt(), r.createdAt());
    }
}
