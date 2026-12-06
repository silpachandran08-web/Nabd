package com.nabd.hms.pharmacy.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * PHL-035: the counter's offline copy, full (sinceSeq absent or 0) or delta by change_seq. {@code seq} is the cursor to send as the
 * next sinceSeq. {@code deletes} are ids the device must drop (item no longer sellable, batch no longer sellable). No customer data.
 */
public record PharmacySnapshotResponse(long seq, boolean full, List<Item> items, List<Batch> batches, List<Price> prices,
                                       List<Rule> rules, Deletes deletes) {

    @io.swagger.v3.oas.annotations.media.Schema(name = "PharmacySnapshotItem")
    public record Item(String id, String code, String name, String generic, String gtin, @JsonProperty("class") String scheduleClass,
                       boolean isRx, int onHand) {
    }

    /** status is always "active" in a snapshot (the rest go to deletes); expiryDate null = expiry unknown. */
    public record Batch(String id, String itemId, String batchNo, LocalDate expiryDate, BigDecimal mrp, int qtyOnHand, String status) {
    }

    /** Tax inputs are the stored ones; the device never computes a legal tax figure from them (the server recomputes on sync). */
    public record Price(String itemId, BigDecimal price, BigDecimal mrp, BigDecimal taxRatePercent, String taxCategory,
                        boolean taxInclusive, boolean zeroRated, String hsnCode, LocalDate effectiveFrom, LocalDate effectiveTo) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "PharmacySnapshotRule")
    public record Rule(@JsonProperty("class") String scheduleClass, String label, boolean requiresRx, String register,
                       boolean ackRequired, boolean pharmacistWarning) {
    }

    public record Deletes(List<String> items, List<String> batches) {
    }
}
