#!/usr/bin/env python3
"""IDC-020: ABDM M1 certification checklist and conformance harness (stdlib only).

  m1_certification.py check                      validate docs/compliance/abdm/m1-certification.json (shape; no secrets or placeholders)
  m1_certification.py probe [--root DIR]         repo conformance probes: static evidence that the code-level controls exist
  m1_certification.py gate [--evidence DIR] [--today YYYY-MM-DD]
                                                 exit 0 only when all three acceptance criteria are evidenced:
                                                 AC1 audit done, every scope item resulted, no Critical/High open;
                                                 AC2 NHA demo passed, certificate ref recorded, IDC-019 M1 gate met;
                                                 AC3 production credentials loaded and a passing smoke test with evidence.

The gate NEVER auto-passes: an empty record fails, probes only support (they cannot satisfy an audit or demo criterion),
placeholders ('tbd', 'n/a', 'example'...) and credential-looking values are rejected, referenced evidence files must exist.
"""
import argparse, datetime, json, pathlib, re, sys

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import m1_runner  # noqa: E402

ROOT = HERE.parents[1]
FILE = ROOT / "docs/compliance/abdm/m1-certification.json"
SEVERITY = {"Critical", "High", "Medium", "Low", "Info"}
STATUS = {"open", "fixed", "retest-passed", "accepted-risk"}
PLACEHOLDER = re.compile(r"^(tbd|todo|n/?a|none|null|xxx+|placeholder|example|test|dummy|pending|-+)$|^<.*>$|example\.|placeholder|lorem", re.I)
SECRET = re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY|AKIA[0-9A-Z]{16}|eyJ[A-Za-z0-9_-]{15,}\.[A-Za-z0-9_-]{15,}\."
                    r"|(password|passwd|secret|api[_-]?key|token|client[_-]?secret)\s*[:=]\s*['\"]?[A-Za-z0-9/+_-]{12,}", re.I)

# (id, supports audit scope item, file, regex that must match, regex that must NOT match)
PROBES = [
    ("P-01", "A-01", "backend/src/main/java/com/nabd/hms/identity/abdm/AbdmCallbackAuth.java", r"decoder == null.*\n?.*unauthorized|throw unauthorized\(\)", None),
    ("P-02", "A-01", "backend/src/main/java/com/nabd/hms/identity/abdm/AbdmCallbackAuth.java", r"decoder\.decode\(", None),
    ("P-03", "A-02", "backend/src/main/java/com/nabd/hms/identity/abdm/AbhaController.java", r"@PreAuthorize\(\"hasAuthority\('patients:edit'\)\"\)", None),
    ("P-04", "A-03", "backend/src/main/java/com/nabd/hms/identity/integration/HttpAbdmGateway.java", r"SecretResolver", r"client[_-]?secret\s*=\s*\""),
    ("P-05", "A-03", "backend/src/main/java/com/nabd/hms/identity/integration/AbdmProperties.java", r"never credentials", None),
    ("P-06", "A-04", "backend/src/main/java/com/nabd/hms/identity/integration/HttpAbdmGateway.java", r"log\.warn\(\"abdm session request refused with status \{\}\", status\)", r"log\.\w+\([^;]*(otp|abha|token)\w*\s*\)"),
    ("P-07", "A-04", "scripts/abdm/m1_runner.py", r"def redact\(", None),
]


def load(path=FILE):
    return json.loads(pathlib.Path(path).read_text())


def _text(v):
    return isinstance(v, str) and bool(v.strip()) and not PLACEHOLDER.search(v.strip())


def _date(v):
    try:
        return datetime.date.fromisoformat(v or "")
    except (TypeError, ValueError):
        return None


def _strings(v):
    if isinstance(v, str):
        yield v
    elif isinstance(v, dict):
        for x in v.values():
            yield from _strings(x)
    elif isinstance(v, list):
        for x in v:
            yield from _strings(x)


def check(doc):
    """Shape problems (empty list = valid). A blank record is valid: the gate, not check, refuses it."""
    out = []
    ids = [s.get("id") for s in doc.get("audit_scope", [])]
    if not ids or len(set(ids)) != len(ids) or not all(i and re.fullmatch(r"A-\d\d", i) for i in ids):
        out.append("audit_scope needs unique ids A-nn")
    rec = doc.get("record") or {}
    for k in ("security_audit", "nha_demo", "production"):
        if not isinstance(rec.get(k), dict):
            out.append(f"record.{k} missing")
    if any(SECRET.search(s) for s in _strings(rec)):
        out.append("record holds something that looks like a credential: record only the name of the secret-store entry")
    for i, f in enumerate((rec.get("security_audit") or {}).get("findings", [])):
        if f.get("severity") not in SEVERITY or f.get("status") not in STATUS or not f.get("id"):
            out.append(f"findings[{i}]: id, severity and status must be valid")
        elif f["severity"] in ("Critical", "High") and f["status"] == "accepted-risk":
            out.append(f"findings[{i}]: a Critical or High cannot be accepted-risk")
    return out


def probe(root=ROOT):
    """Per probe: (id, scope item, ok, why). Supports the audit; never satisfies an acceptance criterion."""
    res = []
    for pid, scope, rel, must, mustnot in PROBES:
        p = pathlib.Path(root) / rel
        if not p.is_file():
            res.append((pid, scope, False, f"missing {rel}"))
            continue
        t = p.read_text()
        if not re.search(must, t):
            res.append((pid, scope, False, f"{rel}: expected pattern not found"))
        elif mustnot and re.search(mustnot, t):
            res.append((pid, scope, False, f"{rel}: forbidden pattern present"))
        else:
            res.append((pid, scope, True, "ok"))
    return res


def gate(doc, evidence=None, today=None, root=ROOT):
    """Reasons the certification is not evidenced (empty list = met)."""
    today = today or datetime.date.today()  # shortcut: operator tooling, not request-path code
    why = [f"record: {p}" for p in check(doc)]
    rec = doc.get("record") or {}
    au, demo, prod = (rec.get(k) or {} for k in ("security_audit", "nha_demo", "production"))

    # AC1: audit
    if not (_text(au.get("auditor")) and au.get("cert_in_empanelled") is True and _text(au.get("report_ref"))):
        why.append("AC1: CERT-In empanelled auditor and audit report reference not recorded")
    rd = _date(au.get("report_date"))
    if rd is None or rd > today:
        why.append("AC1: audit report date missing or in the future")
    results = au.get("scope_results") or {}
    for s in doc.get("audit_scope", []):
        r = results.get(s["id"]) or {}
        if r.get("result") not in ("no-finding", "findings-closed"):
            why.append(f"AC1: scope item {s['id']} has no audit result")
    findings = au.get("findings") or []
    for f in findings:
        if f.get("severity") in ("Critical", "High") and f.get("status") != "retest-passed":
            why.append(f"AC1: {f.get('id')} ({f.get('severity')}) is {f.get('status')}, not retest-passed")
    if findings and not _text(au.get("retest_letter_ref")):
        why.append("AC1: findings exist but no retest letter is recorded")
    for pid, scope, ok, msg in probe(root):
        if not ok:
            why.append(f"AC1: conformance probe {pid} ({scope}) fails: {msg}")

    # AC2: demo and certificate, on top of the IDC-019 M1 gate
    dd = _date(demo.get("demo_date"))
    if demo.get("outcome") != "passed" or dd is None or dd > today or not _text(demo.get("m1_certificate_ref")):
        why.append("AC2: NHA demo not recorded as passed with a date and the M1 certificate reference")
    if rd and dd and dd < rd:
        why.append("AC2: demo recorded before the audit report")
    if evidence is None:
        why.append("AC2: no M1 sandbox evidence directory given (IDC-019 gate not evaluated)")
    else:
        why += [f"AC2: IDC-019 {r}" for r in m1_runner.gate(evidence)]

    # AC3: production credentials and smoke test
    smoke = prod.get("smoke_test") or {}
    ld, sd = _date(prod.get("credentials_loaded_on")), _date(smoke.get("run_on"))
    if not (_text(prod.get("secret_store_entry")) and _text(prod.get("loaded_by")) and ld and ld <= today):
        why.append("AC3: production credentials load (secret-store entry name, who, when) not recorded")
    if smoke.get("result") != "pass" or sd is None or sd > today or (ld and sd < ld):
        why.append("AC3: passing smoke test after the credential load not recorded")
    ev = smoke.get("evidence_ref")
    if not _text(ev):
        why.append("AC3: smoke-test evidence reference not recorded")
    elif evidence is not None and (".." in ev.split("/") or ev.startswith("/") or not (pathlib.Path(evidence) / ev).is_file()):
        why.append(f"AC3: smoke-test evidence file not found in the evidence directory: {ev}")
    if dd and ld and ld < dd:
        why.append("AC3: production credentials loaded before the demo passed")
    return why


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd", choices=["check", "probe", "gate"])
    ap.add_argument("--root", default=str(ROOT))
    ap.add_argument("--evidence")
    ap.add_argument("--today")
    a = ap.parse_args()
    if a.cmd == "check":
        out = check(load())
    elif a.cmd == "probe":
        out = [f"{p} ({s}): {m}" for p, s, ok, m in probe(a.root) if not ok]
        print(f"{sum(ok for _, _, ok, _ in probe(a.root))}/{len(PROBES)} probes ok")
    else:
        out = gate(load(), a.evidence, _date(a.today), a.root)
        print("M1 certification: " + ("MET" if not out else "NOT MET"))
    for o in out:
        print("-", o)
    sys.exit(1 if out else 0)


if __name__ == "__main__":
    main()
