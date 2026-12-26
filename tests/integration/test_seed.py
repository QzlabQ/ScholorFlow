"""DATA-06、T-03、T-15、T-21。只连接本次创建的两个临时容器。"""

import io
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import psycopg
from argon2 import PasswordHasher
from psycopg import sql

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts/data"))
import seed
import seed_index
from dev_env import parse_env_text
from local_search import LocalSearch, SearchError
from migrate import connection_env, flyway


def docker(*args, **options):
    return subprocess.check_output(["docker", *args], text=True, **options).strip()


class SeedTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        password = secrets.token_hex(24)
        pg = docker("run", "--rm", "-d", "-p", "127.0.0.1::5432", "--tmpfs",
                    "/var/lib/postgresql/data", "-e", "POSTGRES_PASSWORD", "postgres:16.16",
                    env=dict(os.environ, POSTGRES_PASSWORD=password))
        cls.addClassCleanup(docker, "stop", "-t", "5", pg)
        es = docker("run", "--rm", "-d", "-p", "127.0.0.1::9200", "--tmpfs",
                    "/usr/share/elasticsearch/data", "-e", "cluster.name=scholarflow-test",
                    "-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                    "-e", "ES_JAVA_OPTS=-Xms1g -Xmx1g", "docker.elastic.co/elasticsearch/elasticsearch:7.10.2")
        cls.addClassCleanup(docker, "stop", "-t", "5", es)
        cls.node = LocalSearch("http://" + docker("port", es, "9200/tcp"), test=True)
        cls.values = parse_env_text((ROOT / ".env.example").read_text(encoding="utf-8"))
        cls.values.update(SF_DB_PORT=docker("port", pg, "5432/tcp").split(":")[-1],
                          SF_SEARCH_URL=f"http://127.0.0.1:{cls.node.port}",
                          SF_DB_MIGRATION_PASSWORD=secrets.token_hex(24))
        for i in range(40):
            try:
                cls.admin = psycopg.connect(host="127.0.0.1", hostaddr="127.0.0.1", user="postgres",
                                             port=cls.values["SF_DB_PORT"], dbname="postgres",
                                             password=password, autocommit=True)
                break
            except psycopg.OperationalError:
                if i == 39:
                    raise
                time.sleep(1)
        cls.addClassCleanup(cls.admin.close)
        cls.admin.execute(sql.SQL("CREATE ROLE sf_migration LOGIN PASSWORD {}").format(
            sql.Literal(cls.values["SF_DB_MIGRATION_PASSWORD"])))
        cls.admin.execute("CREATE DATABASE seed_template OWNER sf_migration")
        flyway(connection_env(dict(cls.values, SF_DB_NAME="seed_template")))
        docker("exec", es, "curl", "-fsS", "--retry", "40", "--retry-connrefused",
               "--retry-delay", "1", "http://127.0.0.1:9200/_cluster/health?wait_for_status=yellow",
               stderr=subprocess.DEVNULL, timeout=75)

    def setUp(self):
        self.admin.execute("CREATE DATABASE scholarflow TEMPLATE seed_template OWNER sf_migration")
        self.addCleanup(self.admin.execute, "DROP DATABASE scholarflow")
        self.db = psycopg.connect(host="127.0.0.1", hostaddr="127.0.0.1", port=self.values["SF_DB_PORT"],
                                  user="sf_migration", password=self.values["SF_DB_MIGRATION_PASSWORD"],
                                  dbname="scholarflow", options="-c search_path=scholar,pg_catalog",
                                  autocommit=True)
        self.addCleanup(self.db.close)
        for name in self.node.request("GET", "/sf-*?expand_wildcards=all"):
            self.node.request("DELETE", "/" + name)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.home = Path(directory.name).resolve()
        self.root = self.home / "repo"
        self.root.mkdir()
        local_node = patch.object(seed, "LocalSearch", return_value=self.node)
        local_node.start()
        self.addCleanup(local_node.stop)

    def load(self, name="minimal"):
        seed.run(name, self.values, self.root, self.home)

    def scalar(self, query):
        return self.db.execute(query).fetchone()[0]

    def check_counts(self, works, scholars, orgs, notifications):
        for kind, size in (("achievement", works), ("scholar", scholars), ("institution", orgs)):
            self.assertEqual(self.node.request("GET", f"/sf-{kind}/_count")["count"], size)
        self.assertEqual(self.scalar("SELECT count(*) FROM public_work"), works)
        self.assertEqual(self.scalar("SELECT count(*) FROM processing_entry"), works + 1)
        self.assertEqual(self.scalar("SELECT count(*) FROM notification_event"), notifications)
        self.assertEqual(self.scalar("SELECT count(*) FROM index_task WHERE state='done'"), works + scholars + orgs)

    def test_accounts_and_replay(self):
        self.load()
        self.check_counts(30, 12, 4, 6)
        path, = self.home.glob(".scholarflow-local-*/accounts.json")
        if os.name != "nt":
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        original = path.read_bytes()
        passwords = json.loads(original)
        self.assertEqual(len(set(passwords.values())), 10)
        for login, enabled, encoded in self.db.execute("""
            SELECT login_name,enabled,password_hash FROM user_account u JOIN account_credential c ON u.id=c.account_id
        """):
            self.assertEqual(enabled, login != "disabled01")
            self.assertGreaterEqual(len(passwords[login]), 16)
            self.assertTrue(PasswordHasher().verify(encoded, passwords[login]))
        self.assertEqual(self.db.execute("""
            SELECT login_name,state,c.version FROM user_account u LEFT JOIN claim_application c ON u.id=c.applicant_id
            WHERE login_name LIKE 'researcher%' ORDER BY login_name
        """).fetchall(), [(f"researcher0{i}", state, version) for i, (state, version) in enumerate(
            [("approved", 5), (None, None), ("reviewing", 4), ("rejected", 5), ("approved", 5)], 1)])
        self.assertEqual(self.scalar("""
            SELECT count(*) FROM (SELECT i.id FROM public_portal_item i
            JOIN scholar_portal p ON i.portal_id=p.id WHERE owner_id IS NOT NULL
            GROUP BY i.id HAVING count(*)=2) pair
        """), 1)
        self.db.execute("UPDATE user_account SET display_name='edited' WHERE login_name='admin'")
        self.db.execute("UPDATE portal_item SET visibility='private'")
        self.load()
        self.assertEqual(self.scalar("SELECT count(*) FROM public_portal_item"), 0)
        self.assertEqual(self.scalar("SELECT count(*) FROM user_account WHERE display_name='edited'"), 1)
        self.assertTrue(path.read_bytes() == original)
        self.check_counts(30, 12, 4, 6)

    def test_conflict_and_rollback(self):
        self.db.execute("INSERT INTO user_account(login_name,credential_ref) VALUES (' AdMin ','preserved')")
        with self.assertRaisesRegex(seed.SeedError, "冲突"):
            self.load()
        self.assertEqual(self.scalar("SELECT credential_ref FROM user_account"), "preserved")
        self.assertFalse(list(self.root.iterdir()))
        self.db.execute("DELETE FROM user_account")
        with patch.object(seed, "deliver", side_effect=OSError), self.assertRaises(OSError):
            self.load()
        for table in ("user_account", "public_work", "audit_log", "notification_event", "index_task"):
            self.assertEqual(self.scalar(f"SELECT count(*) FROM {table}"), 0)
        self.assertFalse(list(self.home.glob(".scholarflow-local-*")))
        self.load()

    def test_retry_after_lost_response(self):
        def lost(node, group):
            publish(node, group)
            raise SearchError("timeout")

        publish = seed_index.publish
        with patch.object(seed_index, "publish", lost), self.assertRaises(SearchError):
            self.load()
        self.assertEqual(self.scalar("SELECT count(*) FROM index_task WHERE state='failed'"), 46)
        self.load()
        self.check_counts(30, 12, 4, 6)
        self.assertEqual(len(list(self.home.glob(".scholarflow-local-*"))), 1)

    def test_changed_source_is_not_published_on_retry(self):
        with patch.object(seed_index, "publish", side_effect=SearchError), self.assertRaises(SearchError):
            self.load()
        self.db.execute("UPDATE source_record SET source_url='https://changed.invalid/'")
        with self.assertRaises(SearchError):
            self.load()
        self.assertEqual(self.node.request("GET", "/sf-achievement/_count")["count"], 0)

    def test_withdrawal_during_retry(self):
        with patch.object(seed_index, "publish", side_effect=SearchError), self.assertRaises(SearchError):
            self.load()
        self.withdraw()
        with self.assertRaises(SearchError):
            self.load()
        self.assertEqual(self.scalar("SELECT count(*) FROM public_work"), 29)
        self.assertEqual(self.node.request("GET", "/sf-achievement/_count")["count"], 0)

    def withdraw(self):
        with self.db.transaction():
            self.db.execute("SELECT set_config('sf.request_id',gen_random_uuid()::text,true)")
            self.db.execute("SET LOCAL sf.system_actor='test'")
            self.db.execute("SET LOCAL sf.reason='withdrawal'")
            return self.scalar("""
                UPDATE achievement SET visibility='private',record_version=record_version+1
                WHERE id=(SELECT id FROM achievement LIMIT 1) RETURNING id
            """)

    def test_replay_verifies_current_public_ids_after_withdrawal(self):
        self.load()
        withdrawn = self.withdraw()
        self.assertEqual(self.scalar("SELECT count(*) FROM public_work"), 29)
        with self.assertRaises(SearchError):
            self.load()
        self.node.request("DELETE", f"/sf-achievement/_doc/{withdrawn}")
        with self.assertRaisesRegex(seed_index.IndexNotReady, "unfinished"):
            self.load()
        self.complete_task(withdrawn)
        self.load()
        self.assertEqual(self.node.request("GET", "/sf-achievement/_count")["count"], 29)
        self.node.request("DELETE", "/sf-achievement-v1")
        with patch.object(seed, "load_config", return_value=self.values), patch.object(seed, "ROOT", self.root), \
                patch.object(Path, "home", return_value=self.home), patch.object(sys, "argv", ["seed.py", "minimal"]), \
                patch("sys.stdout", new_callable=io.StringIO) as output, patch("sys.stderr", new_callable=io.StringIO):
            self.assertEqual(seed.main(), 1)
            self.assertNotIn("索引准备完成", output.getvalue())
        self.assertEqual(self.node.request("GET", "/sf-achievement/_count")["count"], 0)

    def complete_task(self, key):
        self.assertEqual(self.db.execute("""
            UPDATE index_task t SET state='done',attempts=attempts+1
            FROM update_record u WHERE u.id=t.update_id AND u.entity_id=%s AND t.state='pending'
        """, (key,)).rowcount, 1)

    def test_public_search_filters_and_versions_are_checked_on_replay(self):
        self.load()
        for kind in ("achievement", "scholar", "institution"):
            key = self.scalar(f"SELECT id FROM {kind} LIMIT 1")
            path = f"/sf-{kind}/_update/{key}"
            for field, invalid, original in (("visibility", "private", "public"),
                                             ("review_status", "pending", "reviewed"),
                                             ("record_version", 2, 1)):
                with self.subTest(kind=kind, field=field):
                    self.node.request("POST", path, {"doc": {field: invalid}})
                    with self.assertRaises(seed_index.IndexNotReady):
                        self.load()
                    doc = self.node.request("GET", f"/sf-{kind}/_doc/{key}")["_source"]
                    self.assertEqual(doc[field], invalid)
                    self.node.request("POST", path, {"doc": {field: original}})
        self.load()

    def test_updated_work_needs_completed_task_and_matching_version(self):
        self.load()
        with self.db.transaction():
            self.db.execute("SELECT set_config('sf.request_id',gen_random_uuid()::text,true)")
            self.db.execute("SET LOCAL sf.system_actor='test'")
            self.db.execute("SET LOCAL sf.reason='title correction'")
            key = self.scalar("""
                UPDATE achievement SET title='改题',record_version=record_version+1
                WHERE id=(SELECT id FROM public_work LIMIT 1) RETURNING id
            """)
        with patch.object(seed, "load_config", return_value=self.values), patch.object(seed, "ROOT", self.root), \
                patch.object(Path, "home", return_value=self.home), patch.object(sys, "argv", ["seed.py", "minimal"]), \
                patch("sys.stdout", new_callable=io.StringIO) as output, patch("sys.stderr", new_callable=io.StringIO) as errors:
            self.assertEqual(seed.main(), 1)
            self.assertNotIn("索引准备完成", output.getvalue())
            self.assertIn("尚未同步完成", errors.getvalue())
        self.complete_task(key)
        with self.assertRaisesRegex(seed_index.IndexNotReady, "stale"):
            self.load()
        self.node.request("POST", f"/sf-achievement/_update/{key}", {"doc": {"record_version": 2, "title": "改题"}})
        self.load()
        self.assertEqual(self.scalar("SELECT count(*) FROM achievement WHERE title='改题' AND record_version=2"), 1)

    def test_claim_times_follow_database_clock_and_stay_stable_on_replay(self):
        self.load()
        query = """
            SELECT c.id, c.created_at, s.submitted_at, c.updated_at, a.created_at, n.created_at
            FROM claim_application c JOIN claim_submission s ON s.application_id=c.id
            JOIN audit_log a ON a.object_type='claim' AND a.object_id=c.id
            JOIN notification_event n ON n.audit_id=a.id AND n.target_id=c.id ORDER BY c.id
        """
        initial = self.db.execute(query).fetchall()
        self.assertEqual(len(initial), 4)
        now = self.scalar("SELECT clock_timestamp()")
        for _, created, submitted, updated, recorded, notified in initial:
            self.assertLess(created, submitted)
            self.assertLessEqual(submitted, updated)
            self.assertLessEqual(submitted, recorded)
            self.assertLessEqual(recorded, notified)
            self.assertLessEqual(notified, now)
        self.load()
        self.assertEqual(self.db.execute(query).fetchall(), initial)

    def test_profile_permission_changes_are_verified(self):
        self.load()
        for kind in ("scholar", "institution"):
            key = self.scalar(f"SELECT id FROM {kind} LIMIT 1")
            self.db.execute(f"UPDATE profile_source SET display_allowed=false WHERE {kind}_id=%s", (key,))
            with self.assertRaises(SearchError):
                self.load()
            self.node.request("DELETE", f"/sf-{kind}/_doc/{key}")
            self.load()

    def test_multiple_source_evidence_matches_initial_version_on_replay(self):
        self.load()
        query = """
            SELECT u.entity_id, s.record_id FROM update_record u JOIN update_source s ON u.id=s.update_id
            WHERE u.entity_type='achievement' AND u.to_version=1
        """
        expected = set(self.db.execute("SELECT achievement_id,record_id FROM achievement_source"))
        self.assertEqual(len(expected), 31)
        self.assertEqual(set(self.db.execute(query)), expected)
        # 模拟旧版仅写主要原件的导入记录。
        self.assertEqual(self.db.execute("""
            DELETE FROM update_source s USING update_record u, achievement a
            WHERE s.update_id=u.id AND u.entity_id=a.id AND s.record_id<>a.primary_source_id
        """).rowcount, 1)
        self.load()
        self.load()
        self.assertEqual(set(self.db.execute(query)), expected)
        self.check_counts(30, 12, 4, 6)

    def test_development(self):
        with patch.object(seed, "load_config", return_value=self.values), patch.object(seed, "ROOT", self.root), \
                patch.object(Path, "home", return_value=self.home), patch.object(sys, "argv", ["seed.py"]):
            self.assertEqual(seed.main(), 0)
        self.check_counts(500, 150, 20, 50)
        path, = self.home.glob(".scholarflow-local-*/accounts.json")
        self.assertEqual(len(json.loads(path.read_bytes())), 10)
        with self.assertRaisesRegex(seed.SeedError, "其他数据集"):
            self.load()

    def test_missing_index_is_not_reported_as_ready(self):
        self.load()
        self.node.request("DELETE", "/sf-scholar-v1")
        with self.assertRaises(SearchError):
            self.load()
        self.assertEqual(self.scalar("SELECT count(*) FROM user_account"), 10)

    def test_performance(self):
        self.load("performance")
        self.check_counts(10000, 1500, 100, 50)


if __name__ == "__main__":
    unittest.main()
