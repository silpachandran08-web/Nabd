// FIN-030: approved estimate items the cashier adds in one tap ("From estimate EST-0012").
export type EstimateChip = { estimateItemId: string; estimateNumber: string; chargeCode: string; description: string; quantity: number; unitPriceMinor: number; currency: string };

/** Items already on the bill are not offered again. */
export function visibleChips(chips: EstimateChip[], billed: { estimateItemId?: string }[]): EstimateChip[] {
  const used = new Set(billed.map((b) => b.estimateItemId).filter(Boolean));
  return chips.filter((c) => !used.has(c.estimateItemId));
}

// shortcut: minor unit assumed 1/100; the server prices the line from the estimate anyway, upgrade if a 3-decimal currency shows this wrong.
export function chipLine(c: EstimateChip, taxRatePercent: number) {
  return { chargeCode: c.chargeCode, chargeName: c.description, category: "Service", quantity: c.quantity, unitPrice: c.unitPriceMinor / 100 / c.quantity, taxRatePercent, estimateItemId: c.estimateItemId };
}
