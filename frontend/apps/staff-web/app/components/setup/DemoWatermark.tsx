"use client";

import { useTranslations } from "next-intl";
import styles from "./demoWatermark.module.css";
import { useEntitlements } from "../../lib/entitlements";
import { showDemoWatermark } from "../../lib/signup";

/** PLG-UI: while the clinic is a trial (never converted) every screen carries this bar. Nothing on it can be clicked and no setting turns it off:
 * it goes when the owner converts the clinic. It reads the entitlements every role already loads, so a receptionist sees it too. */
export default function DemoWatermark() {
  const t = useTranslations("shell");
  if (!showDemoWatermark(useEntitlements())) return null;
  return <div className={styles.bar} role="status" data-demo-watermark data-testid="demo-watermark">{t("demoWatermark")}</div>;
}
