// FEF-008: adapts the typed api client (FEF-007) to the Fetcher that lib/idempotency.ts expects, so payments keep the
// client's auth refresh and step-up while recordPayment owns the key, the timeout and the status check.
import { api, ApiError } from "./api";
import type { Fetcher } from "./idempotency";

export const payFetcher: Fetcher = async (path, init) => {
  try {
    const data = init?.method === "POST"
      ? await api.post<unknown>(path, JSON.parse(String(init.body)), { idempotencyKey: (init.headers as Record<string, string>)["Idempotency-Key"], signal: init.signal ?? undefined })
      : await api.get<unknown>(path);
    return new Response(JSON.stringify(data ?? {}), { status: init?.method === "POST" ? 201 : 200 });
  } catch (e) {
    if (e instanceof ApiError) return new Response(JSON.stringify({ code: e.code, type: e.problem.type, detail: e.detail }), { status: e.status });
    throw e;
  }
};
