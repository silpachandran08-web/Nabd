// ACC-048: the calls "my bookings" makes to patient-edge (/public/v1). The session is the ACC-047 bearer token, kept in component state only
// (never a URL, storage or cookie). A clinic is named by its public slug; nothing here carries a name, phone or date of birth in a URL.
const API_BASE = process.env.NEXT_PUBLIC_PATIENT_API_BASE_URL ?? "http://localhost:8080/v1"; // same default as patientApi.ts

/** patient-edge: its own base when set, else the API host (the gateway routes /public/v1 to the Edge). */
export const EDGE_BASE = (process.env.NEXT_PUBLIC_PATIENT_EDGE_BASE_URL ?? `${new URL(API_BASE).origin}/public/v1`).replace(/\/$/, "");
const TIMEOUT_MS = 15000;

export type MeFailure = "unauthenticated" | "wrong_code" | "too_many" | "inside_window" | "slot_taken" | "not_found" | "network";
export class MeError extends Error {
  failure: MeFailure;
  constructor(failure: MeFailure) { super(failure); this.failure = failure; }
}

export type MyBooking = { appointmentRef: string; patientRef: string; firstName: string; doctorId: string; doctorName: string; startTime: string; status: string };
export type ReasonCode = { code: string; label: string; requiresNote: boolean };
export type MyQueueEntry = { appointmentRef: string; position: number | null; rangeLabel: string | null };

export function failureOf(status: number, code: string | null): MeFailure {
  if (status === 401) return code === "INVALID_CODE" ? "wrong_code" : "unauthenticated";
  if (status === 429) return "too_many";
  if (status === 422 && code === "INSIDE_CANCELLATION_WINDOW") return "inside_window";
  if (status === 409 && code === "SLOT_TAKEN") return "slot_taken";
  if (status === 404) return "not_found";
  return "network";
}

type Fetch = typeof fetch;

async function call<T>(f: Fetch, path: string, init: { method?: string; body?: unknown; session?: string; key?: string } = {}): Promise<T> {
  const headers = new Headers();
  if (init.session) headers.set("Authorization", `Bearer ${init.session}`);
  if (init.key) headers.set("Idempotency-Key", init.key);
  if (init.body !== undefined) headers.set("Content-Type", "application/json");
  let res: Response;
  try {
    res = await f(`${EDGE_BASE}${path}`, { method: init.method ?? "GET", headers, body: init.body === undefined ? undefined : JSON.stringify(init.body),
      cache: "no-store", credentials: "omit", referrerPolicy: "no-referrer", signal: AbortSignal.timeout(TIMEOUT_MS) });
  } catch { throw new MeError("network"); }
  if (!res.ok) {
    let code: string | null = null;
    try { code = ((await res.json()) as { code?: string }).code ?? null; } catch { /* no body */ }
    throw new MeError(failureOf(res.status, code));
  }
  return (await res.json().catch(() => ({}))) as T;
}

const enc = encodeURIComponent;

export const meApi = (f: Fetch = (...a) => fetch(...a)) => ({
  requestOtp: (slug: string, phone: string) => call<{ challengeId: string }>(f, "/auth/otp/request", { method: "POST", body: { phone, siteSlug: slug } }),
  verifyOtp: (slug: string, challengeId: string, code: string) => call<{ session: string }>(f, "/auth/otp/verify", { method: "POST", body: { siteSlug: slug, challengeId, code } }),
  bookings: (session: string, scope: "upcoming" | "past") => call<{ items: MyBooking[] }>(f, `/me/appointments?scope=${scope}`, { session }),
  reasons: (session: string, locale: string) => call<{ items: ReasonCode[] }>(f, `/me/reason-codes?locale=${enc(locale)}`, { session }),
  slots: (slug: string, doctorId: string, date: string) => call<{ slots: string[] }>(f, `/sites/${enc(slug)}/availability?doctorId=${enc(doctorId)}&date=${enc(date)}`),
  reschedule: (session: string, ref: string, newStartTime: string, key: string) => call<{ status: string }>(f, `/me/appointments/${enc(ref)}/reschedule`, { method: "POST", session, key, body: { newStartTime } }),
  cancel: (session: string, ref: string, reasonCode: string, key: string) => call<{ status: string }>(f, `/me/appointments/${enc(ref)}/cancel`, { method: "POST", session, key, body: { reasonCode } }),
});

/** Splits an SSE text buffer into complete `queue` events; returns what is left of the buffer. */
export function parseSse(buffer: string): { events: { items: MyQueueEntry[]; v: number }[]; rest: string } {
  const parts = buffer.split("\n\n");
  const rest = parts.pop() ?? "";
  const events: { items: MyQueueEntry[]; v: number }[] = [];
  for (const block of parts) {
    const data = block.split("\n").filter((l) => l.startsWith("data:")).map((l) => l.slice(5).trim()).join("");
    if (!data) continue; // a keep-alive comment
    try { events.push(JSON.parse(data)); } catch { /* a torn event is dropped; the next one replaces it */ }
  }
  return { events, rest };
}

/** The live queue: fetch streaming (EventSource cannot send the bearer header). Reconnects after a pause until stopped. */
export function followQueue(session: string, onEntries: (e: MyQueueEntry[]) => void, onState: (live: boolean) => void, f: Fetch = (...a) => fetch(...a)): () => void {
  const ctl = new AbortController();
  (async () => {
    while (!ctl.signal.aborted) {
      try {
        const res = await f(`${EDGE_BASE}/me/queue/stream`, { headers: { Authorization: `Bearer ${session}` }, cache: "no-store", credentials: "omit", referrerPolicy: "no-referrer", signal: ctl.signal });
        if (!res.ok || !res.body) throw new Error("closed");
        onState(true);
        const reader = res.body.pipeThrough(new TextDecoderStream()).getReader();
        let buf = "";
        for (;;) {
          const { value, done } = await reader.read();
          if (done) break;
          const p = parseSse((buf + value).replace(/\r\n/g, "\n"));
          buf = p.rest;
          for (const e of p.events) onEntries(e.items);
        }
      } catch { /* fall through to the pause */ }
      if (ctl.signal.aborted) break;
      onState(false);
      await new Promise((r) => setTimeout(r, 5000));
    }
  })();
  return () => ctl.abort();
}
