"use client";

// FIN-008 / FEF-037: checkout shows the server's tax quote (POST /billing/quotes), never client tax maths, so the preview is the bill.
import { useEffect, useState } from "react";
import { api, errorText } from "./api.ts";

export type QuoteTax = { type: string; rate: number; amountMinor: number };
export type Quote = {
  currency: string; documentType: "invoice" | "bill_of_supply";
  lines: { chargeCode: string; discountMinor: number; taxableMinor: number; taxes: QuoteTax[] }[];
  totals: { subtotalMinor: number; discountMinor: number; taxMinor: number; roundOffMinor: number; totalMinor: number };
};
export type QuoteState = { quote: Quote | null; loading: boolean; error: string | null };

export const ZERO_TOTALS: Quote["totals"] = { subtotalMinor: 0, discountMinor: 0, taxMinor: 0, roundOffMinor: 0, totalMinor: 0 };

/** `body` null (empty cart) means nothing to quote. The request is debounced and a stale answer never overwrites a newer one. */
export function useQuote(body: { lines: unknown[]; discounts?: unknown[] } | null, failText: string, delayMs = 300): QuoteState {
  const key = body && body.lines.length > 0 ? JSON.stringify(body) : null;
  const [state, setState] = useState<QuoteState>({ quote: null, loading: false, error: null });
  useEffect(() => {
    /* eslint-disable react-hooks/set-state-in-effect -- the quote is fetched state: reset when the cart empties, flag loading before the debounced call */
    if (key === null) { setState({ quote: null, loading: false, error: null }); return; }
    let stale = false;
    setState((s) => ({ ...s, loading: true, error: null }));
    /* eslint-enable react-hooks/set-state-in-effect */
    const t = setTimeout(() => {
      api.post<Quote>("/billing/quotes", JSON.parse(key))
        .then((quote) => { if (!stale) setState({ quote, loading: false, error: null }); })
        .catch((e) => { if (!stale) setState({ quote: null, loading: false, error: errorText(e, failText) }); });
    }, delayMs);
    return () => { stale = true; clearTimeout(t); };
  }, [key, failText, delayMs]);
  return state;
}
