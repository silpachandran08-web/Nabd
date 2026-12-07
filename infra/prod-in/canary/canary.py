#!/usr/bin/env python3
"""OPS-038: guarded canary rollout with automatic rollback. Nothing runs without --apply; the default is a dry run that only prints commands.
  canary.py guard   --cell prod-in [--now ISO] [--hotfix --approver NAME]
  canary.py run     --cell prod-in --new <digest> --previous <digest> [--metrics-file F | env CANARY_PROM_URL] [--apply]
  canary.py rollback --cell prod-in --previous <digest> [--apply]
  canary.py expand-check <migration.sql>...
Exit codes: 0 ok, 2 blocked by deploy window, 3 canary aborted and rolled back, 4 rollback missed its deadline, 1 bad input."""
import argparse, datetime as dt, json, os, pathlib, re, subprocess, sys, time, urllib.parse, urllib.request
from zoneinfo import ZoneInfo
import yaml

HERE = pathlib.Path(__file__).resolve().parent
DIGEST = re.compile(r"^[a-z0-9./_-]+@sha256:[0-9a-f]{64}$")
# expand phase only: old pods must keep working against the new schema
CONTRACT = re.compile(r"\b(DROP\s+(TABLE|COLUMN)|RENAME\s+(TO|COLUMN)|ALTER\s+COLUMN\s+\S+\s+(SET\s+NOT\s+NULL|(SET\s+DATA\s+)?TYPE)|TRUNCATE)\b", re.I)


def load(path=None):
    return yaml.safe_load((path or HERE / "canary.yaml").read_text())


def window_blocked(cfg, cell, now):
    c = cfg["cells"][cell]
    local = now.astimezone(ZoneInfo(c["timezone"])).strftime("%H:%M")
    for s, e in c["peak_windows"]:
        if s <= local < e:
            return f"{local} {c['timezone']} is inside the peak window {s}-{e}"
    return None


def guard(cfg, cell, now, hotfix=False, approver=""):
    why = window_blocked(cfg, cell, now)
    if not why:
        return True, "outside peak windows"
    if hotfix and approver.strip():
        return True, f"hotfix approved by {approver.strip()} ({why})"
    return False, f"blocked: {why}; a hotfix needs --hotfix and --approver"


def expand_violations(sql_by_file):
    return [f"{f}: {m.group(0)}" for f, sql in sql_by_file.items() for m in CONTRACT.finditer(re.sub(r"--.*", "", sql))]


def breach(cfg, canary, base):
    t = cfg["thresholds"]
    d = canary["error_rate"] - base["error_rate"]
    if d > t["error_rate_delta_pp"]:
        return f"5xx rate +{d:.2f}pp over baseline (limit {t['error_rate_delta_pp']}pp)"
    if base["p95"] > 0 and canary["p95"] / base["p95"] > t["p95_ratio_max"]:
        return f"p95 {canary['p95'] / base['p95']:.2f}x baseline (limit {t['p95_ratio_max']}x)"
    return None


class FixtureMetrics:
    """Drill/test source: {"<stage pct>": [{"canary": {...}, "baseline": {...}}, ...]}; the last sample repeats."""
    def __init__(self, data):
        self.data, self.stage, self.i = data, None, 0

    def sample(self, cfg, stage):
        if stage != self.stage:
            self.stage, self.i = stage, 0
        rows = self.data[str(stage)]
        r = rows[min(self.i, len(rows) - 1)]
        self.i += 1
        return r["canary"], r["baseline"]


class PromMetrics:
    def __init__(self, base):
        self.base = base

    def _q(self, q):
        with urllib.request.urlopen(f"{self.base}/api/v1/query?" + urllib.parse.urlencode({"query": q}), timeout=10) as r:
            res = json.load(r)["data"]["result"]
        if not res:
            raise RuntimeError("no data for query; refusing to treat silence as healthy")
        return float(res[0]["value"][1])

    def sample(self, cfg, stage):
        m = cfg["metrics"]
        out = []
        for track in ("canary", "stable"):
            out.append({"error_rate": self._q(m["error_rate_query"].replace("{track}", track)),
                        "p95": self._q(m["p95_query"].replace("{track}", track))})
        return out[0], out[1]


class Runner:
    def __init__(self, cfg, apply=False, clock=time.monotonic, sleep=time.sleep, out=print):
        self.cfg, self.apply, self.clock, self.sleep, self.out = cfg, apply, clock, sleep, out
        self.log = []

    def sh(self, cmd):
        self.log.append(cmd)
        self.out(("RUN  " if self.apply else "DRY  ") + cmd)
        if self.apply:
            subprocess.run(cmd, shell=True, check=True)

    def shift(self, pct):
        self.sh(self.cfg["shift"]["command"].replace("{canary_pct}", str(pct)).replace("{stable_pct}", str(100 - pct)))  # not str.format: the command holds literal braces

    def rollback(self, previous):
        start = self.clock()
        self.shift(0)
        self.sh(self.cfg["shift"]["scale_canary"].replace("{digest}", previous))
        took = self.clock() - start
        return took <= self.cfg["rollback_deadline_seconds"], took

    def run(self, new, previous, metrics):
        for pct in self.cfg["stages"]:
            self.out(f"stage {pct}%")
            if pct == self.cfg["stages"][0]:
                self.sh(self.cfg["shift"]["scale_canary"].replace("{digest}", new))
            self.shift(pct)
            if pct == 100:
                return 0  # full shift: the final stage has nothing left to compare against
            for _ in range(self.cfg["analysis_seconds"] // self.cfg["sample_seconds"]):
                self.sleep(self.cfg["sample_seconds"])
                try:
                    why = breach(self.cfg, *metrics.sample(self.cfg, pct))
                except Exception as e:  # M3: Prometheus down or no data is not healthy: roll back, never stay at the canary share
                    why = f"no metrics ({type(e).__name__})"
                if why:
                    ok, took = self.rollback(previous)
                    self.out(f"ABORT at {pct}%: {why}; rolled back to {previous} in {took:.0f}s")
                    return 3 if ok else 4
        return 0


def main(argv=None):
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for n in ("guard", "run", "rollback"):
        p = sub.add_parser(n)
        p.add_argument("--cell", required=True)
        p.add_argument("--config", type=pathlib.Path)
        p.add_argument("--now")
        p.add_argument("--hotfix", action="store_true")
        p.add_argument("--approver", default="")
        p.add_argument("--apply", action="store_true")
        p.add_argument("--new")
        p.add_argument("--previous")
        p.add_argument("--metrics-file", type=pathlib.Path)
    sub.add_parser("expand-check").add_argument("files", nargs="+", type=pathlib.Path)
    a = ap.parse_args(argv)
    if a.cmd == "expand-check":
        bad = expand_violations({str(f): f.read_text() for f in a.files})
        print("\n".join(bad) or "expand-only: ok")
        return 1 if bad else 0
    cfg = load(a.config)
    if a.cell not in cfg["cells"]:
        print(f"unknown cell {a.cell}")
        return 1
    now = dt.datetime.fromisoformat(a.now) if a.now else dt.datetime.now(dt.timezone.utc)
    if now.tzinfo is None:
        print("--now needs a UTC offset")
        return 1
    if a.cmd == "guard":
        ok, msg = guard(cfg, a.cell, now, a.hotfix, a.approver)
        print(msg)
        return 0 if ok else 2
    for d in (a.previous, a.new if a.cmd == "run" else a.previous):
        if not d or not DIGEST.match(d):
            print("digests must be <image>@sha256:<64 hex>; tags are refused")
            return 1
    r = Runner(cfg, a.apply)
    if a.cmd == "rollback":
        ok, took = r.rollback(a.previous)
        print(f"rollback {'ok' if ok else 'MISSED DEADLINE'} in {took:.0f}s")
        return 0 if ok else 4
    ok, msg = guard(cfg, a.cell, now, a.hotfix, a.approver)
    print(msg)
    if not ok:
        return 2
    if a.metrics_file:
        metrics = FixtureMetrics(json.loads(a.metrics_file.read_text()))
        r.sleep = lambda s: None  # fixtures need no waiting
    elif os.environ.get(cfg["metrics"]["url_env"]):
        metrics = PromMetrics(os.environ[cfg["metrics"]["url_env"]])
    else:
        print(f"no metrics source: set {cfg['metrics']['url_env']} or --metrics-file")
        return 1
    return r.run(a.new, a.previous, metrics)


if __name__ == "__main__":
    sys.exit(main())
