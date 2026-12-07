#!/usr/bin/env python3
"""OPS-051 India GA launch-ready gate (RM section 1 / Phase 2 exit). Run from the repo root; reads files only.

  india_ga_gate.py pack --sha SHA [--evidence FILE] [--phase1-report FILE] [--junit DIR ...] [--today YYYY-MM-DD] [--out DIR]
      One row per RM section 1 criterion with PASS/FAIL, evidence and detail, plus the traceability rule (no Missing row without a
      DEC-nn). Evidence not supplied is FAIL ("no evidence supplied"); nothing is assumed. Exit 1 unless every criterion passes.
  india_ga_gate.py record
      Checks docs/gates/india-ga.md: a `go` or `no-go` decision needs a date, the four attendees and the pack commit SHA.
Evidence file (commit as docs/gates/evidence/india-ga.json):
  { "defects": {"open_s1": 0, "open_s2": 0, "link": ""}, "pentest": {"report_id": "", "retest_passed": true},
    "prod_rls": {"conclusion": "success", "link": ""}, "safety_case": {"signed_by": "", "signed_on": "YYYY-MM-DD", "ref": ""},
    "dpdp_pack": {"url": "", "live_on": "YYYY-MM-DD"}, "pilots": {"converted": 0, "total": 0, "link": ""} }
"Moments that matter", day close and SUS come from the Phase 1 exit report JSON (phase1_gate.py report).
"""
import argparse, datetime as dt, json, os, pathlib, re, sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import pentest_pack, phase1_gate as p1, traceability as tr

DPDP_DEADLINE = dt.date(2027, 5, 13)
PILOT_CONVERSION = 0.60
RECORD = "docs/gates/india-ga.md"
MOMENTS = ["booking", "whatsapp_booking", "eta_within10", "wait_median", "walk_in", "repeat_rx", "dispense", "delay_broadcast"]


def iso(v):
    try:
        return dt.date.fromisoformat(str(v))
    except ValueError:
        return None


def crit(cid, title, ok, evidence, detail):
    return {"id": cid, "title": title, "status": "PASS" if ok else "FAIL", "evidence": [e for e in evidence if e], "detail": detail}


def build(root, sha, junit, ev, phase1, generated_at):
    ev = ev or {}
    d, pt, rls, sc, dp, pl = (ev.get(k) or {} for k in ("defects", "pentest", "prod_rls", "safety_case", "dpdp_pack", "pilots"))
    none = "no evidence supplied"
    ok_c, cs, undated = p1.controls(root, junit)
    pen_errs = pentest_pack.ga_gate(root)
    pen_ok = bool(pt.get("report_id")) and pt.get("retest_passed") is True and not pen_errs
    live = iso(dp.get("live_on"))
    ok_dpdp = bool(dp.get("url")) and live is not None and live <= dt.date.fromisoformat(generated_at[:10]) and live < DPDP_DEADLINE
    tot, conv = pl.get("total"), pl.get("converted")
    ok_pilots = isinstance(tot, int) and isinstance(conv, int) and tot > 0 and conv / tot >= PILOT_CONVERSION
    by = {c["id"]: c["status"] for c in (phase1 or {}).get("criteria", [])}
    moments = [m for m in MOMENTS if by.get(m) != "PASS"]
    t_errs, rows = tr.gate(root)
    missing = [e for e in t_errs if "Missing" in e]
    criteria = [
        crit(1, "No open S1 or S2 defects", bool(d) and d.get("open_s1") == 0 and d.get("open_s2") == 0, [d.get("link")],
             f"open S1={d.get('open_s1')}, open S2={d.get('open_s2')}" if d else none),
        crit(2, f"Security Controls >= {p1.THRESHOLD:.0f}% verified, every gap owned and dated", ok_c, [p1.p0.CONTROLS],
             f"{cs['verified']} of {cs['total']} verified ({cs['percent']}%); undated gaps: {len(undated)}; mapping errors: {len(cs['mapping_errors'])}"),
        crit(3, "External pen test passed (T-242), no Critical/High unretested", pen_ok, [pt.get("report_id"), pentest_pack.REGISTER],
             (f"report {pt['report_id']}" if pt.get("report_id") else "no pen-test report id supplied")
             + f"; retest passed: {pt.get('retest_passed')}; register: {'; '.join(pen_errs) or 'clean'}"),
        crit(4, "FORCE RLS verified on the prod topology", rls.get("conclusion") == "success", [rls.get("link")],
             f"prod RLS invariant run: {rls.get('conclusion')}" if rls else none),
        crit(5, "Safety case signed", bool(sc.get("signed_by") and sc.get("ref") and iso(sc.get("signed_on"))), [sc.get("ref")],
             f"signed by {sc['signed_by']} on {sc.get('signed_on')}" if sc.get("signed_by") else none),
        crit(6, f"DPDP pack live before {DPDP_DEADLINE.isoformat()}", ok_dpdp, [dp.get("url")],
             f"live on {dp.get('live_on')}" if dp.get("url") else "DPDP pack URL not supplied: not live"),
        crit(7, "Moments that matter met (Phase 1 exit report)", bool(phase1) and not moments, ["phase1-exit-report.json"],
             "no Phase 1 exit report supplied" if not phase1 else ("all met" if not moments else "not PASS: " + ", ".join(moments))),
        crit(8, "Day close exact for 10 consecutive days per clinic", by.get("day_close") == "PASS", ["phase1-exit-report.json"],
             f"day_close: {by.get('day_close', 'no data')}"),
        crit(9, "SUS >= 70", by.get("sus") == "PASS", ["phase1-exit-report.json"], f"sus: {by.get('sus', 'no data')}"),
        crit(10, f">= {PILOT_CONVERSION:.0%} of pilots convert", ok_pilots, [pl.get("link")],
             f"{conv} of {tot} pilots converted" if pl else none),
        crit(11, "Requirement traceability: no Missing row without a DEC-nn decision", not t_errs, [tr.D + "/matrix.csv", tr.D + "/decisions.csv"],
             f"{len(missing)} Missing rows without a decision; {len(t_errs) - len(missing)} other errors; {tr.summary(rows)}"),
    ]
    ok = all(c["status"] == "PASS" for c in criteria)
    return {"pack": "india-ga-gate-pack", "schema": 1, "commit_sha": sha, "generated_at": generated_at,
            "result": "PASS" if ok else "FAIL", "criteria": criteria}


def to_md(p):
    out = ["# India GA launch-ready gate pack", "", f"Commit `{p['commit_sha']}`, generated {p['generated_at']}. **Result: {p['result']}.**", "",
           "| # | Criterion | Status |", "|---|---|---|"]
    out += [f"| {c['id']} | {c['title']} | {c['status']} |" for c in p["criteria"]]
    for c in p["criteria"]:
        out += ["", f"## {c['id']}. {c['title']}: {c['status']}", "", c["detail"], "",
                "Evidence: " + (", ".join(f"`{e}`" for e in c["evidence"]) or "none supplied")]
    return "\n".join(out) + "\n"


def check_record(root):
    text = (root / RECORD).read_text(encoding="utf-8")
    field = lambda k: (re.search(rf"^- {k}:[ \t]*(.*)$", text, re.M) or [None, ""])[1].strip()
    decision, errs = field("Decision").lower(), []
    if decision not in ("not yet held", "go", "no-go"):
        errs.append("Decision must be one of: not yet held, go, no-go")
    if decision in ("go", "no-go"):
        if not iso(field("Date")):
            errs.append("Date must be an ISO date")
        errs += [f"Attendee {r} missing" for r in ("Founder", "CTO", "CSO", "DPO") if not field(f"Attendee {r}")]
        if not re.fullmatch(r"[0-9a-f]{7,40}", field("Pack commit")):
            errs.append("Pack commit must be the commit SHA the pack was generated from")
    return decision, errs


def main(argv=None):
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("pack"); r = sub.add_parser("record")
    for x in (p, r):
        x.add_argument("--root", default=".")
    p.add_argument("--sha", required=True); p.add_argument("--evidence"); p.add_argument("--phase1-report")
    p.add_argument("--junit", action="append", default=[]); p.add_argument("--out", default="india-ga-gate")
    a = ap.parse_args(argv)
    root = pathlib.Path(a.root)
    if a.cmd == "record":
        decision, errs = check_record(root)
        print("\n".join(errs) or f"gate record OK (decision: {decision})")
        return 1 if errs else 0
    load = lambda f: json.loads(pathlib.Path(f).read_text(encoding="utf-8")) if f and pathlib.Path(f).is_file() else None
    epoch = os.environ.get("SOURCE_DATE_EPOCH")
    gen = (dt.datetime.fromtimestamp(int(epoch), dt.timezone.utc) if epoch else dt.datetime.now(dt.timezone.utc)).isoformat(timespec="seconds")
    pack = build(root, a.sha, a.junit, load(a.evidence), load(a.phase1_report), gen)
    out = pathlib.Path(a.out); out.mkdir(parents=True, exist_ok=True)
    (out / "india-ga-gate-pack.json").write_text(json.dumps(pack, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    (out / "india-ga-gate-pack.md").write_text(to_md(pack), encoding="utf-8")
    print("\n".join(f"{c['id']}. {c['title']}: {c['status']}" for c in pack["criteria"]) + f"\ngate: {pack['result']}")
    return 0 if pack["result"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
