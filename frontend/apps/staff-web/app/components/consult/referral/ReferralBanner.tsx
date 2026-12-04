"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { Skeleton } from "../../ui/StateViews";
import { api } from "../../../lib/api";
import type { IncomingReferral } from "./referral";
import p from "../consultParts.module.css";

// CLN-013: the receiving doctor sees why the patient was sent, and the issued letter, at the top of the visit.
export default function ReferralBanner({ entryId }: { entryId: string }) {
  const tx = useTranslations("consult.referral");
  const [state, setState] = useState<"loading" | "none" | "error" | IncomingReferral>("loading");
  useEffect(() => {
    let live = true;
    api.get<IncomingReferral | undefined>(`/clinical/visits/${entryId}/referral-in`) // 204: not a referred visit
      .then((r) => { if (live) setState(r ?? "none"); })
      .catch(() => { if (live) setState("error"); });
    return () => { live = false; };
  }, [entryId]);

  if (state === "none") return null;
  if (state === "loading") return <Skeleton rows={1} label={tx("loadingReferral")} />;
  if (state === "error") return <div className={`${p.notice} ${p.noticeDanger}`} role="alert">{tx("bannerError")}</div>;
  const letter = state.document.body;
  return (
    <section className={p.card} aria-label={tx("bannerTitle")}>
      <h3 className={p.cardTitle}>{state.urgency === "urgent" ? tx("bannerUrgent") : tx("bannerTitle")}</h3>
      <p>{state.reason}</p>
      <details>
        <summary>{tx("bannerLetter")}</summary>
        {Object.entries(letter).filter(([, v]) => v).map(([k, v]) => <p key={k} className={p.muted}>{v}</p>)}
      </details>
    </section>
  );
}
