"use client";

import { useSearchParams } from "next/navigation";
import { useTranslations } from "next-intl";
import LabCollection from "../../../components/lab/LabCollection";
import PlannedScreen from "../../../shell/PlannedScreen";

// PHL-045: collection screen, opened from the worklist with ?orderId=.
export default function Page() {
  const t = useTranslations("shell.lab.collection");
  const params = useSearchParams();
  const orderId = params.get("orderId") || "";
  
  return <PlannedScreen id="lab-collect">{orderId ? <LabCollection orderId={orderId} /> : <div>{t("orderRequired")}</div>}</PlannedScreen>;
}
