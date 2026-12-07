#!/usr/bin/env python3
"""OPS-051 living requirement traceability matrix (stdlib only).

  traceability.py generate [--specs F] [--progress F] [--root .]
      Rebuilds docs/traceability/{stories,matrix}.csv from the workbench (specs.json source_refs, progress.json status) and
      from a scan of the repo's test files for each story ID. The workbench is outside this repo, so CI never regenerates;
      the sprint job runs this and commits the result.
  traceability.py check [--root .]
      Checked-in files only. Every matrix row links to >= 1 story; every story row exists; every listed test file exists;
      decisions.csv is well formed. Exit 1 otherwise.
  traceability.py gate [--root .]
      The Missing-row rule: a requirement none of whose stories is built (state `missing`) needs a DEC-nn decision in
      docs/traceability/decisions.csv. Exit 1 while any does not.

State is never promoted: `signed_off` = every story is `done`; `tests` = test files that mention the story ID (a file naming the
ID is evidence a test exists, not that it passed); unknown stays blank.
"""
import argparse, csv, json, pathlib, re, subprocess, sys

D = "docs/traceability"
STORY_COLS = ["story", "title", "status", "screens", "test_files"]
# matrix test_files = number of distinct test files over its stories; the files are listed per story in stories.csv
ROW_COLS = ["ref", "family", "stories", "state", "signed_off", "screens", "test_files"]
DEC_COLS = ["ref", "decision", "note"]
BUILT = {"done", "review", "inprogress"}
TEST_RE = re.compile(r"(^|/)(src/test/|__tests__/|e2e/|tests?/)|(\.test\.[jt]sx?|\.spec\.[jt]sx?|(^|/)test_[^/]*\.py)$")
SKIP = re.compile(r"(^|/)(node_modules|\.next|target)/")


def tracked(root):
    out = subprocess.run(["git", "ls-files"], cwd=root, capture_output=True, text=True, check=True).stdout.split("\n")
    return [f for f in out if f and TEST_RE.search(f) and not SKIP.search(f) and not f.startswith(D)]


def scan_tests(root, story_ids):
    """story id -> sorted test files naming it. One pass over test files; the ID must not be a prefix of a longer one."""
    pat = re.compile(r"\b(" + "|".join(map(re.escape, sorted(story_ids))) + r")(?![0-9])")
    hit = {}
    for f in tracked(root):
        try:
            text = (root / f).read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        for sid in set(pat.findall(text)):
            hit.setdefault(sid, []).append(f)
    return {k: sorted(v) for k, v in hit.items()}


def family(ref):
    return ref.split()[0] if ref.split() else ref


def state(statuses):
    built = [s in BUILT for s in statuses]
    return "built" if all(built) else "partial" if any(built) else "missing"


def build(specs, progress, tests):
    stories, by_ref = [], {}
    for s in sorted(specs["stories"], key=lambda x: x["id"]):
        st = (progress.get(s["id"]) or {}).get("status", "")
        stories.append({"story": s["id"], "title": s["title"], "status": st, "screens": ";".join(s.get("prototype") or []),
                        "test_files": ";".join(tests.get(s["id"], []))})
        for r in s.get("source_refs") or []:
            by_ref.setdefault(r.strip(), []).append(stories[-1])
    rows = []
    for ref in sorted(by_ref):
        ss = by_ref[ref]
        join = lambda k: ";".join(sorted({x for s in ss for x in s[k].split(";") if x}))
        rows.append({"ref": ref, "family": family(ref), "stories": ";".join(s["story"] for s in ss), "state": state([s["status"] for s in ss]),
                     "signed_off": "yes" if all(s["status"] == "done" for s in ss) else "no", "screens": join("screens"),
                     "test_files": len(join("test_files").split(";")) if join("test_files") else 0})
    return stories, rows


def write(path, cols, rows):
    with open(path, "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, cols, lineterminator="\n"); w.writeheader(); w.writerows(rows)


def read(path, cols):
    with open(path, newline="", encoding="utf-8") as f:
        r = csv.DictReader(f)
        if r.fieldnames != cols:
            raise SystemExit(f"{path}: columns must be {','.join(cols)}")
        return list(r)


def check(root):
    errs = []
    stories = {r["story"]: r for r in read(root / D / "stories.csv", STORY_COLS)}
    rows = read(root / D / "matrix.csv", ROW_COLS)
    decs = read(root / D / "decisions.csv", DEC_COLS)
    if not rows:
        errs.append("matrix.csv is empty")
    seen = set()
    for r in rows:
        if r["ref"] in seen:
            errs.append(f"{r['ref']}: duplicate row")
        seen.add(r["ref"])
        ids = [x for x in r["stories"].split(";") if x]
        if not ids:
            errs.append(f"{r['ref']}: no story")
        errs += [f"{r['ref']}: story {i} not in stories.csv" for i in ids if i not in stories]
    for s in stories.values():
        errs += [f"{s['story']}: test file {t} not found" for t in s["test_files"].split(";") if t and not (root / t).is_file()]
    for d in decs:
        if d["ref"] not in seen:
            errs.append(f"decisions.csv: unknown requirement {d['ref']!r}")
        if not re.fullmatch(r"DEC-\d+", d["decision"]):
            errs.append(f"decisions.csv: {d['ref']!r} needs a DEC-nn id")
    return errs, rows, decs


def gate(root):
    errs, rows, decs = check(root)
    decided = {d["ref"] for d in decs}
    return errs + [f"{r['ref']}: Missing (stories {r['stories']}) without a DEC-nn decision" for r in rows
                   if r["state"] == "missing" and r["ref"] not in decided], rows


def summary(rows):
    n = lambda f: sum(1 for r in rows if f(r))
    return (f"{len(rows)} requirements: {n(lambda r: r['state'] == 'built')} built, {n(lambda r: r['state'] == 'partial')} partial, "
            f"{n(lambda r: r['state'] == 'missing')} missing; {n(lambda r: r['signed_off'] == 'yes')} signed off; "
            f"{n(lambda r: str(r['test_files']) == '0')} with no test file naming their stories; {n(lambda r: not r['screens'])} with no prototype screen")


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd", choices=["generate", "check", "gate"])
    ap.add_argument("--root", default=".")
    ap.add_argument("--specs", default="../nabd-workbench/data/specs.json")
    ap.add_argument("--progress", default="../nabd-workbench/data/progress.json")
    a = ap.parse_args(argv)
    root = pathlib.Path(a.root)
    if a.cmd == "generate":
        specs = json.load(open(a.specs, encoding="utf-8")); prog = json.load(open(a.progress, encoding="utf-8"))
        stories, rows = build(specs, prog, scan_tests(root, {s["id"] for s in specs["stories"]}))
        (root / D).mkdir(parents=True, exist_ok=True)
        write(root / D / "stories.csv", STORY_COLS, stories); write(root / D / "matrix.csv", ROW_COLS, rows)
        if not (root / D / "decisions.csv").exists():
            write(root / D / "decisions.csv", DEC_COLS, [])
        print(summary(rows)); return 0
    errs, rows = gate(root) if a.cmd == "gate" else check(root)[:2]
    print("\n".join(errs[:50]) + (f"\n... and {len(errs) - 50} more" if len(errs) > 50 else ""))
    print(summary(rows))
    return 1 if errs else 0


if __name__ == "__main__":
    sys.exit(main())
