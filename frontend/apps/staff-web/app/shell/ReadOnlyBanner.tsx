"use client";
// PLT-059: a module the plan no longer includes stays readable; the server refuses its writes (403 MODULE_NOT_IN_PLAN). The owner gets
// the export button while the 90-day window is open; nobody else sees it (absent, not disabled).
import Link from "next/link";
import { useState } from "react";
import { useTranslations } from "next-intl";
import { can } from "../lib/permissions";
import { isOwner } from "../lib/session";
import { useHasMounted } from "../lib/useHasMounted";

export default function ReadOnlyBanner({ entry }: { entry: { code: string; exportUntil: string } }) {
  const t = useTranslations("shell");
  const mounted = useHasMounted();
  const [now] = useState(() => Date.now()); // fixed at mount: the banner does not need to tick
  const until = new Date(entry.exportUntil);
  const open = Number.isFinite(until.getTime()) && until.getTime() > now;
  const canExport = mounted && open && isOwner() && can("setup:export");
  return (
    <div role="status" data-testid="read-only-banner" style={{ padding: "12px 16px", background: "var(--nb-warn-tint)", color: "var(--nb-warn-500)", borderBlockEnd: "1px solid var(--nb-border-default)", display: "flex", gap: 12, flexWrap: "wrap", alignItems: "center" }}>
      <span>{open ? t("readOnly.open", { date: until.toLocaleDateString() }) : t("readOnly.closed")}</span>
      {canExport && <Link href="/setup?tab=data" style={{ minBlockSize: 44, display: "inline-flex", alignItems: "center", color: "inherit", fontWeight: 600 }}>{t("readOnly.export")}</Link>}
    </div>
  );
}
