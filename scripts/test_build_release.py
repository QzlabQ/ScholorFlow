"""主分支构建报告生成、回退兼容核对与发布清单预校验测试。"""

from __future__ import annotations

import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from scripts import build_release, release

REAL_SUBPROCESS_RUN = subprocess.run


def git(repo: Path, *args: str) -> None:
    subprocess.run(
        ["git", "-c", "user.name=CI", "-c", "user.email=ci@example.invalid", *args],
        cwd=repo,
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )


def write_file(path: Path, content: str | bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(content, bytes):
        path.write_bytes(content)
    else:
        path.write_text(content, encoding="utf-8")


def init_sample_repo(repo: Path) -> str:
    write_file(repo / "deploy/web/compose.yaml", "name: scholarflow-web\n")
    write_file(repo / "deploy/worker/compose.yaml", "name: scholarflow-worker\n")
    write_file(repo / "backend/db/permissions.sql", "SELECT 1;\n")
    write_file(repo / "backend/db/migration/V001__initial_schema.sql", "CREATE TABLE scholar.t(id int);\n")
    write_file(repo / "scripts/release.py", Path(release.__file__).read_bytes())
    git(repo, "init", "-q", "-b", "main")
    git(repo, "add", ".")
    git(repo, "commit", "-qm", "initial commit")
    return subprocess.check_output(
        ["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8"
    ).strip()


class BuildReleaseTests(unittest.TestCase):
    def test_current_repo_migration_sequence_and_compatibility_pass(self):
        compatible, reasons = build_release.check_rollback_compatibility(build_release.ROOT)
        self.assertTrue(compatible, reasons)

    def test_additive_migration_and_comments_keep_rollback_compatibility(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            init_sample_repo(repo)
            write_file(
                repo / "backend/db/migration/V002__add_note.sql",
                "-- DROP TABLE scholar.t;\n/* TRUNCATE scholar.t; */\n"
                "ALTER TABLE scholar.t ADD COLUMN note text;\n"
                "ALTER TABLE scholar.t ADD COLUMN flag boolean NOT NULL DEFAULT false;\n",
            )
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "add additive migration")

            compatible, reasons = build_release.check_rollback_compatibility(repo)
            self.assertTrue(compatible, reasons)

    def test_modifying_existing_migration_breaks_rollback_compatibility(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            init_sample_repo(repo)
            write_file(
                repo / "backend/db/migration/V001__initial_schema.sql",
                "CREATE TABLE scholar.t(id bigint);\n",
            )
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "modify v1")

            compatible, reasons = build_release.check_rollback_compatibility(repo)
            self.assertFalse(compatible)
            self.assertTrue(any("既有迁移被修改或移除" in reason for reason in reasons))

    def test_destructive_new_migration_breaks_rollback_compatibility(self):
        cases = [
            ("drop column", "ALTER TABLE scholar.t DROP COLUMN id;\n"),
            ("drop table", "DROP TABLE scholar.t;\n"),
            ("rename column", "ALTER TABLE scholar.t RENAME COLUMN id TO item_id;\n"),
            ("alter type", "ALTER TABLE scholar.t ALTER COLUMN id TYPE text;\n"),
            ("set not null", "ALTER TABLE scholar.t ALTER COLUMN id SET NOT NULL;\n"),
            ("not null without default", "ALTER TABLE scholar.t ADD COLUMN code text NOT NULL;\n"),
        ]
        for label, sql in cases:
            with self.subTest(case=label), tempfile.TemporaryDirectory() as temp:
                repo = Path(temp)
                init_sample_repo(repo)
                write_file(repo / "backend/db/migration/V002__breaking.sql", sql)
                git(repo, "add", ".")
                git(repo, "commit", "-qm", label)

                compatible, reasons = build_release.check_rollback_compatibility(repo)
                self.assertFalse(compatible, label)
                self.assertTrue(any("破坏回退兼容" in reason for reason in reasons), reasons)

    def test_non_contiguous_migration_versions_fail(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            init_sample_repo(repo)
            write_file(repo / "backend/db/migration/V003__gap.sql", "SELECT 1;\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "gap version")

            compatible, reasons = build_release.check_rollback_compatibility(repo)
            self.assertFalse(compatible)
            self.assertTrue(any("不连续" in reason for reason in reasons))

    def test_parse_checks_rejects_failed_or_missing_checks(self):
        with self.assertRaisesRegex(build_release.BuildReleaseError, "缺少前置检查"):
            build_release.parse_checks([])
        with self.assertRaisesRegex(build_release.BuildReleaseError, "停止发布打包"):
            build_release.parse_checks(["design-checks=success", "backend-checks=failure"])
        with self.assertRaisesRegex(build_release.BuildReleaseError, "停止发布打包"):
            build_release.parse_checks(["browser-checks=cancelled"])

    def test_inspect_images_requires_all_five_valid_digests(self):
        commit = "a" * 40

        def fake_inspect(command, **kwargs):
            ref = command[3]
            name = ref.removeprefix("scholarflow/").removesuffix(f":{commit}")
            idx = sorted(release.IMAGE_KEYS).index(name) + 1
            return SimpleNamespace(returncode=0, stdout=f"sha256:{idx:064x}\n")

        images = build_release.inspect_images(commit, runner=fake_inspect)
        self.assertEqual(set(images), release.IMAGE_KEYS)

        def bad_digest(command, **kwargs):
            return SimpleNamespace(returncode=0, stdout="invalid\n")

        with self.assertRaisesRegex(build_release.BuildReleaseError, "摘要格式无效"):
            build_release.inspect_images(commit, runner=bad_digest)

    def test_finalize_produces_packable_report_and_verified_manifest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            commit = init_sample_repo(repo)
            artifact_dir = root / "artifact"
            write_file(artifact_dir / "images.tar", b"docker archive bytes")
            summary_file = root / "summary.md"
            bundle = root / "out/release.tar.gz"

            def fake_run(command, **kwargs):
                if command[:3] == ["docker", "image", "inspect"]:
                    ref = command[3]
                    name = ref.removeprefix("scholarflow/").removesuffix(f":{commit}")
                    idx = sorted(release.IMAGE_KEYS).index(name) + 1
                    return SimpleNamespace(returncode=0, stdout=f"sha256:{idx:064x}\n", stderr="")
                if command[:2] == ["gh", "api"]:
                    payload = {
                        "path": ".github/workflows/build.yml",
                        "head_branch": "main",
                        "conclusion": "success",
                        "head_sha": commit,
                        "html_url": "https://github.com/QzlabQ/ScholorFlow/actions/runs/98765",
                    }
                    return SimpleNamespace(returncode=0, stdout=json.dumps(payload), stderr="")
                kwargs.setdefault("text", True)
                kwargs.setdefault("encoding", "utf-8")
                return REAL_SUBPROCESS_RUN(command, **kwargs)

            argv = [
                "finalize",
                "--artifact-dir", str(artifact_dir),
                "--head-sha", commit,
                "--run-id", "98765",
                "--workflow-url", "https://github.com/QzlabQ/ScholorFlow/actions/runs/98765",
                "--check", "design-checks=success",
                "--check", "secret-scan=success",
                "--check", "frontend-checks=success",
                "--check", "backend-checks=success",
                "--check", "browser-checks=success",
                "--summary-out", str(summary_file),
            ]
            with patch.object(build_release, "ROOT", repo), \
                 patch.object(build_release.release, "run_utf8", side_effect=fake_run):
                code = build_release.main(argv)

            self.assertEqual(code, 0)
            report = json.loads((artifact_dir / "report.json").read_text(encoding="utf-8"))
            self.assertEqual(set(report), {"head_sha", "run_id", "rollback_compatible", "checks", "images"})
            self.assertTrue(report["rollback_compatible"])
            self.assertEqual(report["head_sha"], commit)
            self.assertEqual(report["run_id"], 98765)
            self.assertEqual(len(report["checks"]), 6)

            manifest = json.loads((artifact_dir / "build-manifest.json").read_text(encoding="utf-8"))
            self.assertEqual(manifest["migrations"], ["backend/db/migration/V001__initial_schema.sql"])
            self.assertIn("deploy/web/compose.yaml", manifest["files"])
            self.assertIn("images.tar", manifest["files"])
            self.assertIn("report.json", manifest["files"])
            self.assertIn(commit, summary_file.read_text(encoding="utf-8"))

            pack_args = SimpleNamespace(run_id="98765", artifact_dir=artifact_dir, output=bundle)
            with patch.object(release, "ROOT", repo), \
                 patch.object(release.subprocess, "run", side_effect=fake_run):
                release.pack(pack_args)
                verified = release.verify_archive(bundle)
            self.assertEqual(verified["commit"], commit)
            self.assertEqual(verified["run_id"], 98765)

    def test_finalize_blocks_incompatible_migration_and_release_pack_rejects_it(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            init_sample_repo(repo)
            write_file(repo / "backend/db/migration/V002__drop.sql", "ALTER TABLE scholar.t DROP COLUMN id;\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "breaking migration")
            commit = subprocess.check_output(
                ["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8"
            ).strip()

            artifact_dir = root / "artifact"
            write_file(artifact_dir / "images.tar", b"docker archive bytes")
            argv = [
                "finalize",
                "--artifact-dir", str(artifact_dir),
                "--head-sha", commit,
                "--run-id", "98766",
                "--check", "design-checks=success",
            ]
            with patch.object(build_release, "ROOT", repo):
                code = build_release.main(argv)

            self.assertEqual(code, 1)
            self.assertFalse((artifact_dir / "build-manifest.json").exists())
            diagnostic = json.loads((artifact_dir / "report.json").read_text(encoding="utf-8"))
            self.assertFalse(diagnostic["rollback_compatible"])

            def fake_gh(command, **kwargs):
                if command[:2] == ["gh", "api"]:
                    return SimpleNamespace(
                        returncode=0,
                        stdout=json.dumps({
                            "path": ".github/workflows/build.yml",
                            "head_branch": "main",
                            "conclusion": "success",
                            "head_sha": commit,
                        }),
                        stderr="",
                    )
                kwargs.setdefault("text", True)
                kwargs.setdefault("encoding", "utf-8")
                return REAL_SUBPROCESS_RUN(command, **kwargs)

            with patch.object(release, "ROOT", repo), \
                 patch.object(release.subprocess, "run", side_effect=fake_gh):
                with self.assertRaisesRegex(release.ReleaseError, "迁移兼容性"):
                    release.pack(SimpleNamespace(run_id="98766", artifact_dir=artifact_dir, output=root / "out.tar.gz"))


if __name__ == "__main__":
    unittest.main()
