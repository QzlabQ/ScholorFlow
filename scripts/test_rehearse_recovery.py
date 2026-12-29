"""Issue #113 恢复演练的证据门槛与真实数据库回归。"""

import os
import unittest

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

    @unittest.skipUnless(os.getenv("SF_ISSUE113_REAL_DB") == "yes", "需显式启用一次性 Docker 数据库")
    def test_real_postgres_backup_restore(self):
        report = rehearse_recovery.run()
        self.assertTrue(all(item["passed"] for item in report["checks"]))
        self.assertEqual([step["public_count"] for step in report["steps"]], [2, 1, 2, 1])
        self.assertEqual(len(report["migrations"]), 9)


if __name__ == "__main__":
    unittest.main()
