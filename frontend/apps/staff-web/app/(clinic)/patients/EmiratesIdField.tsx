"use client";

// ACC-036: Emirates ID input for UAE clinics. "Read card" shows only when the desk bridge answers (browsers cannot reach smart-card
// readers; a small signed local bridge on the desk PC does). The number is checked here (checksum) and by the server, which also
// warns when another patient already holds it. Typing it by hand always works.
import { useEffect, useState } from "react";
import styles from "./patients.module.css";
import { api, ApiError } from "../../lib/api";
import { FieldError, type FormErrors } from "../../lib/formErrors";
import { formatEmiratesId, normaliseEmiratesId, parseEmiratesCard, type EmiratesCardFill } from "@nabd/domain";

const BRIDGE = process.env.NEXT_PUBLIC_EID_BRIDGE_URL ?? "http://127.0.0.1:47811";
const READ_TIMEOUT_MS = 3000;

export interface SignedCard { payload: string; signature: string }
type Bridge = "checking" | "absent" | "ready" | "reading";

async function bridgeFetch<T>(path: string, ms: number): Promise<T> {
  const r = await fetch(`${BRIDGE}${path}`, { signal: AbortSignal.timeout(ms), cache: "no-store" });
  if (!r.ok) throw new Error("bridge");
  return (await r.json()) as T;
}

export default function EmiratesIdField({ value, onChange, onCard, fe, onOpenExisting }: {
  value: string; onChange: (v: string) => void; onCard: (fill: EmiratesCardFill, signed: SignedCard) => void;
  fe: FormErrors; onOpenExisting: (id: string) => void;
}) {
  const [bridge, setBridge] = useState<Bridge>("checking");
  const [note, setNote] = useState<string | null>(null);
  const [dupe, setDupe] = useState<string | null>(null);
  const [nameAr, setNameAr] = useState("");

  useEffect(() => {
    let live = true;
    bridgeFetch("/v1/status", 800).then(() => live && setBridge("ready")).catch(() => live && setBridge("absent"));
    return () => { live = false; };
  }, []);

  async function check(raw: string, signed?: SignedCard) {
    setDupe(null);
    if (!raw.trim()) return;
    if (!normaliseEmiratesId(raw)) { fe.setFields((f) => ({ ...f, nationalId: "is not a valid Emirates ID (784-YYYY-NNNNNNN-C with a correct check digit)" })); return; }
    try {
      const r = await api.post<{ normalised: string; duplicateOf?: string }>("/patients/id-documents/verify",
        { type: "emirates_id", number: raw.trim(), ...(signed ? { cardData: signed } : {}) });
      if (r.duplicateOf) setDupe(r.duplicateOf);
    } catch (e) {
      if (e instanceof ApiError && e.status === 400) fe.fail(e, "Couldn't check the Emirates ID.");
      else setNote("Couldn't check for an existing patient with this ID. You can still continue.");
    }
  }

  async function read() {
    setBridge("reading"); setNote(null);
    try {
      const signed = await bridgeFetch<SignedCard>("/v1/emirates-id/read", READ_TIMEOUT_MS);
      const card = parseEmiratesCard(signed.payload);
      if (!card) throw new Error("card");
      fe.clearField("nationalId");
      setNameAr(card.nameAr ?? "");
      onChange(formatEmiratesId(card.idNumber));
      onCard(card, signed);
      await check(card.idNumber, signed);
      setBridge("ready");
    } catch {
      setNote("Couldn't read the card. Check it is in the reader, or type the number.");
      setBridge("ready");
    }
  }

  return (
    <>
      <label className={styles.fieldLabel} htmlFor="reg-national-id">Emirates ID (optional)</label>
      <div className={styles.fieldRow}>
        <input id="reg-national-id" className={styles.input} value={value} autoComplete="off" inputMode="numeric" placeholder="784-YYYY-NNNNNNN-C"
          {...fe.attrs("nationalId")} onChange={(e) => { fe.clearField("nationalId"); setDupe(null); onChange(e.target.value); }} onBlur={() => void check(value)} />
        {bridge === "ready" || bridge === "reading" ? (
          <button type="button" className={styles.secondaryBtn} disabled={bridge === "reading"} onClick={() => void read()}>
            {bridge === "reading" ? "Reading card…" : "Read card"}
          </button>
        ) : null}
      </div>
      <FieldError fe={fe} name="nationalId" className={styles.errorInline} />
      {nameAr ? <p dir="rtl" lang="ar" aria-label="Name on the card in Arabic">{nameAr}</p> : null}
      {note ? <p role="status" className={styles.errorInline}>{note}</p> : null}
      {dupe ? (
        <p role="alert" className={styles.errorInline}>
          Another patient already has this Emirates ID.{" "}
          <button type="button" className={styles.secondaryBtn} onClick={() => onOpenExisting(dupe)}>Open that patient</button>
        </p>
      ) : null}
    </>
  );
}
