"""Issue #113 恢复演练的证据门槛与真实数据库回归。"""

import os
import unittest
from unittest.mock import patch

from scripts import rehearse_recovery


class RecoveryRehearsalTests(unittest.TestCase):
    def test_missing_post_backup_evidence_blocks_public_recovery(self):
        for withdrawal, enabled in (("0", "f"), ("1", "t"), ("0", "t")):
            with self.subTest(withdrawal=withdrawal, enabled=enabled):
                with self.assertRaisesRegex(rehearse_recovery.RehearsalError, "缺少可核实依据"):
                    rehearse_recovery.require_decision_evidence(withdrawal, enabled)

    def test_status_mismatch_is_rejected(self):
        observed = {
            "public_count": "1", "withdrawn_detail": "0", "withdrawn_portal": "0",
            "withdrawn_query_candidate": "1", "valid_sessions": "0", "enabled": "f",
        }
        with self.assertRaisesRegex(rehearse_recovery.RehearsalError, "withdrawn_query_candidate"):
            rehearse_recovery.expect_observed(observed, public_count="1", withdrawn="0", enabled="f")

    def test_title_match_without_site_visibility_cannot_pass(self):
        def request(node, method, path, body=None):
            if path.endswith("/_count"):
                return {"count": 1}
            filters = body["query"]["bool"]["filter"]
            self.assertIn({"term": {"visibility": "public"}}, filters)
            self.assertIn({"term": {"review_status": "reviewed"}}, filters)
            return {"timed_out": False, "_shards": {"failed": 0},
                    "hits": {"total": {"value": 0}, "hits": []}}

        with patch.object(rehearse_recovery, "request", side_effect=request):
            with self.assertRaisesRegex(rehearse_recovery.RehearsalError, "索引命中"):
                rehearse_recovery.check_hits("node", "index", {"retained"})

    def test_missing_candidate_fields_block_recovery(self):
        doc = {"achievement_id": "retained", "record_version": 1,
               "title_normalized": "保留样本", "quality_flags": []}
        for field in doc:
            hit = {"_id": "retained", "_source": {k: v for k, v in doc.items() if k != field}}
            response = {"timed_out": False, "_shards": {"failed": 0},
                        "hits": {"total": {"value": 1}, "hits": [hit]}}
            with self.subTest(field=field), patch.object(
                rehearse_recovery, "request", side_effect=[{"count": 1}, response]
            ):
                with self.assertRaisesRegex(rehearse_recovery.RehearsalError, "检索候选字段"):
                    rehearse_recovery.check_hits("node", "index", {"retained"})

    def test_wrong_document_with_same_hit_count_blocks_alias_switch(self):
        calls = []

        def request(node, method, path, body=None):
            calls.append(path)
            if path.endswith("/_count"):
                return {"count": 1}
            if path.endswith("/_search"):
                return {"timed_out": False, "_shards": {"failed": 0},
                        "hits": {"total": {"value": 1}, "hits": [{"_id": "withdrawn"}]}}
            return {}

        with patch.object(rehearse_recovery, "request", side_effect=request), \
                patch.object(rehearse_recovery, "sql", return_value='{"achievement_id":"withdrawn"}'):
            with self.assertRaisesRegex(rehearse_recovery.RehearsalError, "索引命中"):
                rehearse_recovery.rebuild("node", "pg", "test", {"retained"}, initial=False)
        self.assertNotIn("_aliases", calls)

    @unittest.skipUnless(os.getenv("SF_ISSUE113_REAL_DB") == "yes", "需显式启用一次性 Docker 数据库")
    def test_replay_wrong_action_with_unchanged_task_count(self):
        observe = rehearse_recovery.observed
        counts = []

        def corrupt_replay(container, database, ids):
            if database == "issue113_restored" and len(counts) == 3:
                changed = rehearse_recovery.sql(container, database, """
                    UPDATE scholar.index_task SET action='upsert'
                    WHERE action='remove' RETURNING 1;
                """)
                self.assertEqual(changed, "1")
            row = observe(container, database, ids)
            counts.append(row["index_tasks"])
            return row

        with patch.object(rehearse_recovery, "observed", side_effect=corrupt_replay):
            with self.assertRaisesRegex(rehearse_recovery.RehearsalError, "缺少可核实依据"):
                rehearse_recovery.run()
        self.assertEqual(counts, ["2", "3", "2", "3"])

    @unittest.skipUnless(os.getenv("SF_ISSUE113_REAL_DB") == "yes", "需显式启用一次性 Docker 数据库")
    def test_real_postgres_backup_restore(self):
        report = rehearse_recovery.run(search=os.getenv("SF_ISSUE113_REAL_SEARCH") == "yes")
        self.assertTrue(all(item["passed"] for item in report["checks"]))
        self.assertEqual([step["public_count"] for step in report["steps"]], [2, 1, 2, 1])
        self.assertEqual(len(report["migrations"]), 9)


if __name__ == "__main__":
    unittest.main()
