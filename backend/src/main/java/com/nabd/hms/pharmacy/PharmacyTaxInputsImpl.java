package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.pharmacy.api.PharmacyTaxInputs;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** PHL-021: pharmacy's side of the tax contract. No tax is computed here. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class PharmacyTaxInputsImpl implements PharmacyTaxInputs {

    private static final java.time.format.DateTimeFormatter EXPIRY = java.time.format.DateTimeFormatter.ofPattern("MM/yyyy");
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final PharmacyTaxInputsRepository repo;
    private final TenantContext tenant;

    private final PharmacyRepository pharmacy;
    private final com.nabd.hms.clinical.api.DrugScheduleLookup drugs;

    PharmacyTaxInputsImpl(PharmacyTaxInputsRepository repo, TenantContext tenant, PharmacyRepository pharmacy,
                          com.nabd.hms.clinical.api.DrugScheduleLookup drugs) {
        this.pharmacy = pharmacy;
        this.drugs = drugs;
        this.repo = repo;
        this.tenant = tenant;
    }

    @Override
    public Map<UUID, Inputs> inputs(Collection<UUID> itemIds) {
        Map<UUID, Inputs> out = new HashMap<>();
        repo.inputs(tenant.current(), itemIds).forEach((id, r) -> out.put(id, new Inputs(r.priceInclusive(), r.zeroRated())));
        return out;
    }

    @Override
    public java.util.Set<UUID> rxOnly(Collection<UUID> itemIds) {
        java.util.Set<UUID> out = new java.util.HashSet<>();
        if (itemIds.isEmpty()) return out;
        UUID t = tenant.current();
        List<PharmacyModels.RuleRow> rx = pharmacy.rulesForMarket(pharmacy.tenantMarket(t)).stream().filter(PharmacyModels.RuleRow::requiresRx).toList();
        for (var f : repo.rxFacts(t, itemIds)) {
            boolean byClass = f.scheduleClass() != null && rx.stream().anyMatch(r -> r.code().equals(f.scheduleClass()));
            boolean byDrug = f.drugId() != null && drugs.scheduleFlags(f.drugId()).stream()
                    .anyMatch(flag -> rx.stream().anyMatch(r -> flag.equals(r.drugMasterFlag())));
            if (f.isRx() || byClass || byDrug) out.add(f.id());
        }
        return out;
    }

    @Override
    public void requireWithinMrp(UUID itemId, BigDecimal unitPrice) {
        repo.mrp(tenant.current(), itemId).ifPresent(mrp -> {
            if (unitPrice.compareTo(mrp) > 0) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "price-above-mrp", "Price above MRP",
                        "The selling price cannot be higher than the MRP (" + mrp.toPlainString() + ").", Map.of("mrp", mrp));
            }
        });
    }

    @Override
    public Map<UUID, String> batchLines(UUID invoiceId) {
        Map<UUID, List<PharmacyTaxInputsRepository.SoldBatch>> byItem = new java.util.LinkedHashMap<>();
        for (var b : repo.soldBatches(tenant.current(), invoiceId)) byItem.computeIfAbsent(b.itemId(), k -> new java.util.ArrayList<>()).add(b);
        Map<UUID, String> out = new HashMap<>();
        byItem.forEach((item, bs) -> out.put(item, bs.stream().map(b -> "Batch " + b.batchNo() + " Exp " + EXPIRY.format(b.expiry())
                + (bs.size() > 1 ? " x" + b.qty() : "")).collect(java.util.stream.Collectors.joining("\n"))));
        return out;
    }

    @Override
    public List<String> licenceLines() {
        Map<String, String> m = new TreeMap<>();
        repo.licenceJson(tenant.current()).ifPresent(json -> {
            try {
                m.putAll(JSON.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() { }));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                // an unreadable licence blob prints no licence line rather than failing the invoice
            }
        });
        return m.entrySet().stream().filter(e -> e.getValue() != null && !e.getValue().isBlank())
                .map(e -> "Drug licence " + e.getKey() + ": " + e.getValue()).toList();
    }
}
