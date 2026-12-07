"use client";

// ACC-047 (owner.bookingpage): the clinic's branded booking page and embeddable widget. Everyone with setup:view reads it; every edit control needs
// setup:edit and is absent otherwise (never disabled).
import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "../../(clinic)/setup/setup.module.css";
import AccessGate from "../ui/AccessGate";
import Can from "../ui/Can";
import AggregatorListingCard from "./AggregatorListingCard";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError, reasonText } from "../../lib/api";
import { usePermissions } from "../../lib/usePermissions";
import { COLOURS, LANGUAGES, embedSnippet, formProblem, fromSite, publicUrl, toRequest, type PageForm } from "../../lib/bookingPage";

type Doctor = { doctorId: string; name: string };
type Loaded = { site: Parameters<typeof fromSite>[0] & { domainStatus: string; configured: boolean }; selectableDoctors: Doctor[] };
// shortcut: the public host is not known to staff-web, so the owner sees HOST until infra sets NEXT_PUBLIC_BOOKING_HOST; set it with the CDN/custom-domain work.
const HOST = process.env.NEXT_PUBLIC_BOOKING_HOST ?? "https://HOST";

export default function OwnerBookingPage() {
  return (
    <AccessGate permission="setup:view" surface="the booking page">
      <Screen />
    </AccessGate>
  );
}

function Screen() {
  const t = useTranslations("queue.bookingPage");
  const { can } = usePermissions();
  const mayEdit = can("setup:edit");
  const [data, setData] = useState<Loaded | null>(null);
  const [form, setForm] = useState<PageForm | null>(null);
  const [error, setError] = useState(false);
  const [fail, setFail] = useState<string | null>(null);
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    try {
      const d = await api.get<Loaded>("/booking-page");
      setData(d); setForm(fromSite(d.site)); setError(false);
    } catch { setError(true); }
  }, []);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- initial load; state is set after the awaited fetch
  useEffect(() => { void load(); }, [load]);

  if (error && !data) return <main className={styles.page}><ErrorState message={t("loadError")} onRetry={() => void load()} /></main>;
  if (!data || !form) return <main className={styles.page}><Skeleton rows={6} label={t("loading")} /></main>;
  if (data.selectableDoctors.length === 0) return <main className={styles.page}><EmptyState icon="users" title={t("noDoctorsTitle")} hint={t("noDoctorsHint")} /></main>;

  const problem = formProblem(form);
  const set = (patch: Partial<PageForm>) => { setForm({ ...form, ...patch }); setSaved(false); };
  const toggle = (list: string[], v: string) => (list.includes(v) ? list.filter((x) => x !== v) : [...list, v]);

  async function save() {
    if (!form) return;
    setBusy(true); setFail(null);
    try {
      const r = await api.put<Loaded>("/booking-page", toRequest(form));
      setData(r); setForm(fromSite(r.site)); setSaved(true);
    } catch (e) {
      setFail(e instanceof ApiError && e.status === 409 ? t("nameTaken") : reasonText(e, t("saveError")));
    } finally { setBusy(false); }
  }

  return (
    <main className={styles.page}>
      <div className={styles.header}>
        <div>
          <h1 className={styles.title}>{t("title")}</h1>
          <p className={styles.subtitle}>{t("subtitle")}</p>
        </div>
        <span className={form.published ? styles.pillActive : styles.pillInactive}>{form.published ? t("published") : t("draft")}</span>
      </div>
      {saved && <div className={styles.card} role="status">{t("saved")}</div>}
      {fail && <div className={styles.errorState} role="alert">{fail}</div>}
      {mayEdit && problem && <div className={styles.errorState} role="alert">{t(`problem.${problem}`)}</div>}

      <fieldset className={styles.plainFieldset}>
        <div className={styles.card}>
          <label className={styles.field}><span className={styles.label}>{t("slug")}</span>
            <input className={styles.input} dir="ltr" value={form.slug} readOnly={!mayEdit} onChange={(e) => set({ slug: e.target.value.toLowerCase() })} /></label>
          {form.slug && <p className={styles.hint} dir="ltr">{publicUrl(HOST, form.slug)}</p>}
          <label className={styles.field}><span className={styles.label}>{t("domain")}</span>
            <input className={styles.input} dir="ltr" value={form.customDomain} readOnly={!mayEdit} onChange={(e) => set({ customDomain: e.target.value })} /></label>
          {form.customDomain && <p className={styles.hint}>{t(`domainStatus.${data.site.domainStatus}`)}</p>}
          <label className={styles.field}><span className={styles.label}>{t("logo")}</span>
            <input className={styles.input} dir="ltr" value={form.logoUrl} readOnly={!mayEdit} onChange={(e) => set({ logoUrl: e.target.value })} /></label>
          <div className={styles.row}>
            {COLOURS.map((c) => (
              <label key={c} className={styles.field}><span className={styles.label}>{t(`colour.${c}`)}</span>
                <input className={styles.input} dir="ltr" placeholder="#RRGGBB" value={form.theme[c] ?? ""} readOnly={!mayEdit} onChange={(e) => set({ theme: { ...form.theme, [c]: e.target.value } })} /></label>
            ))}
          </div>
          <label className={styles.field}><span className={styles.label}>{t("intro")}</span>
            <textarea className={styles.textarea} maxLength={500} value={form.introText} readOnly={!mayEdit} onChange={(e) => set({ introText: e.target.value })} /></label>
        </div>

        <div className={styles.card}>
          <h2 className={styles.cardTitle}>{t("doctors")}</h2>
          <ul className={styles.checklist}>
            {data.selectableDoctors.map((d) => (
              <li key={d.doctorId} className={styles.checkItem}>
                <label className={styles.checkLabel}>
                  <input type="checkbox" checked={form.doctorsShown.includes(d.doctorId)} onChange={() => mayEdit && set({ doctorsShown: toggle(form.doctorsShown, d.doctorId) })} /> {d.name}
                </label>
              </li>
            ))}
          </ul>
          <h2 className={styles.cardTitle}>{t("languages")}</h2>
          <ul className={styles.checklist}>
            {LANGUAGES.map((l) => (
              <li key={l} className={styles.checkItem}>
                <label className={styles.checkLabel}>
                  <input type="checkbox" checked={form.languages.includes(l)} onChange={() => mayEdit && set({ languages: toggle(form.languages, l) })} /> {t(`lang.${l}`)}
                </label>
              </li>
            ))}
          </ul>
        </div>

        <div className={styles.card}>
          <label className={styles.field}><span className={styles.label}>{t("origins")}</span>
            <textarea className={styles.textarea} dir="ltr" value={form.origins} readOnly={!mayEdit} onChange={(e) => set({ origins: e.target.value })} /></label>
          <p className={styles.hint}>{t("originsHint")}</p>
          {form.slug && <p className={styles.hint} dir="ltr"><code>{embedSnippet(HOST, form.slug)}</code></p>}
        </div>
      </fieldset>

      <Can permission="setup:edit">
        <AggregatorListingCard />
        <div className={styles.actions}>
          <label className={styles.checkLabel}><input type="checkbox" checked={form.published} onChange={(e) => set({ published: e.target.checked })} /> {t("publish")}</label>
          <button type="button" className={styles.btnPrimary} disabled={busy || problem !== null} onClick={() => void save()}>{t("save")}</button>
        </div>
      </Can>
    </main>
  );
}
