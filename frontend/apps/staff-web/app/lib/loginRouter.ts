// PLT-063 (ADR-09): the global sign-in's identifier step. The Control Plane's POST /v1/login-router/resolve answers with the
// regional host the identifier signs in on (regionHost null when none is registered, the same answer shape either way) and the
// regions to choose from. Pure, so tests/unit/plt063-login-router.test.mjs covers it.
export type RouterRegion = { code: string; host: string };
export type RouterAnswer = { regionHost: string | null; regions: RouterRegion[] };
export type RouterTarget = { kind: "redirect"; url: string } | { kind: "here" } | { kind: "choose"; regions: RouterRegion[] };

// A host name only (optional port): the answer is not trusted to carry a scheme, path or credentials into window.location.
const HOST = /^[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:\d{1,5})?$/i;

export function hostUrl(host: string, protocol: string): string | null {
  return HOST.test(host) ? `${protocol}//${host}/login` : null;
}

/** Known identifier: continue on its regional host (redirect), or here when this already is that host. Unknown: choose a country. */
export function routeTarget(a: RouterAnswer, here: { host: string; protocol: string }): RouterTarget {
  if (a.regionHost) {
    if (a.regionHost.toLowerCase() === here.host.toLowerCase()) return { kind: "here" };
    const url = hostUrl(a.regionHost, here.protocol);
    if (url) return { kind: "redirect", url };
  }
  return { kind: "choose", regions: (a.regions ?? []).filter((r) => HOST.test(r.host)) };
}
