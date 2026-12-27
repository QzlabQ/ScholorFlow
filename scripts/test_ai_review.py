"""Unit tests for the DeepSeek PR review and local triage scripts."""

from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import ai_review  # noqa: E402
import pr_triage  # noqa: E402


class AiReviewTests(unittest.TestCase):
    def test_workflow_is_pinned_and_non_blocking(self):
        workflow = (ROOT / ".github/workflows/ai-review.yml").read_text(encoding="utf-8")
        self.assertIn("pull_request:", workflow)
        self.assertNotIn("pull_request_target:", workflow)
        self.assertIn("runs-on: [self-hosted, deepseek]", workflow)
        self.assertIn("ref: ${{ github.event.repository.default_branch }}", workflow)
        self.assertIn("github.event.pull_request.head.repo.full_name == github.repository", workflow)
        self.assertIn("DEEPSEEK_API_KEY: ${{ secrets.DEEPSEEK_API_KEY }}", workflow)
        self.assertRegex(workflow, r"actions/checkout@[0-9a-f]{40}")
        self.assertRegex(workflow, r"actions/setup-python@[0-9a-f]{40}")

    def test_missing_api_key_skips_gracefully(self):
        env = dict(os.environ)
        env.pop("DEEPSEEK_API_KEY", None)
        result = subprocess.run(
            [sys.executable, str(SCRIPTS / "ai_review.py")],
            cwd=ROOT,
            env=env,
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=15,
        )
        self.assertEqual(result.returncode, 0)
        self.assertIn("跳过", result.stdout)

    def test_filter_diff_excludes_generated_and_truncates(self):
        diff = (
            "diff --git a/阶段成果/old.md b/阶段成果/old.md\n+ignored\n"
            "diff --git a/backend/App.java b/backend/App.java\n+" + ("x" * 200) + "\n"
        )
        filtered, truncated, files = ai_review.filter_diff(diff, max_chars=80)
        self.assertEqual(files, ["阶段成果/old.md", "backend/App.java"])
        self.assertNotIn("ignored", filtered)
        self.assertTrue(truncated)

    def test_scan_doc_prohibited_terms_checks_only_added_markdown(self):
        diff = (
            "diff --git a/docs/guide.md b/docs/guide.md\n"
            "+++ b/docs/guide.md\n"
            "+形成完整闭环\n"
            "-旧的链路\n"
            "diff --git a/backend/A.java b/backend/A.java\n"
            "+// 闭环\n"
        )
        hits = ai_review.scan_doc_prohibited_terms(diff)
        self.assertEqual(hits, ["`docs/guide.md` 新增行包含 `闭环`"])

    def test_format_comment_contains_marker_and_details(self):
        body = ai_review.format_comment(
            {
                "verdict": "needs_fix",
                "summary": "发现空指针风险",
                "blocking_issues": [
                    {
                        "path": "backend/A.java",
                        "line": "12",
                        "issue": "未判空",
                        "suggestion": "补充 Objects.requireNonNull",
                    }
                ],
                "notes": ["可精简导入"],
            },
            "abcdef1234567890",
            "deepseek-chat",
            False,
            [],
        )
        self.assertIn(ai_review.MARKER, body)
        self.assertIn("abcdef1", body)
        self.assertIn("未判空", body)
        self.assertIn("可精简导入", body)

    def test_load_env_local_value(self):
        with tempfile.TemporaryDirectory() as tmp:
            env_file = Path(tmp) / ".env.local"
            env_file.write_text('DEEPSEEK_API_KEY="demo-local-only"\n', encoding="utf-8")
            with mock.patch.dict(os.environ, {}, clear=True):
                self.assertEqual(pr_triage.load_env_local_value("DEEPSEEK_API_KEY", env_file), "demo-local-only")

    def test_extract_json_object_strips_fences(self):
        parsed = ai_review.extract_json_object('```json\n{"verdict":"pass","summary":"ok"}\n```')
        self.assertEqual(parsed["verdict"], "pass")

    def test_triage_classify_buckets(self):
        self.assertEqual(
            pr_triage.classify_bucket(
                {"mergeable": "CONFLICTING", "ci_state": "passed", "ai_verdict": "pass"}
            ),
            "conflict",
        )
        self.assertEqual(
            pr_triage.classify_bucket(
                {"mergeable": "MERGEABLE", "ci_state": "failed", "ai_verdict": "pass"}
            ),
            "needs_fix",
        )
        self.assertEqual(
            pr_triage.classify_bucket(
                {"mergeable": "MERGEABLE", "ci_state": "passed", "ai_verdict": "pass"}
            ),
            "ready",
        )
        self.assertEqual(
            pr_triage.classify_bucket(
                {"mergeable": "MERGEABLE", "ci_state": "passed", "ai_verdict": "error"}
            ),
            "other",
        )

    def test_summarize_checks_handles_status_context_state(self):
        self.assertEqual(
            pr_triage.summarize_checks(
                {"statusCheckRollup": [{"context": "ext/check", "state": "FAILURE"}]}
            ),
            ("failed", ["ext/check"]),
        )
        self.assertEqual(
            pr_triage.summarize_checks(
                {"statusCheckRollup": [{"context": "ext/check", "state": "PENDING"}]}
            ),
            ("pending", []),
        )
        self.assertEqual(
            pr_triage.summarize_checks(
                {"statusCheckRollup": [{"context": "ext/check", "state": "SUCCESS"}]}
            ),
            ("passed", []),
        )

    def test_upsert_sticky_comment_paginates(self):
        page1 = [{"id": i, "body": "other"} for i in range(100)]
        page2 = [{"id": 999, "body": ai_review.MARKER + "\nold"}]
        calls = []

        def fake_request(method, url, token, payload=None, accept="application/vnd.github+json"):
            calls.append((method, url))
            if method == "GET" and url.endswith("&page=1"):
                return page1
            if method == "GET" and url.endswith("&page=2"):
                return page2
            return None

        with mock.patch.object(ai_review, "github_request", side_effect=fake_request):
            ai_review.upsert_sticky_comment("QzlabQ/ScholorFlow", "210", "tok", "new")
        self.assertTrue(any(m == "PATCH" and url.endswith("/999") for m, url in calls))


if __name__ == "__main__":
    unittest.main()
