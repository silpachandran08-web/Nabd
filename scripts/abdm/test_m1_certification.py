#!/usr/bin/env python3
"""IDC-020: the certification gate never passes without evidence (python3 scripts/abdm/test_m1_certification.py)."""
import datetime, pathlib, sys, tempfile, unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import m1_certification as c  # noqa: E402

TODAY = datetime.date(2027, 3, 1)


def full():
    d = c.load()
    r = d["record"]
    r["security_audit"].update(auditor="Empanelled Auditor Pvt", cert_in_empanelled=True, report_ref="AUD-2027-014", report_date="2027-01-20",
                               retest_letter_ref="RT-2027-002", scope_results={s["id"]: {"result": "no-finding"} for s in d["audit_scope"]},
                               findings=[{"id": "F-1", "severity": "High", "status": "retest-passed"}])
    r["nha_demo"].update(demo_date="2027-02-05", outcome="passed", m1_certificate_ref="NHA-CERT-0099")
    r["production"].update(secret_store_entry="abdm-client-id", credentials_loaded_on="2027-02-10", loaded_by="SRE on call",
                           smoke_test={"run_on": "2027-02-10", "result": "pass", "evidence_ref": "smoke.txt"})
    return d


class Cert(unittest.TestCase):
    def setUp(self):
        self.ev = pathlib.Path(tempfile.mkdtemp())
        (self.ev / "smoke.txt").write_text("status 200\n")
        self.orig = c.m1_runner.gate
        c.m1_runner.gate = lambda d, *a: []  # IDC-019 gate has its own tests

    def tearDown(self):
        c.m1_runner.gate = self.orig

    def gate(self, d, ev="x"):
        return c.gate(d, self.ev if ev == "x" else ev, TODAY)

    def test_repo_record_is_valid_but_never_passes(self):
        self.assertEqual(c.check(c.load()), [])
        out = c.gate(c.load(), None, TODAY)
        for ac in ("AC1", "AC2", "AC3"):
            self.assertTrue(any(w.startswith(ac) for w in out), ac)

    def test_all_probes_pass_in_repo(self):
        self.assertEqual([p for p in c.probe() if not p[2]], [])

    def test_full_evidenced_record_is_met(self):
        self.assertEqual(self.gate(full()), [])

    def test_open_high_finding_blocks(self):
        d = full(); d["record"]["security_audit"]["findings"][0]["status"] = "fixed"
        self.assertTrue(any("not retest-passed" in w for w in self.gate(d)))

    def test_critical_cannot_be_accepted_risk(self):
        d = full(); d["record"]["security_audit"]["findings"][0].update(severity="Critical", status="accepted-risk")
        self.assertTrue(any("accepted-risk" in w for w in self.gate(d)))

    def test_findings_need_retest_letter(self):
        d = full(); d["record"]["security_audit"]["retest_letter_ref"] = None
        self.assertTrue(any("retest letter" in w for w in self.gate(d)))

    def test_missing_scope_result_blocks(self):
        d = full(); del d["record"]["security_audit"]["scope_results"]["A-04"]
        self.assertTrue(any("A-04" in w for w in self.gate(d)))

    def test_placeholders_and_future_dates_rejected(self):
        d = full(); d["record"]["nha_demo"]["m1_certificate_ref"] = "TBD"
        self.assertTrue(any("AC2" in w for w in self.gate(d)))
        d = full(); d["record"]["security_audit"]["report_date"] = "2027-12-01"
        self.assertTrue(any("future" in w for w in self.gate(d)))

    def test_demo_without_m1_sandbox_pack_blocks(self):
        self.assertTrue(any("evidence directory" in w for w in self.gate(full(), ev=None)))
        c.m1_runner.gate = lambda d, *a: ["mandatory cases not passed: M1-01"]
        self.assertTrue(any("IDC-019 mandatory" in w for w in self.gate(full())))

    def test_smoke_test_needs_file_and_order(self):
        d = full(); d["record"]["production"]["smoke_test"]["evidence_ref"] = "missing.txt"
        self.assertTrue(any("not found" in w for w in self.gate(d)))
        d = full(); d["record"]["production"]["smoke_test"]["evidence_ref"] = "../../etc/passwd"
        self.assertTrue(any("not found" in w for w in self.gate(d)))
        d = full(); d["record"]["production"]["smoke_test"]["run_on"] = "2027-02-01"
        self.assertTrue(any("smoke test" in w for w in self.gate(d)))
        d = full(); d["record"]["production"]["credentials_loaded_on"] = "2027-02-01"; d["record"]["production"]["smoke_test"]["run_on"] = "2027-02-02"
        self.assertTrue(any("before the demo" in w for w in self.gate(d)))

    def test_credential_values_in_record_are_refused(self):
        d = full(); d["record"]["production"]["secret_store_entry"] = "client_secret=" + "a1" * 8  # built, not written out: a literal trips the secret scanner
        self.assertTrue(any("credential" in w for w in c.check(d)))

    def test_failing_probe_blocks(self):
        root = pathlib.Path(tempfile.mkdtemp())
        self.assertTrue(any("probe P-01" in w for w in c.gate(full(), self.ev, TODAY, root)))


if __name__ == "__main__":
    unittest.main()
