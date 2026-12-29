"""Check CI selection for representative changed files and unknown scopes."""

import unittest

from workflow_scope import ALL, select


class WorkflowScopeTests(unittest.TestCase):
    def test_docs_only_skip_optional_jobs(self):
        self.assertEqual(select(["docs/specs/MOD-06.md"])[0], frozenset())

    def test_frontend_runs_browser_checks(self):
        self.assertEqual(select(["frontend/src/routes/AppRoutes.tsx"])[0],
                         frozenset(("frontend", "browser")))

    def test_backend_and_sql_run_backend(self):
        self.assertEqual(select(["backend/scholar-processing/src/main/A.java"])[0],
                         frozenset(("backend",)))
        self.assertEqual(select(["docs/构件设计/数据库设计/sql/02_rules.sql"])[0],
                         frozenset(("backend",)))

    def test_contract_auth_and_combined_changes(self):
        self.assertEqual(select(["docs/构件设计/接口设计/openapi.yaml"])[0], ALL)
        self.assertEqual(select(["backend/scholar-auth/src/main/A.java"])[0], ALL)
        self.assertEqual(select(["frontend/src/App.tsx", "backend/scholar-search/A.java"])[0], ALL)

    def test_unknown_or_unavailable_diff_runs_all(self):
        for paths in (None, [], ["unclassified.file"], [".github/workflows/ci.yml"]):
            with self.subTest(paths=paths):
                self.assertEqual(select(paths)[0], ALL)


if __name__ == "__main__":
    unittest.main()
