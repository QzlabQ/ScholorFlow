"""QA-05 离线重建、T-01 重读及 T-02 目录比对。"""

import unittest

from source_replay import MOCK, compare, ingest, read, report, simulated_page


class SourceReplayTest(unittest.TestCase):
    def test_distinguishes_public_and_simulated_candidates(self):
        result = report()
        self.assertEqual(result["live_requests"], 0)
        public = result["approved_extracts"]
        self.assertEqual(public["doi"], "10.1145/3442188.3445922")
        self.assertEqual(public["D03"][1], [2021, 3])
        self.assertNotEqual(public["D01"][1], public["D03"][0])
        sample = result["模拟D01"]
        self.assertEqual(sample["candidate"]["doi"], "10.1000/sf-sim-01")
        self.assertEqual(sample["rows"], 100)
        self.assertEqual(sample["unique"], 99)
        self.assertEqual(sample["first"]["duplicate"], 1)
        self.assertEqual(sample["replay"], {"new": 0, "duplicate": 100, "revision": 0})
        self.assertEqual(sample["sha256"],
                         "b439780e7cfaec787411efcea9d3ca086a2376d4e7efef7c93a70757ead5b1a2")

    def test_simulation_covers_missing_identifiers_and_joint_work(self):
        rows = simulated_page()
        self.assertEqual({w["publication_year"] for w in rows}, set(range(2020, 2027)))
        self.assertTrue(all(w["id"].startswith("https://data.invalid/") for w in rows))
        self.assertEqual(len(rows[0]["authorships"]), 2)
        self.assertEqual(len(rows[0]["authorships"][0]["institutions"]), 2)
        self.assertIsNone(rows[1]["doi"])
        self.assertIsNone(rows[1]["authorships"][0]["author"]["id"])

    def test_key_order_is_ignored_but_author_order_requires_review(self):
        original = simulated_page()[0]
        known = {}
        ingest([original], known)
        reordered = dict(reversed(list(original.items())))
        changed = dict(original, authorships=original["authorships"][::-1])
        self.assertEqual(ingest([reordered, changed, original], known),
                         {"new": 0, "duplicate": 2, "revision": 1})

    def test_mismatched_catalog_is_not_a_candidate(self):
        work = simulated_page()[0]
        registration = read(MOCK / "D03.json")["message"]
        for change in ({"doi": "10.1000/other"}, {"publication_year": 2020}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                compare({**work, **change}, MOCK / "D02.csv", registration)
