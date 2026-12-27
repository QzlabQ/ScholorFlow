"""PROC-08 留出集计算及冻结校验。此处仅用手算样例，不代表实际质量。"""

from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from match_quality import checked_labels, evaluate, freeze, measure


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False) + "\n", encoding="utf-8")


def write_lines(path, values):
    path.write_text("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in values),
                    encoding="utf-8")
    return sha256(path.read_bytes()).hexdigest()


class MatchQualityTests(unittest.TestCase):
    def test_archived_human_reviews_are_ready_for_evaluation(self):
        archive = (Path(__file__).resolve().parents[2]
                   / "tests/fixtures/annotations/reviewed/final")
        manifest, splits = checked_labels(archive)
        self.assertEqual(manifest["review_count"], 800)
        self.assertEqual(len(splits["tuning"]), 280)
        self.assertEqual(len(splits["holdout"]), 120)

    def setUp(self):
        self.temp = TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.annotations = self.root / "annotations"
        self.annotations.mkdir()
        self.config = self.root / "rules.json"
        write_json(self.config, {"threshold": 0.75})
        self.freeze_path = self.root / "frozen.json"
        self.report_path = self.root / "report.json"
        counts = {}
        checksums = {}
        self.labels = {}
        self.predictions = {}
        for split in ("tuning", "holdout"):
            labels, predictions = [], []
            counts[split] = {}
            for kind in ("achievement", "scholar"):
                counts[split][kind] = {"same": 1, "different": 1}
                for decision in ("same", "different"):
                    key = f"{split}-{kind}-{decision}"
                    labels.append({"pair_id": key, "kind": kind, "decision": decision,
                                   "reviews": [{"decision": decision, "reason": "手算依据"},
                                               {"decision": decision, "reason": "独立核对"}],
                                   "resolution": None,
                                   "left": {"record_id": key + "-L"},
                                   "right": {"record_id": key + "-R"}})
                    predictions.append({"pair_id": key, "kind": kind,
                                        "candidate": decision == "same",
                                        "needs_review": decision == "same",
                                        "algorithm_version": "rules-v1"})
            self.labels[split] = labels
            self.predictions[split] = self.root / f"{split}-predictions.jsonl"
            checksums[f"{split}.jsonl"] = write_lines(
                self.annotations / f"{split}.jsonl", labels)
            write_lines(self.predictions[split], predictions)
        write_json(self.annotations / "manifest.json",
                   {"version": "sim-test-v1", "simulated": True,
                    "reviewers": ["A", "B"], "counts": counts, "sha256": checksums})

    def test_freeze_and_evaluate_holdout(self):
        freeze(self.annotations, self.predictions["tuning"], self.config,
               "rules-v1", self.freeze_path)
        evaluate(self.annotations, self.predictions["holdout"], self.config,
                 self.freeze_path, self.report_path)
        report = json.loads(self.report_path.read_text(encoding="utf-8"))
        for kind in ("achievement", "scholar"):
            result = report["metrics"][kind]
            self.assertEqual(result["samples"], 2)
            self.assertEqual(result["precision"], 1)
            self.assertEqual(result["recall"], 1)
            self.assertEqual(result["reviews_per_100"], 50)
            self.assertEqual(result["unmet_targets"], [])
        with self.assertRaisesRegex(ValueError, "已存在"):
            evaluate(self.annotations, self.predictions["holdout"], self.config,
                     self.freeze_path, self.report_path)

    def test_false_recommendations_misses_and_zero_denominator(self):
        labels = {row["pair_id"]: row for row in self.labels["holdout"]}
        predictions = {row["pair_id"]: {"candidate": row["decision"] == "different",
                                        "needs_review": row["decision"] == "different"}
                       for row in self.labels["holdout"]}
        result = measure(labels, predictions)["achievement"]
        self.assertEqual(result["precision"], 0)
        self.assertEqual(result["recall"], 0)
        self.assertEqual(len(result["false_recommendation_ids"]), 1)
        self.assertEqual(len(result["missed_match_ids"]), 1)
        for row in predictions.values():
            row["candidate"] = False
            row["needs_review"] = True
        conflict_only = measure(labels, predictions)["achievement"]
        self.assertIsNone(conflict_only["precision"])
        self.assertEqual(conflict_only["review_count"], 2)

    def test_rejects_changed_labels_config_and_cross_split_records(self):
        freeze(self.annotations, self.predictions["tuning"], self.config,
               "rules-v1", self.freeze_path)
        self.config.write_text("changed", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "冻结记录"):
            evaluate(self.annotations, self.predictions["holdout"], self.config,
                     self.freeze_path, self.report_path)
        write_json(self.config, {"threshold": 0.75})
        path = self.annotations / "holdout.jsonl"
        content = path.read_text(encoding="utf-8")
        path.write_text(content.replace("holdout-achievement-same-L",
                                        "tuning-achievement-same-L"), encoding="utf-8")
        manifest = json.loads((self.annotations / "manifest.json").read_text(encoding="utf-8"))
        manifest["sha256"]["holdout.jsonl"] = sha256(path.read_bytes()).hexdigest()
        write_json(self.annotations / "manifest.json", manifest)
        with self.assertRaisesRegex(ValueError, "跨调参集"):
            checked_labels(self.annotations)

    def test_rejects_missing_or_invalid_predictions(self):
        freeze(self.annotations, self.predictions["tuning"], self.config,
               "rules-v1", self.freeze_path)
        path = self.predictions["holdout"]
        predictions = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]
        predictions[0]["candidate"] = 1
        write_lines(path, predictions)
        with self.assertRaisesRegex(ValueError, "布尔值"):
            evaluate(self.annotations, path, self.config, self.freeze_path, self.report_path)
        write_lines(path, predictions[:-1])
        with self.assertRaisesRegex(ValueError, "样本编号"):
            evaluate(self.annotations, path, self.config, self.freeze_path, self.report_path)

    def test_requires_resolution_of_disagreement(self):
        path = self.annotations / "holdout.jsonl"
        labels = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]
        labels[0]["reviews"][1]["decision"] = "different"
        checksum = write_lines(path, labels)
        manifest = json.loads((self.annotations / "manifest.json").read_text(encoding="utf-8"))
        manifest["sha256"]["holdout.jsonl"] = checksum
        write_json(self.annotations / "manifest.json", manifest)
        with self.assertRaisesRegex(ValueError, "复议"):
            checked_labels(self.annotations)


if __name__ == "__main__":
    unittest.main()
