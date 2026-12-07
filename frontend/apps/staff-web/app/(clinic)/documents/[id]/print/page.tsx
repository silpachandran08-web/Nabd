"use client";

import { useCallback, useEffect, useState } from "react";
import Link from "next/link";
import { useParams, useRouter } from "next/navigation";
import AccessGate from "../../../../components/ui/AccessGate";
import Icon from "../../../../components/ui/Icon";
import { EmptyState, ErrorState, Skeleton } from "../../../../components/ui/StateViews";
import DocumentSheet from "../../../../components/consult/DocumentSheet";
import { DOC_LABEL, type ClinicalDocument } from "../../../../components/consult/documents";
import { PrintSheet } from "@nabd/ui";
import { usePrintPaper } from "../../../../lib/usePrintPaper";
import styles from "./print.module.css";
import { api, ApiError } from "../../../../lib/api";

type Load = { state: "loading" } | { state: "ok"; doc: ClinicalDocument } | { state: "missing" } | { state: "error" };

// DOC-030: print-friendly view of one clinical document. Only an ISSUED document is printable; the sheet is
// rendered from the snapshot taken at issue time, so it never changes after the fact.
export default function DocumentPrintPage() {
  return (
    <AccessGate permission="clinical:view" surface="clinical documents">
      <PrintView />
    </AccessGate>
  );
}

function PrintView() {
  const { id } = useParams<{ id: string }>();
  const router = useRouter();
  const [load, setLoad] = useState<Load>({ state: "loading" });
  const paper = usePrintPaper("document"); // FEF-046

  const fetchDoc = useCallback(async () => {
    setLoad({ state: "loading" });
    try {
      // No token or a 401 that survives a refresh: the client signs out (goLogin).
      setLoad({ state: "ok", doc: await api.get<ClinicalDocument>(`/clinical/documents/${id}`) });
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) return;
      if (e instanceof ApiError && (e.status === 404 || e.status === 403)) { setLoad({ state: "missing" }); return; }
      setLoad({ state: "error" });
    }
  }, [id, router]);

  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void fetchDoc();
  }, [fetchDoc]);

  return (
    <main className={styles.page}>
      {load.state === "loading" && <Skeleton rows={5} label="Loading document" />}
      {load.state === "error" && <ErrorState message="Couldn't load this document." onRetry={() => void fetchDoc()} />}
      {load.state === "missing" && <EmptyState icon="inbox" title="This document wasn't found." hint="It may belong to another clinic, or have been removed." />}
      {load.state === "ok" && load.doc.status !== "issued" && (
        <EmptyState icon="clock" title="This document hasn't been issued yet." hint="Only issued documents can be printed. Issue it from the consultation's Close step." />
      )}
      {load.state === "ok" && load.doc.status === "issued" && (
        <>
          <div className={`${styles.toolbar} ${styles.noPrint}`}>
            <h1 className={styles.title}>{DOC_LABEL[load.doc.type]}</h1>
            <div className={styles.toolbarActions}>
              <Link className={styles.btn} href="/consult">Back to consultation</Link>
              <button type="button" className={styles.btnPrimary} onClick={() => window.print()}><Icon name="list" size={14} /> Print</button>
            </div>
          </div>
          <PrintSheet paper={paper} label={DOC_LABEL[load.doc.type]} bare>
            <DocumentSheet type={load.doc.type} body={load.doc.body} header={load.doc.header} issuedAt={load.doc.issuedAt} />
          </PrintSheet>
          <p className={`${styles.note} ${styles.noPrint}`}>Sharing by WhatsApp or a secure link is not available yet.</p>
        </>
      )}
    </main>
  );
}
