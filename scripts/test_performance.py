"""T-18 measurement and environment guards."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import performance


def sample(metric, value, **tags):
    return json.dumps({"type": "Point", "metric": metric, "data": {"value": value, "tags": tags}})


class PerformanceTests(unittest.TestCase):
    def test_script_entry_runs_preflight_and_returns_failure(self):
        environment = {key: value for key, value in os.environ.items()
                       if not key.startswith("SF_")}
        result = subprocess.run([sys.executable, str(performance.ROOT / "scripts/performance.py")],
                                cwd=performance.ROOT, env=environment, capture_output=True,
                                text=True, check=False)
        self.assertEqual(result.returncode, 1)
        self.assertIn("缺少隔离性能环境配置", result.stderr)
        self.assertIn("报告：", result.stdout)

    def test_seed_prefers_project_python(self):
        from types import SimpleNamespace

        with tempfile.TemporaryDirectory() as directory:
            python = Path(directory) / "python"
            python.touch()
            with (patch.object(performance, "project_python", return_value=python),
                  patch.object(performance, "REPORTS", Path(directory)),
                  patch.object(performance, "settings", return_value={}),
                  patch.object(performance, "containers", return_value={}),
                  patch.object(performance.subprocess, "run",
                               return_value=SimpleNamespace(returncode=1)) as run):
                self.assertEqual(performance.run(), 1)
            self.assertEqual(run.call_args.args[0][0], str(python))
            self.assertEqual(run.call_args.args[0][1], str(performance.ROOT / "scripts/data/seed.py"))

    def test_p95_uses_190th_of_200_and_keeps_retry_separate(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "raw.json"
            lines = []
            for index in range(200):
                tags = {"group": "search", "query_id": f"case-{index % 4}"}
                lines.append(sample("sf_original_duration", index + 1, **tags))
                lines.append(sample("sf_original_result", 1, **dict(tags, success=str(index != 0).lower())))
            lines.append(sample("sf_retry", 1, group="search", success="true"))
            path.write_text("\n".join(lines) + "\n", encoding="utf-8")
            result = performance.summarize(path, "search")
        self.assertEqual(result["p95_ms"], 190)
        self.assertEqual(result["failures"], 1)
        self.assertEqual(result["retries"], {"true": 1})
        self.assertEqual(result["query_counts"], {f"case-{i}": 50 for i in range(4)})
        self.assertTrue(result["passed"])

    def test_missing_sample_and_two_failures_fail(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "raw.json"
            lines = [sample("sf_original_duration", 100, group="statistics", query_id="year")
                     for _ in range(199)]
            lines += [sample("sf_original_result", 1, group="statistics", success="false") for _ in range(2)]
            lines += [sample("sf_original_result", 1, group="statistics", success="true") for _ in range(197)]
            path.write_text("\n".join(lines) + "\n", encoding="utf-8")
            result = performance.summarize(path, "statistics")
        self.assertEqual(result["samples"], 199)
        self.assertEqual(result["failures"], 2)
        self.assertIsNone(result["p95_ms"])
        self.assertFalse(result["passed"])

    def test_refuses_remote_and_missing_settings(self):
        with self.assertRaises(performance.PerformanceError):
            performance.settings({})
        base = {name: "private" for name in ("SF_TEST_DB_MIGRATION_PASSWORD",
                                             "SF_TEST_DB_WEB_PASSWORD", "SF_TEST_DB_WORKER_PASSWORD",
                                             "SF_REQUEST_HMAC_KEY")}
        base["SF_PERF_BASE_URL"] = "http://127.0.0.1:8080"
        self.assertEqual(performance.settings(base)["SF_DB_NAME"], "scholarflow_test")
        for name, value in (("DOCKER_HOST", "tcp://elsewhere"),
                            ("SF_PERF_BASE_URL", "https://cloud.invalid")):
            with self.subTest(name=name), self.assertRaises(performance.PerformanceError):
                performance.settings(dict(base, **{name: value}))

    def test_no_container_fails_before_database_or_k6(self):
        with patch.object(performance, "check_docker"), patch.object(
                performance.subprocess, "run", return_value=type("Result", (), {
                    "returncode": 0, "stdout": ""})()):
            with self.assertRaises(performance.PerformanceError):
                performance.containers()


if __name__ == "__main__":
    unittest.main()
