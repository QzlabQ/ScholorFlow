import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import test_entry


class TestEntryTests(unittest.TestCase):
    def test_step_groups_are_ordered(self):
        with patch.object(test_entry, "_tool", return_value="npm"):
            all_steps = test_entry.steps("test", "all")
            integration = test_entry.steps("test", "integration")
        names = [name for name, _, _ in all_steps]
        self.assertLess(names.index("design"), names.index("frontend-unit"))
        self.assertLess(names.index("frontend-unit"), names.index("backend-package"))
        self.assertLess(names.index("backend-package"), names.index("migration"))
        self.assertLess(names.index("migration"), names.index("chromium"))
        self.assertEqual([name for name, _, _ in integration],
                         ["backend-package", "migration", "backend-integration", "search"])
        self.assertEqual(integration[0][1][-2:], ["-DskipTests", "package"])
        self.assertNotIn("clean", integration[0][1], "构包不能清除前一步单测和覆盖率产物")
        coverage = {name: args for name, args, _ in all_steps}
        self.assertLess(names.index("backend-integration"), names.index("operation-coverage"))
        self.assertEqual(coverage["operation-coverage"][-1], "scripts/check_operations.py")
        self.assertIn("-N", coverage["jacoco-merge"])
        self.assertNotIn("-N", coverage["jacoco-report"])

    def test_migration_checks_jdk_before_running(self):
        with tempfile.TemporaryDirectory() as directory:
            migration = ("migration", ["python", "scripts/check_migrations.py"], Path(directory))
            with (patch.object(test_entry, "REPORTS", Path(directory)),
                  patch.object(test_entry, "steps", return_value=[migration]),
                  patch.object(test_entry, "_safe_environment", return_value={}),
                  patch.object(test_entry, "_integration_guard") as integration_guard,
                  patch.object(test_entry, "_jdk_guard", side_effect=RuntimeError("JDK 21 required")),
                  patch.object(test_entry.subprocess, "run") as run):
                run.return_value = type("Git", (), {"returncode": 0, "stdout": "abc\n"})()
                code = test_entry.run("test", "integration")
            self.assertEqual(code, 1)
            integration_guard.assert_called_once()
            self.assertEqual(run.call_count, 1)

    def test_failure_stops_following_steps_and_keeps_safe_report(self):
        with tempfile.TemporaryDirectory() as directory:
            first = ("design", ["python", "failed.py"], Path(directory))
            second = ("next", ["python", "not-run.py"], Path(directory))
            with (patch.object(test_entry, "REPORTS", Path(directory)),
                  patch.object(test_entry, "steps", return_value=[first, second]),
                  patch.object(test_entry, "_safe_environment", return_value={}),
                  patch.object(test_entry.subprocess, "run") as run):
                run.side_effect = [type("Git", (), {"returncode": 0, "stdout": "abc\n"})(),
                                   type("Result", (), {"returncode": 2, "stdout": "FAIL: test_sample", "stderr": "private-value"})()]
                code = test_entry.run("check")
            report = json.loads(next(Path(directory).glob("*.json")).read_text(encoding="utf-8"))
        self.assertEqual(code, 1)
        self.assertEqual([step["status"] for step in report["steps"]], ["failed", "not_run"])
        self.assertEqual(report["steps"][0]["reproduce"], ["python", "failed.py"])
        self.assertEqual(report["steps"][0]["failed_tests"], ["test_sample"])
        self.assertEqual(run.call_count, 2)
        self.assertNotIn("private-value", json.dumps(report))

    def test_integration_refuses_missing_local_docker(self):
        with patch.object(test_entry.shutil, "which", return_value=None):
            with self.assertRaisesRegex(RuntimeError, "Docker"):
                test_entry._integration_guard()

    def test_docker_guard_rejects_connection_overrides(self):
        with (patch.object(test_entry.shutil, "which", return_value="docker"),
              patch.object(test_entry.os, "environ", {"DOCKER_HOST": "tcp://remote.example:2375"}),
              patch.object(test_entry, "check_docker", side_effect=ValueError("远程 Docker")) as guard):
            with self.assertRaisesRegex(ValueError, "远程 Docker"):
                test_entry._integration_guard()
            self.assertEqual(guard.call_args.args[0]["DOCKER_HOST"], "tcp://remote.example:2375")

    def test_guard_failure_writes_report(self):
        with tempfile.TemporaryDirectory() as directory:
            step = ("migration", ["python", "scripts/check_migrations.py"], Path(directory))
            with (patch.object(test_entry, "REPORTS", Path(directory)),
                  patch.object(test_entry, "steps", return_value=[step]),
                  patch.object(test_entry, "_safe_environment", return_value={}),
                  patch.object(test_entry, "_integration_guard", side_effect=ValueError("本机 Docker 不可用")),
                  patch.object(test_entry.subprocess, "run") as run):
                run.return_value = type("Git", (), {"returncode": 0, "stdout": "abc\n"})()
                self.assertEqual(test_entry.run("test", "integration"), 1)
            report = json.loads(next(Path(directory).glob("*.json")).read_text(encoding="utf-8"))
            self.assertEqual(report["steps"][0]["reason"], "本机 Docker 不可用")
            self.assertEqual(run.call_count, 1)

    def test_jdk_guard_checks_runtime_and_compiler(self):
        good = type("Result", (), {"returncode": 0, "stdout": "", "stderr": "openjdk version 21.0.8"})()
        bad = type("Result", (), {"returncode": 0, "stdout": "", "stderr": "javac 25"})()
        with patch.object(test_entry.subprocess, "run", side_effect=[good, bad]) as run:
            with self.assertRaisesRegex(RuntimeError, "javac"):
                test_entry._jdk_guard()
            self.assertEqual([call.args[0][0] for call in run.call_args_list], ["java", "javac"])


if __name__ == "__main__":
    unittest.main()
