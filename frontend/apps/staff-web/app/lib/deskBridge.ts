// ACC-036: the desk PC's local smart-card bridge (not the Nabd API, so not the generated client).
const BRIDGE = process.env.NEXT_PUBLIC_EID_BRIDGE_URL ?? "http://127.0.0.1:47811";

export async function bridgeFetch<T>(path: string, ms: number): Promise<T> {
  const r = await fetch(`${BRIDGE}${path}`, { signal: AbortSignal.timeout(ms), cache: "no-store" });
  if (!r.ok) throw new Error("bridge");
  return (await r.json()) as T;
}
