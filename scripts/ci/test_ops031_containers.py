#!/usr/bin/env python3
"""OPS-031: the container lint accepts the repo and rejects each seeded defect. Run: python3 -m unittest scripts/ci/test_ops031_containers.py"""
import os, sys, unittest
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import dockerfile_lint as L

D = "sha256:" + "a" * 64
GOOD = f"FROM node:22@{D} AS b\nRUN true\nFROM node:22@{D}\nCOPY --from=b /x /x\nUSER 10001:10001\n"


class Lint(unittest.TestCase):
    def test_repo_is_clean(self):
        self.assertEqual(L.main("."), [])

    def test_good_passes(self):
        self.assertEqual(L.lint_dockerfile(GOOD), [])

    def test_unpinned_base_rejected(self):
        self.assertTrue(any("not pinned" in e for e in L.lint_dockerfile(GOOD.replace(f"@{D}", ":latest", 1))))

    def test_stage_reference_needs_no_digest(self):
        self.assertEqual(L.lint_dockerfile(f"FROM a@{D} AS base\nFROM base AS app\nUSER 10001\n"), [])

    def test_arg_default_digest_counts(self):
        self.assertEqual(L.lint_dockerfile(f"ARG R=gcr.io/x:nonroot@{D}\nFROM ${{R}}\nUSER 10001\n"), [])
        self.assertTrue(L.lint_dockerfile("ARG R=gcr.io/x:nonroot\nFROM ${R}\nUSER 10001\n"))

    def test_root_or_missing_user_rejected(self):
        self.assertTrue(any("non-root" in e for e in L.lint_dockerfile(f"FROM a@{D}\n")))
        self.assertTrue(any("non-root" in e for e in L.lint_dockerfile(f"FROM a@{D}\nUSER root\n")))
        self.assertTrue(any("non-root" in e for e in L.lint_dockerfile(f"FROM a@{D}\nUSER 0\n")))

    def test_secret_in_env_or_arg_rejected(self):
        self.assertTrue(L.lint_dockerfile(GOOD + "ENV DB_PASSWORD=hunter2\n"))
        self.assertTrue(L.lint_dockerfile(GOOD + "ARG API_TOKEN=abc\n"))
        self.assertEqual(L.lint_dockerfile(GOOD + "ENV DB_PASSWORD=$X\n"), [])

    def test_add_url_needs_checksum_and_no_curl_pipe_shell(self):
        self.assertTrue(L.lint_dockerfile(GOOD + "ADD https://example.invalid/a.jar /a.jar\n"))
        self.assertEqual(L.lint_dockerfile(GOOD + f"ADD --checksum={D} https://example.invalid/a.jar /a.jar\n"), [])
        self.assertTrue(L.lint_dockerfile(GOOD + "RUN curl -sSL https://example.invalid/i | sh\n"))

    def test_workflow_actions_must_be_sha_pinned(self):
        sha = "1" * 40
        self.assertEqual(L.lint_workflow(f"- uses: a/b@{sha}  # v1\n- uses: ./.github/workflows/x.yml\n", "w"), [])
        self.assertTrue(L.lint_workflow("- uses: actions/checkout@v4\n", "w"))  # m5: no actions/ exemption
        self.assertTrue(L.lint_workflow("- uses: a/b@v4\n", "w"))
        self.assertTrue(L.lint_workflow("  uses: a/b@main\n", "w"))


if __name__ == "__main__":
    unittest.main()
