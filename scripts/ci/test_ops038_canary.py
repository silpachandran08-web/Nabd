#!/usr/bin/env python3
"""OPS-038 checks: python3 -m unittest scripts.ci.test_ops038_canary (repo root). Dry-run only; nothing deploys."""
import datetime as dt, importlib.util, json, pathlib, tempfile, unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("canary", ROOT / "infra/prod-in/canary/canary.py")
canary = importlib.util.module_from_spec(spec); spec.loader.exec_module(canary)
CFG = canary.load()
NEW = "ghcr.io/o/nabd-core@sha256:" + "a" * 64
OLD = "ghcr.io/o/nabd-core@sha256:" + "b" * 64
GOOD = {"canary": {"error_rate": 0.2, "p95": 100}, "baseline": {"error_rate": 0.2, "p95": 100}}


def ist(h, m=0):  # an instant that is h:m on the cell clock (+05:30)
    return dt.datetime(2026, 12, 7, h, m, tzinfo=dt.timezone(dt.timedelta(hours=5, minutes=30)))


class Clock:
    def __init__(self): self.t = 0.0
    def __call__(self): self.t += 7; return self.t


def run(rows):
    r = canary.Runner(CFG, clock=Clock(), sleep=lambda s: None, out=lambda s: None)
    return r, r.run(NEW, OLD, canary.FixtureMetrics(rows))


class Guard(unittest.TestCase):
    def test_peak_windows_block_and_edges(self):
        for h, m, blocked in [(9, 59, False), (10, 0, True), (12, 59, True), (13, 0, False), (16, 59, False), (17, 0, True), (19, 59, True), (20, 0, False)]:
            self.assertEqual(not canary.guard(CFG, "prod-in", ist(h, m))[0], blocked, (h, m))

    def test_window_uses_cell_timezone_not_utc(self):
        utc = dt.datetime(2026, 12, 7, 5, 0, tzinfo=dt.timezone.utc)  # 10:30 in the cell
        self.assertFalse(canary.guard(CFG, "prod-in", utc)[0])

    def test_hotfix_needs_approver(self):
        self.assertFalse(canary.guard(CFG, "prod-in", ist(11), hotfix=True)[0])
        self.assertFalse(canary.guard(CFG, "prod-in", ist(11), hotfix=True, approver="  ")[0])
        self.assertTrue(canary.guard(CFG, "prod-in", ist(11), hotfix=True, approver="oncall")[0])

    def test_windows_come_from_config_only(self):
        self.assertNotRegex((ROOT / "infra/prod-in/canary/canary.py").read_text(), r"Kolkata|10:00|17:00")
        self.assertEqual(CFG["stages"], [5, 25, 100])
        self.assertEqual(CFG["analysis_seconds"], 600)


class Rollout(unittest.TestCase):
    def test_healthy_rollout_shifts_5_25_100(self):
        r, rc = run({"5": [GOOD], "25": [GOOD]})
        self.assertEqual(rc, 0)
        shifts = [c for c in r.log if "modify-rule" in c]
        self.assertEqual([("Weight=5" in c, "Weight=25" in c, "Weight=100" in c) for c in shifts], [(True, False, False), (False, True, False), (False, False, True)])

    def test_error_rate_breach_rolls_back_to_previous_digest(self):
        bad = {"canary": {"error_rate": 1.3, "p95": 100}, "baseline": {"error_rate": 0.2, "p95": 100}}  # +1.1pp
        r, rc = run({"5": [GOOD, bad]})
        self.assertEqual(rc, 3)
        self.assertIn(OLD, r.log[-1]); self.assertIn("Weight=0", r.log[-2])
        self.assertFalse(any("Weight=25" in c for c in r.log))

    def test_no_metrics_data_rolls_back_not_fails_open(self):
        r, rc = run({})  # sample() raises: no data for the stage
        self.assertEqual(rc, 3)
        self.assertIn(OLD, r.log[-1]); self.assertIn("Weight=0", r.log[-2])

    def test_p95_breach_at_second_stage(self):
        slow = {"canary": {"error_rate": 0.2, "p95": 125}, "baseline": {"error_rate": 0.2, "p95": 100}}
        _, rc = run({"5": [GOOD], "25": [slow]})
        self.assertEqual(rc, 3)

    def test_exactly_at_threshold_is_not_a_breach(self):
        edge = {"canary": {"error_rate": 1.2, "p95": 120}, "baseline": {"error_rate": 0.2, "p95": 100}}
        self.assertEqual(run({"5": [edge], "25": [edge]})[1], 0)

    def test_rollback_over_deadline_is_reported(self):
        r = canary.Runner(CFG, clock=type("C", (), {"t": 0, "__call__": lambda s: setattr(s, "t", s.t + 200) or s.t})())
        r.out = lambda s: None
        self.assertFalse(r.rollback(OLD)[0])

    def test_dry_run_never_executes(self):
        r = canary.Runner(CFG, apply=False, out=lambda s: None)
        r.sh("false")  # would raise CalledProcessError if it ran


class Cli(unittest.TestCase):
    def cli(self, *a): return canary.main(list(a))

    def test_exit_codes_and_tag_refusal(self):
        with tempfile.TemporaryDirectory() as d:
            f = pathlib.Path(d) / "m.json"; f.write_text(json.dumps({"5": [GOOD], "25": [GOOD]}))
            ok = ["run", "--cell", "prod-in", "--new", NEW, "--previous", OLD, "--metrics-file", str(f)]
            self.assertEqual(self.cli(*ok, "--now", "2026-12-07T02:00:00+05:30"), 0)
            self.assertEqual(self.cli(*ok, "--now", "2026-12-07T11:00:00+05:30"), 2)
            self.assertEqual(self.cli(*ok, "--now", "2026-12-07T11:00:00+05:30", "--hotfix", "--approver", "x"), 0)
            self.assertEqual(self.cli("run", "--cell", "prod-in", "--new", "ghcr.io/o/nabd-core:latest", "--previous", OLD, "--metrics-file", str(f)), 1)

    def test_missing_metrics_source_is_not_healthy(self):
        self.assertEqual(self.cli("run", "--cell", "prod-in", "--new", NEW, "--previous", OLD, "--now", "2026-12-07T02:00:00+05:30"), 1)

    def test_expand_check(self):
        self.assertEqual(canary.expand_violations({"a": "ALTER TABLE t ADD COLUMN c int; -- DROP COLUMN old"}), [])
        bad = canary.expand_violations({"b": "ALTER TABLE t DROP COLUMN c; ALTER TABLE t ALTER COLUMN d SET NOT NULL; ALTER TABLE t RENAME TO u;"})
        self.assertEqual(len(bad), 3)


class Docs(unittest.TestCase):
    def test_runbook_and_workflow_wired(self):
        rb = (ROOT / "docs/runbooks/prod-canary-rollback.md").read_text()
        for s in ("5% -> 25% -> 100%", "rollback", "quarterly", "hotfix", "expand"):
            self.assertIn(s, rb)
        wf = (ROOT / ".github/workflows/prod-in.yml").read_text()
        self.assertIn("canary.py guard", wf); self.assertIn("test_ops038_canary", wf)


if __name__ == "__main__":
    unittest.main()
