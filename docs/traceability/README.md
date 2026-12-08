# Requirement traceability matrix (OPS-051)

`matrix.csv`: one row per source requirement reference (the `source_refs` of every workbench story: FRD, founder brief, old plan, RM, QA, ...) with its stories (tasks), derived `state`, `signed_off`, prototype screens and the number of test files. `stories.csv`: each story's status, screens and the repo test files that name its ID (a file naming the ID shows a test exists, not that it passed). Unknown stays blank; nothing is promoted: `signed_off = yes` only when every story is `done`, `state = built` means stories are done or in review.

- Regenerate each sprint (workbench sits outside the repo): `python3 scripts/ci/traceability.py generate --specs ../nabd-workbench/data/specs.json --progress ../nabd-workbench/data/progress.json`, then commit the three CSVs.
- `traceability.py check` (CI, checked-in files only): every row has a story, files exist, decisions are well formed.
- `traceability.py gate`: a `missing` row (no built story) needs a `DEC-nn` in `decisions.csv` (`ref,decision,note`). Red until each has one; decide, do not edit the state.
- Limit: requirements that no story cites are invisible here; add them as stories (or to the founder-brief review at T-073, T-188, T-243).
- GA gate: `docs/gates/india-ga.md`, `scripts/ci/india_ga_gate.py`, workflow `india-ga-gate.yml`.
