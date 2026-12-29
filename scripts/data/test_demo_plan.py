"""QA-05 真实来源试读样本与云端演示清单的离线单元测试。"""

from __future__ import annotations

import json
from pathlib import Path
import shutil
import tempfile
import unittest

import demo_plan
import import_preparation


ROOT = demo_plan.ROOT
DEMO = ROOT / "tests/fixtures/demo"


class DemoPlanTests(unittest.TestCase):
    def test_committed_demo_manifest_and_trial_pass_validation(self):
        manifest = demo_plan.validate_demo_plan(DEMO, ROOT)
        summary = manifest["trial_verification"]["d01_summary"]
        self.assertEqual(summary["unique_ids"], 100)
        self.assertEqual(summary["forbidden_key_hits"], 0)
        self.assertEqual(summary["reader_compatible_count"], 100)
        self.assertEqual(len(summary["represented_institutions"]), 9)
        self.assertEqual(len(summary["represented_subfields"]), 6)
        self.assertEqual(manifest["trial_verification"]["reread_check"]["exact_projected_digest_matches"], 100)
        self.assertEqual(manifest["cloud_demo_plan"]["planned_total_deduplicated"], 11300)

    def test_trial_file_is_compatible_with_dblp_intersection_script(self):
        dois, digest = import_preparation.paper_dois(DEMO / "openalex-trial-100.json")
        self.assertGreaterEqual(len(dois), 90)
        self.assertEqual(len(digest), 64)

    def test_cli_check_command_succeeds(self):
        self.assertEqual(demo_plan.main(["check", "--demo-dir", str(DEMO), "--root", str(ROOT)]), 0)

    def test_canonical_digest_is_key_order_invariant(self):
        first = {"b": 2, "a": {"y": 1, "x": [3, 4]}, "c": None}
        second = {"c": None, "a": {"x": [3, 4], "y": 1}, "b": 2}
        self.assertEqual(demo_plan.canonical_digest(first), demo_plan.canonical_digest(second))

    def test_reader_compatibility_rejects_incomplete_records(self):
        sample = json.loads((DEMO / "openalex-trial-100.json").read_text(encoding="utf-8"))["results"][0]
        self.assertTrue(demo_plan.is_reader_compatible(sample))
        for mutator in (
            lambda r: r.update(id="W123"),
            lambda r: r.update(title="   "),
            lambda r: r.update(publication_year=2019),
            lambda r: r.update(authorships=[]),
        ):
            copy = json.loads(json.dumps(sample))
            mutator(copy)
            self.assertFalse(demo_plan.is_reader_compatible(copy))

    def _copy_demo_workspace(self, target: Path) -> tuple[Path, Path]:
        for rel in (
            "tests/fixtures/demo/openalex-trial-100.json",
            "tests/fixtures/demo/manifest.json",
            "tests/fixtures/sources/public.json",
            "tests/fixtures/imports/approved/D02-dblp.csv",
            "tests/fixtures/imports/approved/manifest.json",
            "tests/fixtures/imports/simulated/manifest.json",
            "tests/fixtures/performance/manifest.json",
            "docs/开发约定/来源登记.json",
        ):
            dest = target / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / rel, dest)
        return target / "tests/fixtures/demo", target

    def test_source_registry_allows_crlf_but_rejects_changed_content(self):
        with tempfile.TemporaryDirectory() as tmp:
            demo_dir, root = self._copy_demo_workspace(Path(tmp))
            registry = root / "docs/开发约定/来源登记.json"
            data = registry.read_bytes().replace(b"\r\n", b"\n")
            for newline in (b"\n", b"\r\n"):
                with self.subTest(newline=newline):
                    registry.write_bytes(data.replace(b"\n", newline))
                    demo_plan.validate_demo_plan(demo_dir, root)

            registry.write_bytes(data.replace(b"OpenAlex", b"Changed", 1))
            with self.assertRaisesRegex(ValueError, "校验摘要不匹配.*来源登记"):
                demo_plan.validate_demo_plan(demo_dir, root)

    def test_rejects_missing_or_inconsistent_directory_evidence(self):
        with tempfile.TemporaryDirectory() as tmp:
            demo_dir, root = self._copy_demo_workspace(Path(tmp))
            path = demo_dir / "manifest.json"
            original = path.read_bytes()
            for mutate in (
                lambda e: e.update(approved_dblp_has_baseline_doi=False),
                lambda e: e.update(live_d03_baseline_doi_matched=False),
                lambda e: e.update(trial_crossref_spot_checks=[]),
                lambda e: e["trial_crossref_spot_checks"][0].update(crossref_doi="10.1234/other"),
                lambda e: e.update(trial_crossref_spot_checks=e["trial_crossref_spot_checks"][:1] * 2),
            ):
                with self.subTest(mutation=mutate):
                    manifest = json.loads(original)
                    mutate(manifest["trial_verification"]["directory_cross_check"])
                    path.write_text(json.dumps(manifest), encoding="utf-8")
                    with self.assertRaisesRegex(ValueError, "目录核对"):
                        demo_plan.validate_demo_plan(demo_dir, root)

    def test_rejects_tampered_digest_forbidden_keys_and_bad_counts(self):
        with tempfile.TemporaryDirectory() as tmp:
            demo_dir, temp_root = self._copy_demo_workspace(Path(tmp))
            trial_path = demo_dir / "openalex-trial-100.json"
            manifest_path = demo_dir / "manifest.json"
            original_trial = trial_path.read_bytes()
            original_manifest = manifest_path.read_bytes()

            # 1. 篡改清单文件摘要应被拦截
            bad_manifest = json.loads(original_manifest)
            bad_manifest["artifacts"]["tests/fixtures/sources/public.json"] = "0" * 64
            manifest_path.write_text(json.dumps(bad_manifest), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "校验摘要"):
                demo_plan.validate_demo_plan(demo_dir, temp_root)

            # 2. 演示计划数量越界应被拦截
            bad_manifest = json.loads(original_manifest)
            bad_manifest["cloud_demo_plan"]["planned_total_by_type"]["paper"] = 9999
            bad_manifest["cloud_demo_plan"]["planned_total_deduplicated"] = 11199
            manifest_path.write_text(json.dumps(bad_manifest), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "10,000"):
                demo_plan.validate_demo_plan(demo_dir, temp_root)

            # 3. 出现禁止保存的摘要内容应被拦截
            manifest_path.write_bytes(original_manifest)
            bad_trial = json.loads(original_trial)
            work = bad_trial["results"][0]
            work["abstract_inverted_index"] = {"forbidden": [0]}
            bad_trial["digests"][work["id"]]["projected_sha256"] = demo_plan.canonical_digest(work)
            trial_path.write_text(json.dumps(bad_trial), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "禁止保存"):
                demo_plan.validate_demo_plan(demo_dir, temp_root)

            # 4. 命令行在校验失败时返回非零状态码
            self.assertEqual(
                demo_plan.main(["check", "--demo-dir", str(demo_dir), "--root", str(temp_root)]),
                1,
            )


if __name__ == "__main__":
    unittest.main()
