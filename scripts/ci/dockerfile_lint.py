#!/usr/bin/env python3
"""OPS-031 static container lint (no Docker needed). Usage: python3 scripts/ci/dockerfile_lint.py [repo-root]
Every Dockerfile in the repo must: pin each external base image by sha256 digest (an ARG default counts), end in a
non-root USER, keep secrets out of ARG/ENV, fetch remote files only with --checksum, and have a .dockerignore next to
its build context. Every third-party workflow action must be pinned to a full commit SHA (GitHub-owned actions/* may use a major tag, which
the ci.yml monorepo test reads; local ./ workflows excepted)."""
import re, subprocess, sys
from pathlib import Path

DIGEST = re.compile(r"@sha256:[0-9a-f]{64}$")
SECRET_NAME = re.compile(r"(PASSWORD|PASSWD|SECRET|TOKEN|API_?KEY|PRIVATE_?KEY)", re.I)
# Dockerfile -> directory holding its .dockerignore (the build context, per the header comment of each file)
ROOTS = {"Dockerfile": ".", "infra/preview/web.Dockerfile": "frontend"}


def logical_lines(text):
    out, cur = [], ""
    for raw in text.splitlines():
        s = raw.strip()
        if not cur and (not s or s.startswith("#")):
            continue
        cur += s[:-1] + " " if s.endswith("\\") else s
        if not s.endswith("\\"):
            out.append(cur.strip()); cur = ""
    return out


def lint_dockerfile(text, name="Dockerfile"):
    errs, args, stages, last = [], {}, {}, None  # stages: name -> USER it ends with (a stage inherits its parent's)
    for l in logical_lines(text):
        k, _, rest = l.partition(" ")
        k = k.upper()
        if k == "ARG":
            n, _, v = rest.partition("=")
            args[n.strip()] = v.strip()
            if SECRET_NAME.search(n) and v: errs.append(f"{name}: ARG {n} carries a secret-looking default")
        elif k == "ENV":
            for m in re.finditer(r"(\w+)=(\S+)", rest):
                if SECRET_NAME.search(m.group(1)) and not m.group(2).startswith("$"):
                    errs.append(f"{name}: ENV {m.group(1)} carries a secret-looking value")
        elif k == "FROM":
            m = re.match(r"(?:--\S+\s+)*(\S+)(?:\s+AS\s+(\S+))?$", rest, re.I)
            img = re.sub(r"\$\{?(\w+)\}?", lambda x: args.get(x.group(1), x.group(0)), m.group(1))
            parent = stages.get(img.lower(), False)  # False: external image
            if parent is False and img != "scratch" and not DIGEST.search(img):
                errs.append(f"{name}: base image {img} is not pinned by @sha256 digest")
            last = {"user": parent or None, "name": (m.group(2) or "").lower()}
            if last["name"]: stages[last["name"]] = last["user"]
        elif k == "USER" and last is not None:
            last["user"] = rest.split(":")[0].strip()
            if last["name"]: stages[last["name"]] = last["user"]
        elif k == "ADD" and re.search(r"https?://", rest) and "--checksum=" not in rest:
            errs.append(f"{name}: ADD from a URL without --checksum")
        elif k == "RUN" and last is not None and re.search(r"(curl|wget)[^|;&]*\|\s*(sh|bash)", rest):
            errs.append(f"{name}: RUN pipes a download into a shell")
    if last is None:
        errs.append(f"{name}: no FROM")
    elif last["user"] in (None, "root", "0"):
        errs.append(f"{name}: final stage does not switch to a non-root USER")
    return errs


def lint_workflow(text, name):
    errs = []
    for m in re.finditer(r"(?m)^\s*(?:-\s+)?uses:\s*([^\s#]+)", text):
        ref = m.group(1)
        if ref.startswith("./") or ref.startswith("actions/"): continue
        if not re.search(r"@[0-9a-f]{40}$", ref):
            errs.append(f"{name}: action {ref} is not pinned to a commit SHA")
    return errs


def main(root="."):
    root = Path(root)
    files = subprocess.run(["git", "ls-files"], cwd=root, capture_output=True, text=True, check=True).stdout.split("\n")
    errs = []
    for f in files:
        if f.endswith("Dockerfile") or f.endswith(".Dockerfile"):
            errs += lint_dockerfile((root / f).read_text(), f)
            ctx = ROOTS.get(f, str(Path(f).parent))
            if not (root / ctx / ".dockerignore").exists(): errs.append(f"{f}: no .dockerignore in {ctx}/")
    for w in ("ci", "container-scan"):
        errs += lint_workflow((root / f".github/workflows/{w}.yml").read_text(), w + ".yml")
    return errs


if __name__ == "__main__":
    e = main(sys.argv[1] if len(sys.argv) > 1 else ".")
    print("\n".join(e) or "dockerfile lint: ok")
    sys.exit(1 if e else 0)
