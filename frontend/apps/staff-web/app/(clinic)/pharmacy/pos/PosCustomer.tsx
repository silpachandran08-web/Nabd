"use client";

import { useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { api, ApiError, errorText, intentKeys } from "../../../lib/api";
import { CONSENT_BASES, customerProblem, purchaseText, worthLooking, type ConsentBasis, type Customer } from "./customerRules";
import { formatClinicTime } from "../../../lib/clinicTime";
import co from "../../checkout/checkout.module.css";
import styles from "./posCustomer.module.css";

// PHL-033: the customer chip in the counter sale's header. Find a returning customer by phone or name (their last five purchases show
// under the result), add a new one with name and phone only (the privacy notice is shown first and the lawful basis recorded), and,
// only when an H1 item is in the cart, ask for the address the register needs. Rendered by the caller only with pharmacy:dispense;
// the sale never depends on it (no customer = an anonymous counter sale).
export default function PosCustomer({ customer, onChange, needAddress, disabled }: {
  customer: Customer | null;
  onChange: (c: Customer | null) => void;
  needAddress: boolean;
  disabled?: boolean;
}) {
  const t = useTranslations("checkout.customer");
  const [open, setOpen] = useState(false);
  const [q, setQ] = useState("");
  const [hits, setHits] = useState<Customer[] | null>(null);
  const [looking, setLooking] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [adding, setAdding] = useState(false);
  const [name, setName] = useState("");
  const [phone, setPhone] = useState("");
  const [basis, setBasis] = useState<ConsentBasis>("consent");
  const [shown, setShown] = useState(false);
  const [address, setAddress] = useState("");
  const [busy, setBusy] = useState(false);
  const keys = useRef(intentKeys());
  const seq = useRef(0);

  // Ask as the pharmacist types; a slow answer to an older query never replaces a newer one.
  const active = worthLooking(q);
  useEffect(() => {
    if (!open || adding || !active) return;
    const mine = ++seq.current;
    const timer = setTimeout(() => {
      setLooking(true);
      api.get<Customer[]>(`/pharmacy/customers?q=${encodeURIComponent(q.trim())}`).then(
        (r) => { if (mine === seq.current) { setHits(r); setError(null); setLooking(false); } },
        (e) => { if (mine === seq.current) { setHits(null); setError(errorText(e, t("lookupFailed"))); setLooking(false); } },
      );
    }, 150);
    return () => clearTimeout(timer);
  }, [q, open, adding, active, t]);

  function pick(c: Customer) {
    onChange(c);
    setOpen(false);
    setQ("");
    setHits(null);
  }

  async function add(e: React.FormEvent) {
    e.preventDefault();
    const bad = customerProblem({ name, phone, basis, noticeShown: shown });
    if (bad) { setError(t(bad)); return; }
    setBusy(true);
    setError(null);
    const body = { name: name.trim(), phone: phone.trim(), consentBasis: basis, noticeShown: shown };
    try {
      const res = await api.post<{ customer: Customer; created: boolean }>("/pharmacy/customers", body, { idempotencyKey: keys.current.get("add", body) });
      keys.current.done("add");
      setAdding(false);
      setName(""); setPhone(""); setShown(false);
      pick(res.customer);
    } catch (err) {
      setError(err instanceof ApiError && err.detail ? err.detail : errorText(err, t("addFailed")));
    } finally {
      setBusy(false);
    }
  }

  async function saveAddress(e: React.FormEvent) {
    e.preventDefault();
    if (!customer) return;
    if (!address.trim()) { setError(t("needAddress")); return; }
    setBusy(true);
    setError(null);
    try {
      onChange(await api.patch<Customer>(`/pharmacy/customers/${customer.patientId}/address`, { address: address.trim() }));
      setAddress("");
    } catch (err) {
      setError(errorText(err, t("addressFailed")));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className={styles.wrap} data-testid="pos-customer">
      {customer ? (
        <div className={styles.chip}>
          <span className={styles.chipName}>{customer.name}</span>
          <span className={styles.meta}>{customer.phoneMasked}</span>
          <button type="button" className={co.backBtn} disabled={disabled} onClick={() => onChange(null)} aria-label={t("clear", { name: customer.name })}>{t("clearShort")}</button>
        </div>
      ) : (
        <button type="button" className={co.backBtn} disabled={disabled} aria-expanded={open} onClick={() => setOpen((v) => !v)} data-testid="pos-customer-open">{t("choose")}</button>
      )}
      {customer && needAddress && (
        <form className={styles.panel} onSubmit={saveAddress} aria-label={t("addressTitle")}>
          <p className={styles.meta} role="status" data-testid="pos-customer-address-wait">{t("addressWhy")}</p>
          <input className={styles.input} aria-label={t("address")} placeholder={t("address")} maxLength={300} value={address} onChange={(e) => setAddress(e.target.value)} />
          <button type="submit" className={co.backBtn} disabled={busy}>{t("saveAddress")}</button>
        </form>
      )}
      {!customer && open && !adding && (
        <div className={styles.panel}>
          <input className={styles.input} type="search" autoFocus autoComplete="off" aria-label={t("search")} placeholder={t("search")} value={q} onChange={(e) => setQ(e.target.value)} />
          {active && looking && <p className={styles.meta} role="status">{t("looking")}</p>}
          {active && hits && hits.length === 0 && !looking && <p className={styles.meta} role="status">{t("none")}</p>}
          <ul className={styles.list} aria-label={t("results")}>
            {(active ? hits ?? [] : []).map((c) => (
              <li key={c.patientId}>
                <button type="button" className={styles.hit} onClick={() => pick(c)}>
                  <span className={styles.chipName}>{c.name}</span> <span className={styles.meta}>{c.phoneMasked}</span>
                  <span className={styles.past}>
                    {c.lastPurchases.length === 0 ? t("noPurchases") : c.lastPurchases.map((p) => (
                      <span key={p.invoiceId} className={styles.meta}>{formatClinicTime(p.purchasedAt)} · {purchaseText(p)}</span>
                    ))}
                  </span>
                </button>
              </li>
            ))}
          </ul>
          <button type="button" className={co.backBtn} onClick={() => { setAdding(true); setError(null); }} data-testid="pos-customer-new">{t("addNew")}</button>
        </div>
      )}
      {!customer && open && adding && (
        <form className={styles.panel} onSubmit={add} aria-label={t("addTitle")}>
          <input className={styles.input} aria-label={t("name")} placeholder={t("name")} maxLength={120} autoFocus value={name} onChange={(e) => setName(e.target.value)} />
          <input className={styles.input} aria-label={t("phone")} placeholder={t("phone")} inputMode="tel" maxLength={20} value={phone} onChange={(e) => setPhone(e.target.value)} />
          <p className={styles.notice} data-testid="pos-customer-notice">{t("notice")}</p>
          <label className={styles.row}>{t("basis")}
            <select className={styles.input} value={basis} onChange={(e) => setBasis(e.target.value as ConsentBasis)}>
              {CONSENT_BASES.map((b) => <option key={b} value={b}>{t(`basisOptions.${b}`)}</option>)}
            </select>
          </label>
          <label className={styles.row}>
            <input type="checkbox" checked={shown} onChange={(e) => setShown(e.target.checked)} />
            <span>{t("noticeShown")}</span>
          </label>
          <div className={styles.row}>
            <button type="submit" className={co.checkoutBtn} disabled={busy}>{busy ? t("adding") : t("add")}</button>
            <button type="button" className={co.backBtn} onClick={() => { setAdding(false); setError(null); }}>{t("back")}</button>
          </div>
        </form>
      )}
      {error && <p className={co.errorState} role="alert">{error}</p>}
    </div>
  );
}

export type { Customer } from "./customerRules";
