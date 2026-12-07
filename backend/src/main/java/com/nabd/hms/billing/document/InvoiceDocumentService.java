package com.nabd.hms.billing.document;

import com.nabd.hms.billing.CheckoutService;
import com.nabd.hms.billing.dto.InvoiceResponse;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * FIN-012: renders an invoice or receipt once per invoice version and layout, stores it, and returns the stored bytes on every
 * later call (so a reprint after a price change shows the original issue). Invoice version = invoices.version (moves with every
 * payment or totals change); receipt version = number of payments.
 */
@Service
public class InvoiceDocumentService {

    private static final Set<String> KINDS = Set.of("invoice", "receipt");

    private final CheckoutService checkout;
    private final InvoiceDocumentRepository repo;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final com.nabd.hms.common.ClinicClock clock;
    private final com.nabd.hms.common.TenantContext tenantContext;
    private final com.nabd.hms.pharmacy.api.PharmacyTaxInputs pharmacy;
    private final com.nabd.hms.organization.api.RegionRules regions;
    private final com.nabd.hms.billing.einvoice.EinvoiceService einvoices; // FIN-011
    private final com.nabd.hms.organization.api.CalendarProfiles calendar; // ADM-029: Hijri date beside the Gregorian one

    InvoiceDocumentService(CheckoutService checkout, InvoiceDocumentRepository repo, AuditService audit, ActorDirectory actors,
                           com.nabd.hms.common.ClinicClock clock, com.nabd.hms.common.TenantContext tenantContext,
                           com.nabd.hms.pharmacy.api.PharmacyTaxInputs pharmacy, com.nabd.hms.organization.api.RegionRules regions,
                           com.nabd.hms.billing.einvoice.EinvoiceService einvoices, com.nabd.hms.organization.api.CalendarProfiles calendar) {
        this.calendar = calendar;
        this.einvoices = einvoices;
        this.regions = regions;
        this.pharmacy = pharmacy;
        this.clock = clock;
        this.tenantContext = tenantContext;
        this.checkout = checkout;
        this.repo = repo;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    public byte[] document(UUID invoiceId, String layout, String kind, UUID staffId) {
        UUID tenantId = tenantContext.current();
        if (!KINDS.contains(kind) || !("a4".equals(layout) || "thermal80".equals(layout))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "layout must be a4 or thermal80 and kind invoice or receipt.");
        }
        InvoiceResponse inv = checkout.getInvoice(tenantId, invoiceId); // 404 for an unknown or foreign invoice
        boolean receipt = "receipt".equals(kind);
        if (receipt && inv.payments().isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "no-payment", "No payment yet", "A receipt needs at least one payment.");
        }
        int version = receipt ? inv.payments().size() : repo.invoiceVersion(tenantId, invoiceId);
        var stored = repo.find(tenantId, invoiceId, kind, layout, version);
        if (stored.isPresent()) {
            return stored.get();
        }
        boolean thermal = "thermal80".equals(layout);
        var lines = lines(tenantId, inv, kind, thermal ? 48 : 90);
        byte[] pdf = thermal ? SimplePdf.render(lines, 226.8f, 0, 12f, 7f, true) : SimplePdf.render(lines, 595.3f, 841.9f, 40f, 9f, false);
        String key = "tenants/" + tenantId + "/billing/" + invoiceId + "/" + kind + "-" + layout + "-v" + version + ".pdf";
        if (repo.store(tenantId, invoiceId, kind, layout, version, key, sha256(pdf), pdf)) {
            // COM-050: staffId is null when the document is first rendered for the patient's own request in chat
            String[] actor = staffId == null ? new String[]{"patient via edge", "patient-access-edge"}
                    : actors.findActor(tenantId, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
            audit.record(tenantId, staffId == null ? "system" : "staff", staffId, actor[0], actor[1], null, "billing.document_rendered", "invoice", invoiceId, null,
                    Map.of("kind", kind, "layout", layout, "version", version));
            return pdf;
        }
        return repo.find(tenantId, invoiceId, kind, layout, version).orElse(pdf);
    }

    /** The printed lines of an invoice or receipt; FIN-035's claim pack reuses them so the pack shows the same document. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    List<String> lines(UUID tenantId, InvoiceResponse inv, String kind, int cols) {
        UUID invoiceId = inv.id();
        // PHL-021: a pharmacy invoice (a line of a stocked item) carries the drug licence numbers in the header and the zero-rating reason on its lines
        var heads = repo.catalogueIds(tenantId, invoiceId);
        var pharmacyLines = pharmacy.inputs(heads.stream().filter(java.util.Objects::nonNull).distinct().toList());
        var supplier = repo.supplier(tenantId, clock.zone(tenantId));
        // PHL-019: a market without GST prints its VAT number instead of the GSTIN line (the regions table decides the regime)
        String[] vat = repo.vatIdentity(tenantId);
        String taxIdLine = "GST".equals(regions.region(vat[0]).taxRegime()) ? null : "VAT No: " + (vat[1] == null ? "not registered" : vat[1]);
        supplier = new InvoiceDocumentText.Supplier(supplier.legalName(), supplier.gstin(), supplier.stateCode(), supplier.zone(),
                pharmacyLines.isEmpty() ? List.of() : pharmacy.licenceLines(), taxIdLine, calendar.showHijri(tenantId));
        // PHL-019: a stocked line also says which batch it came from and when that expires
        Map<UUID, String> batches = pharmacyLines.isEmpty() ? Map.of() : pharmacy.batchLines(invoiceId);
        List<String> notes = heads.stream().map(h -> {
            String zero = h != null && pharmacyLines.containsKey(h) && pharmacyLines.get(h).zeroRated() ? com.nabd.hms.billing.tax.PharmacyTaxLines.ZERO_RATED_NOTE : null;
            String batch = h == null ? null : batches.get(h);
            return zero == null ? batch : batch == null ? zero : zero + "\n" + batch;
        }).toList();
        List<String> out = new java.util.ArrayList<>(InvoiceDocumentText.build(inv, supplier, kind,
                "receipt".equals(kind) ? repo.latestReceiptNumber(tenantId, invoiceId) : null, cols, repo.sacHsn(tenantId, invoiceId), notes));
        // FIN-011: IRN, Ack No and Ack date (or "IRN pending") of a B2B e-invoice, above the closing line
        if (!"receipt".equals(kind)) for (String l : einvoices.printLines(invoiceId)) out.addAll(out.size() - 1, InvoiceDocumentText.wrap(l, cols));
        return out;
    }

    private static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
