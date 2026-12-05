package com.nabd.hms.pharmacy.dto;

import java.util.List;

/** PHL-030: a page of an item's stock movements, newest first; nextCursor is null on the last page. */
public record PharmacyStockMovementPage(List<PharmacyStockMovementResponse> items, String nextCursor) {
}
