"use client";

// PLT-063 (ADR-09): the global sign-in's identifier and country steps; the requests live here to keep page.tsx thin.
import type { Dispatch, FormEvent } from "react";
import { loginFetch, readJson } from "../../lib/loginFetch";
import { hostUrl, routeTarget, type RouterAnswer, type RouterRegion } from "../../lib/loginRouter";
import type { LoginAction, LoginProblem, LoginState } from "./loginMachine";
import { IdentifierView, RegionPickView } from "./LoginViews";

// Set on the global sign-in host only (the Control Plane's origin); regional hosts leave it unset and sign in directly.
const ROUTER_URL = process.env.NEXT_PUBLIC_LOGIN_ROUTER_URL ?? "";
export const ROUTER_ENABLED = ROUTER_URL !== "";

export function RouterSteps({ s, dispatch, onError, onProblem, onSlow }: {
  s: LoginState; dispatch: Dispatch<LoginAction>; onError: (e: unknown) => void; onProblem: (status: number, p: LoginProblem) => void; onSlow: () => void;
}) {
  async function submit(e: FormEvent) {
    e.preventDefault();
    dispatch({ type: "submit" });
    try {
      const res = await loginFetch(`${ROUTER_URL}/v1/login-router/resolve`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ identifier: s.identifier }),
      }, onSlow, 5000);
      if (!res.ok) { onProblem(res.status, await readJson<LoginProblem>(res).catch(() => ({}) as LoginProblem)); return; }
      const target = routeTarget(await readJson<RouterAnswer>(res), window.location);
      if (target.kind === "redirect") window.location.assign(target.url); // the identifier never goes in the URL
      else if (target.kind === "here") dispatch({ type: "back" });
      else dispatch({ type: "regions", regions: target.regions });
    } catch (err) {
      onError(err);
    } finally {
      dispatch({ type: "settled" });
    }
  }

  function pick(r: RouterRegion) {
    const url = hostUrl(r.host, window.location.protocol);
    if (url) window.location.assign(url);
  }

  return s.view === "identifier" ? <IdentifierView s={s} dispatch={dispatch} onSubmit={submit} /> : <RegionPickView s={s} dispatch={dispatch} onPick={pick} />;
}
