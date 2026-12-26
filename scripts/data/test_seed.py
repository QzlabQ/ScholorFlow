"""DATA-06 的离线保护检查。"""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

import seed
from dev_env import parse_env_text
from generate import render
from local_search import SearchError


class GuardTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.values = parse_env_text((seed.ROOT / ".env.example").read_text(encoding="utf-8"))
        self.values["SF_DB_MIGRATION_PASSWORD"] = "placeholder"

    def test_reject_non_local_targets_before_connection(self):
        for key, value in [
            ("SF_DB_HOST", "db.invalid"), ("SF_DB_NAME", "scholarflow_test"),
            ("SF_DB_MIGRATION_USER", "postgres"), ("SF_DB_SCHEMA", "public"),
            ("SPRING_PROFILES_ACTIVE", "demo"), ("SF_STORAGE_TYPE", "obs"),
            ("SF_SEARCH_URL", "http://example.invalid:9200"), ("SF_STORAGE_ROOT", ".local/../other"),
            ("SF_COLLECTION_ENABLED", "true"), ("SF_STORAGE_ROOT", ".local/storage/proof"),
        ]:
            with self.subTest(key=key), self.assertRaises((seed.SeedError, ValueError, SearchError)):
                seed.target(dict(self.values, **{key: value}), self.root)
        with patch.dict(os.environ, PGSERVICE="elsewhere"), self.assertRaises(seed.SeedError):
            seed.target(self.values, self.root)
        self.assertFalse(list(self.root.iterdir()))

    def test_corrupt_fixture_and_raw_file_are_not_overwritten(self):
        for relative, content in render("minimal").items():
            path = self.root / relative
            path.parent.mkdir(exist_ok=True, parents=True)
            path.write_bytes(content)
        data, _ = seed.snapshot("minimal", self.root)
        path = self.root / "minimal/data.json"
        path.write_bytes(b"{}")
        with self.assertRaises(seed.SeedError):
            seed.snapshot("minimal", self.root)
        self.assertEqual(path.read_bytes(), b"{}")
        source = self.root / "source"
        seed.store_records(source, data)
        path = next(source.iterdir())
        path.write_bytes(b"modified")
        with self.assertRaises(seed.SeedError):
            seed.store_records(source, data)
        self.assertEqual(path.read_bytes(), b"modified")

    def test_delivery_is_exclusive(self):
        request = uuid4()
        file = seed.deliver(self.root, request, {"x": "first"})
        with self.assertRaises(FileExistsError):
            seed.deliver(self.root, request, {"x": "second"})
        self.assertEqual(json.loads(file.read_bytes()), {"x": "first"})

    def test_cli_does_not_log_values(self):
        result = subprocess.run([sys.executable, seed.ROOT / "scripts/dev_env.py", "seed"],
                                env=dict(os.environ, **dict(self.values, SF_DB_HOST="db.invalid")),
                                text=True, capture_output=True)
        self.assertEqual(result.returncode, 1)
        self.assertNotIn("placeholder", result.stdout + result.stderr)
        self.assertNotIn("db.invalid", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
