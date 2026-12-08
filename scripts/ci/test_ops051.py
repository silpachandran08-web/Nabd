#!/usr/bin/env python3
"""OPS-051: traceability matrix and India GA gate on synthetic samples: python3 scripts/ci/test_ops051.py (needs pyyaml, repo root)."""
import json, pathlib, shutil, tempfile, unittest
import india_ga_gate as ga, traceability as tr

SPECS = {"stories": [
    {"id": "AAA-001", "title": "a", "prototype": ["s.one"], "source_refs": ["FRD 1", "FRD 2"]},
    {"id": "AAA-002", "title": "b", "prototype": [], "source_refs": ["FRD 2", "FRD 3"]},
    {"id": "AAA-0010", "title": "c", "prototype": ["s.two"], "source_refs": ["FRD 4"]}]}
PROG = {"AAA-001": {"status": "done"}, "AAA-002": {"status": "backlog"}, "AAA-0010": {"status": "review"}}


def repo(dec_rows=()):
    d = pathlib.Path(tempfile.mkdtemp())
    stories, rows = tr.build(SPECS, PROG, {"AAA-001": ["t/test_a.py"]})
    (d / D).mkdir(parents=True); (d / "t").mkdir(); (d / "t/test_a.py").write_text("x")
    tr.write(d / D / "stories.csv", tr.STORY_COLS, stories); tr.write(d / D / "matrix.csv", tr.ROW_COLS, rows)
    tr.write(d / D / "decisions.csv", tr.DEC_COLS, list(dec_rows))
    return d


D = tr.D


class Matrix(unittest.TestCase):
    def test_states_never_promoted(self):
        _, rows = tr.build(SPECS, PROG, {"AAA-001": ["t/test_a.py"]})
        r = {x["ref"]: x for x in rows}
        self.assertEqual((r["FRD 1"]["state"], r["FRD 1"]["signed_off"], r["FRD 1"]["test_files"]), ("built", "yes", 1))
        self.assertEqual((r["FRD 2"]["state"], r["FRD 2"]["signed_off"]), ("partial", "no"))
        self.assertEqual((r["FRD 3"]["state"], r["FRD 3"]["screens"], r["FRD 3"]["test_files"]), ("missing", "", 0))
        self.assertEqual((r["FRD 4"]["state"], r["FRD 4"]["signed_off"]), ("built", "no"))  # review is not signed off

    def test_id_prefix_is_not_a_hit(self):
        d = pathlib.Path(tempfile.mkdtemp()); (d / "src/test").mkdir(parents=True)
        (d / "src/test/T.java").write_text("AAA-0010 only")
        import subprocess; subprocess.run(["git", "init", "-q"], cwd=d); subprocess.run(["git", "add", "."], cwd=d)
        hit = tr.scan_tests(d, {"AAA-001", "AAA-0010"})
        self.assertEqual(list(hit), ["AAA-0010"]); shutil.rmtree(d)

    def test_check_passes_and_catches_breakage(self):
        d = repo()
        self.assertEqual(tr.check(d)[0], [])
        (d / "t/test_a.py").unlink()
        self.assertTrue(any("not found" in e for e in tr.check(d)[0]))
        shutil.rmtree(d)

    def test_row_without_story_fails(self):
        d = repo(); m = d / D / "matrix.csv"
        m.write_text(m.read_text() + "FRD 9,FRD,,missing,no,,0\n")
        self.assertIn("FRD 9: no story", tr.check(d)[0]); shutil.rmtree(d)

    def test_missing_rule(self):
        d = repo()
        errs, _ = tr.gate(d)
        self.assertEqual(errs, ["FRD 3: Missing (stories AAA-002) without a DEC-nn decision"])
        d2 = repo([{"ref": "FRD 3", "decision": "DEC-12", "note": ""}])
        self.assertEqual(tr.gate(d2)[0], [])
        d3 = repo([{"ref": "FRD 3", "decision": "later", "note": ""}])
        self.assertTrue(any("DEC-nn" in e for e in tr.gate(d3)[0]))
        for x in (d, d2, d3): shutil.rmtree(x)


class Ga(unittest.TestCase):
    EV = {"defects": {"open_s1": 0, "open_s2": 0, "link": "q"}, "pentest": {"report_id": "PT-1", "retest_passed": True},
          "prod_rls": {"conclusion": "success", "link": "r"}, "safety_case": {"signed_by": "CSO", "signed_on": "2027-03-01", "ref": "SC-1"},
          "dpdp_pack": {"url": "https://x.example/dpdp", "live_on": "2027-04-01"}, "pilots": {"converted": 3, "total": 5, "link": "p"}}
    P1 = {"criteria": [{"id": i, "status": "PASS"} for i in ga.MOMENTS + ["day_close", "sus"]]}
    GOOD = {"percent": 95.0, "verified": 64, "total": 67, "mapping_errors": []}

    def run_pack(self, ev, p1=P1, today="2027-05-01", dec=({"ref": "FRD 3", "decision": "DEC-1", "note": ""},)):
        d = repo(dec)
        old = (ga.p1.controls, ga.pentest_pack.ga_gate)
        ga.p1.controls = lambda root, junit: (True, self.GOOD, [])
        ga.pentest_pack.ga_gate = lambda root: []
        try:
            return {c["id"]: c for c in ga.build(d, "abc1234", [], ev, p1, today + "T00:00:00+00:00")["criteria"]}
        finally:
            ga.p1.controls, ga.pentest_pack.ga_gate = old; shutil.rmtree(d)

    def test_all_evidence_passes(self):
        self.assertTrue(all(c["status"] == "PASS" for c in self.run_pack(self.EV).values()))

    def test_no_evidence_is_red_never_assumed(self):
        c = self.run_pack({}, None)
        self.assertEqual([i for i, x in c.items() if x["status"] == "PASS"], [2, 11])  # only controls + traceability
        self.assertIn("no evidence supplied", c[1]["detail"])

    def test_dpdp_deadline_and_not_yet_live(self):
        late = dict(self.EV, dpdp_pack={"url": "u", "live_on": "2027-05-13"})
        self.assertEqual(self.run_pack(late, today="2027-06-01")[6]["status"], "FAIL")
        future = dict(self.EV, dpdp_pack={"url": "u", "live_on": "2027-04-20"})
        self.assertEqual(self.run_pack(future, today="2027-04-01")[6]["status"], "FAIL")
        self.assertEqual(self.run_pack(dict(self.EV, dpdp_pack={"live_on": "2027-04-01"}))[6]["status"], "FAIL")  # no URL

    def test_pilots_and_phase1(self):
        self.assertEqual(self.run_pack(dict(self.EV, pilots={"converted": 2, "total": 5}))[10]["status"], "FAIL")
        bad = {"criteria": [{"id": "booking", "status": "FAIL"}] + self.P1["criteria"][1:]}
        self.assertIn("booking", self.run_pack(self.EV, bad)[7]["detail"])

    def test_open_defect_and_open_traceability_row(self):
        self.assertEqual(self.run_pack(dict(self.EV, defects={"open_s1": 0, "open_s2": 1}))[1]["status"], "FAIL")
        self.assertEqual(self.run_pack(self.EV, dec=())[11]["status"], "FAIL")

    def test_record(self):
        d = pathlib.Path(tempfile.mkdtemp()); (d / "docs/gates").mkdir(parents=True)
        f = d / ga.RECORD
        f.write_text("- Decision: go\n- Date:\n- Attendee Founder: A\n- Attendee CTO:\n- Attendee CSO: C\n- Attendee DPO: D\n- Pack commit: zz\n")
        errs = ga.check_record(d)[1]
        self.assertEqual(len(errs), 3); shutil.rmtree(d)
        self.assertEqual(ga.check_record(pathlib.Path("."))[1], [])  # the committed record


if __name__ == "__main__":
    unittest.main()
