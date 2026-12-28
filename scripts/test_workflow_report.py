"""Verify missing, failed and incomplete regression reports are visible."""

import json
from pathlib import Path
import tempfile
import unittest

from workflow_report import summarize


class WorkflowReportTests(unittest.TestCase):
    def test_missing_report_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(FileNotFoundError):
                summarize(Path(directory))

    def test_report_lists_failed_and_not_run_steps(self):
        report = {"status": "failed", "steps": [
            {"name": "design", "status": "passed"},
            {"name": "backend-unit", "status": "failed"},
            {"name": "chromium", "status": "not_run"},
        ]}
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / "2026.json").write_text(json.dumps(report), encoding="utf-8")
            summary = summarize(path)
        self.assertIn("| backend-unit | failed |", summary)
        self.assertIn("| chromium | not_run |", summary)
        self.assertIn("整体结果：failed", summary)

    def test_invalid_step_identifier_is_rejected(self):
        report = {"status": "passed", "steps": [{"name": "secret|value", "status": "passed"}]}
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / "2026.json").write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaises(ValueError):
                summarize(path)


if __name__ == "__main__":
    unittest.main()
