import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import test_entry


class TestEntryTests(unittest.TestCase):
    def test_step_groups_are_ordered(self):
        with patch.object(test_entry, "_tool", return_value="npm"):
            names = [name for name, _, _ in test_entry.steps("test", "all")]
        self.assertLess(names.index("design"), names.index("frontend-unit"))
        self.assertLess(names.index("frontend-unit"), names.index("migration"))
        self.assertLess(names.index("migration"), names.index("chromium"))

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


if __name__ == "__main__":
    unittest.main()
