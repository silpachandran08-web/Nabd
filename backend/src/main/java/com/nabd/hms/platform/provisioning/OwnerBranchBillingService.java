package com.nabd.hms.platform.provisioning;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

import com.nabd.hms.platform.provisioning.ProvisioningRepository.OwnerLink;

/**
 * PLT-025: the owner sets how a branch bills: through the group registration (GSTIN) or its own. A branch in another state than
 * the group GSTIN is refused 422 STATE_GSTIN_REQUIRED and the UI asks for that state's GSTIN. Owner only (built-in Owner role of the
 * brand's owner account), in India only; once a number has been issued from the branch's series the registration is fixed (409).
 * Not transactional itself: the caller's clinic and the branch are separate tenant transactions (TenantScope).
 */
@Service
class OwnerBranchBillingService {

    record Settings(UUID tenantId, String taxMode, String stateCode) {
    }

    private final ProvisioningRepository repo;
    private final TenantContext tenantContext;
    private final TenantScope tenantScope;
    private final JdbcTemplate jdbc;
    private final AuditService audit;

    OwnerBranchBillingService(ProvisioningRepository repo, TenantContext tenantContext, TenantScope tenantScope, JdbcTemplate jdbc, AuditService audit) {
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.tenantScope = tenantScope;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    Settings update(UUID callerTenant, UUID staffId, String ip, UUID branchId, String mode, String stateCode, String gstin) {
        OwnerLink owner = tenantScope.run(callerTenant, () -> repo.ownerLink(callerTenant, staffId)).orElseThrow(() ->
                new ApiException(HttpStatus.FORBIDDEN, "NOT_OWNER", "NOT_OWNER", "Only the clinic owner can change a branch's billing."));
        if (!"IN".equals(owner.region())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "BILLING_SETTINGS_IN_ONLY", "BILLING_SETTINGS_IN_ONLY",
                    "Branch GSTIN settings apply to India only.");
        }
        if ("own".equals(mode) && (gstin == null || gstin.isBlank())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "GSTIN_REQUIRED", "GSTIN_REQUIRED", "Enter the GSTIN of this branch's state.");
        }
        Settings out = inBranchScope(branchId, () -> {
            String outcome = jdbc.queryForObject("SELECT owner_set_branch_billing(?,?,?,?,?)", String.class, owner.ownerId(), branchId, mode, stateCode,
                    "own".equals(mode) ? gstin.trim().toUpperCase() : null);
            switch (outcome) {
                case "OK" -> { }
                case "NOT_FOUND" -> throw ApiException.notFound();
                case "STATE_GSTIN_REQUIRED" -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "STATE_GSTIN_REQUIRED", "STATE_GSTIN_REQUIRED",
                        "The group GSTIN is for another state. Enter the GSTIN registered in this branch's state.", Map.of("stateCode", stateCode));
                case "GROUP_GSTIN_MISSING" -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "GROUP_GSTIN_MISSING", "GROUP_GSTIN_MISSING",
                        "No group GSTIN is on file; choose this branch's own GSTIN.");
                case "GSTIN_STATE_MISMATCH" -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "GSTIN_STATE_MISMATCH", "GSTIN_STATE_MISMATCH",
                        "The GSTIN does not belong to the selected state.", Map.of("stateCode", stateCode));
                default -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, outcome, outcome, "No legal entity is on file to register this GSTIN under.");
            }
            UUID reg = jdbc.queryForObject("SELECT tax_registration_id FROM tenants WHERE id = ?", UUID.class, branchId);
            // lock the series so a first invoice cannot race the change; a used series keeps its registration (the rollback undoes the definer's update)
            Boolean used = jdbc.queryForObject("SELECT COALESCE(bool_or(next_number > 1 AND tax_registration_id IS DISTINCT FROM ?), false) FROM " +
                    "(SELECT next_number, tax_registration_id FROM invoice_series WHERE tenant_id = ? FOR UPDATE) q", Boolean.class, reg, branchId);
            if (Boolean.TRUE.equals(used)) {
                throw new ApiException(HttpStatus.CONFLICT, "SERIES_IN_USE", "SERIES_IN_USE",
                        "Invoices have already been issued for this branch; its GSTIN can no longer change.");
            }
            jdbc.update("UPDATE invoice_series SET tax_registration_id = ? WHERE tenant_id = ? AND next_number = 1", reg, branchId);
            return new Settings(branchId, mode, stateCode);
        });
        tenantScope.run(callerTenant, () -> audit.record(callerTenant, "staff", staffId, owner.staffName(), "Owner", ip, "organization.branch_billing_set",
                "tenant", branchId, null, Map.of("taxMode", mode, "stateCode", stateCode)));
        return out;
    }

    /** The request's transaction binder pins the caller's tenant; the branch write runs with no signed-in context so TenantScope binds the branch (worker-style). */
    private <T> T inBranchScope(UUID branchId, java.util.function.Supplier<T> work) {
        var saved = org.springframework.security.core.context.SecurityContextHolder.getContext();
        org.springframework.security.core.context.SecurityContextHolder.setContext(org.springframework.security.core.context.SecurityContextHolder.createEmptyContext());
        try {
            return tenantScope.run(branchId, work);
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.setContext(saved);
        }
    }
}
