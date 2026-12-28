"""DEV-06, MOD-03 (T-07, T-08, T-29): local index and alias checks."""

import json
import subprocess
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from local_search import KINDS, MAPPINGS, LocalSearch, SearchError


class LocalSearchTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Each run owns a disposable test node. Never use the developer's SF_SEARCH_URL.
        container = subprocess.check_output([
            "docker", "run", "--rm", "-d", "-p", "127.0.0.1::9200",
            "--tmpfs", "/usr/share/elasticsearch/data",
            "-e", "cluster.name=scholarflow-test", "-e", "discovery.type=single-node",
            "-e", "xpack.security.enabled=false", "-e", "ES_JAVA_OPTS=-Xms1g -Xmx1g",
            "docker.elastic.co/elasticsearch/elasticsearch:7.10.2",
        ], text=True, cwd=ROOT).strip()
        cls.addClassCleanup(subprocess.run, ["docker", "stop", "-t", "5", container], check=True)
        address = subprocess.check_output(["docker", "port", container, "9200/tcp"], text=True)
        cls.url = "http://" + address.strip()
        cls.node = LocalSearch(cls.url, test=True)
        subprocess.run([
            "docker", "exec", container, "curl", "-fsS", "--retry", "40",
            "--retry-connrefused", "--retry-delay", "1", "--max-time", "10",
            "http://127.0.0.1:9200/_cluster/health?wait_for_status=yellow",
        ], check=True, capture_output=True, timeout=75)

    def setUp(self):
        # 只清理本测试类随机端口容器中由测试创建的索引。
        for name in self.node.request("GET", "/sf-*?expand_wildcards=all"):
            self.node.request("DELETE", f"/{name}")

    def assert_stops_before_writing(self, message):
        with patch.object(self.node, "request", wraps=self.node.request) as calls:
            with self.assertRaisesRegex(SearchError, message):
                self.node.prepare()
            self.assertTrue(all(call.args[0] == "GET" for call in calls.call_args_list))

    def test_closed_index_is_not_ready(self):
        self.node.prepare()
        self.node.request("POST", "/sf-scholar-v1/_close")
        self.assert_stops_before_writing("sf-scholar-v1")

    def test_unassigned_primary_prevents_alias_creation(self):
        spec = json.loads((MAPPINGS / "institution.json").read_text(encoding="utf-8"))
        spec["settings"]["index.routing.allocation.require._name"] = "absent-node"
        self.node.request("PUT", "/sf-institution-v1?wait_for_active_shards=0", spec)
        health = self.node.request("GET", "/_cluster/health/sf-institution-v1")
        self.assertEqual(health["active_primary_shards"], 0)
        self.assert_stops_before_writing("sf-institution-v1")

    def test_missing_alias_with_two_versions_needs_review(self):
        self.node.prepare()
        spec = json.loads((MAPPINGS / "achievement.json").read_text(encoding="utf-8"))
        self.node.request("PUT", "/sf-achievement-v2", spec)
        self.node.prepare()
        self.node.request("DELETE", "/sf-achievement-v1/_alias/sf-achievement")
        self.assert_stops_before_writing("review.*sf-achievement")

    def test_restart_keeps_rebuilt_aliases_and_checks_the_active_mapping(self):
        self.node.prepare()
        actions = []
        for kind in KINDS:
            alias = f"sf-{kind}"
            name = f"{alias}-v1780000000000"
            spec = json.loads((MAPPINGS / f"{kind}.json").read_text(encoding="utf-8"))
            self.node.request("PUT", f"/{name}", spec)
            actions.extend([
                {"remove": {"index": alias + "-v1", "alias": alias}},
                {"add": {"index": name, "alias": alias}},
            ])
        self.node.request("POST", "/_aliases", {"actions": actions})
        with patch.object(self.node, "request", wraps=self.node.request) as calls:
            self.node.prepare()
            self.assertTrue(all(call.args[0] == "GET" for call in calls.call_args_list))
        self.node.request("PUT", "/sf-institution-v1780000000000/_mapping",
                          {"properties": {"extra": {"type": "keyword"}}})
        self.assert_stops_before_writing("Mapping.*sf-institution-v1780000000000")

    def test_aliases_queries_and_restart(self):
        node = self.node
        node.prepare()
        # 以编号逆序写入同分记录，夹入一条不可见记录。
        records = [(3, "public"), (2, "private"), (1, "public")]
        for kind in KINDS:
            alias = f"sf-{kind}"
            index = alias + "-v1"
            self.assertEqual(list(node.request("GET", f"/{alias}")), [index])
            data = {
                "review_status": "reviewed", "visibility": "public", "record_version": 1,
                "year": 2025, "institution_ids": ["i"], "domain_ids": ["a", "b"],
            }
            field = "name"
            if kind == "achievement":
                field = "title"
                data.update(type="paper", identifiers=["10.1234/alpha"])
            data[field] = "学术成果检索研究"
            for number, visibility in records:
                identifier = f"00000000-0000-4000-8000-{number:012d}"
                data[kind + "_id"] = identifier
                data["visibility"] = visibility
                node.request("PUT", f"/{alias}/_doc/{identifier}?refresh=true", data)
            tokens = node.request("POST", f"/{alias}/_analyze", {"field": field, "text": "学术成果"})
            self.assertEqual([t["token"] for t in tokens["tokens"]], ["学术", "术成", "成果"])
            file = "search-example" if kind == "achievement" else kind + "-query"
            query = json.loads((MAPPINGS / f"{file}.json").read_text(encoding="utf-8"))
            result = node.request("POST", f"/{alias}/_search", query)
            first, second = result["hits"]["hits"]
            self.assertEqual(first["_score"], second["_score"])
            self.assertEqual(first["_id"], "00000000-0000-4000-8000-000000000001")
            self.assertEqual(second["_id"], "00000000-0000-4000-8000-000000000003")
            if kind == "achievement":
                buckets = result["aggregations"]["by_domain"]["buckets"]
                self.assertEqual({b["key"]: b["doc_count"] for b in buckets}, {"a": 2, "b": 2})
                query["query"]["bool"]["should"][0]["multi_match"]["query"] = "unmatched"
                self.assertEqual(node.request("POST", f"/{alias}/_search", query)["hits"]["total"]["value"], 2)

        before = node.request("GET", "/sf-*")
        with patch.object(node, "request", wraps=node.request) as requests:
            node.prepare()
            self.assertTrue(all(call.args[0] == "GET" for call in requests.call_args_list))
        self.assertEqual(node.request("GET", "/sf-*"), before)
        for kind in KINDS:
            self.assertEqual(node.request("GET", f"/sf-{kind}/_count")["count"], len(records))

        # A missing alias can be restored without reindexing documents.
        node.request("DELETE", "/sf-scholar-v1/_alias/sf-scholar")
        node.prepare()
        self.assertEqual(node.request("GET", "/sf-scholar/_count")["count"], len(records))

        # Never switch an existing alias or silently repair an incompatible mapping.
        node.request("PUT", "/sf-institution-v1/_alias/sf-scholar")
        with self.assertRaisesRegex(SearchError, "alias"):
            node.prepare()
        self.assertEqual(len(node.request("GET", "/sf-scholar")), 2)
        node.request("DELETE", "/sf-institution-v1/_alias/sf-scholar")
        node.request("PUT", "/sf-scholar-v1/_mapping", {"properties": {"extra": {"type": "keyword"}}})
        with self.assertRaisesRegex(SearchError, "Mapping"):
            node.prepare()
        self.assertEqual(node.request("GET", "/sf-scholar/_count")["count"], len(records))

    def test_rejects_nonlocal_url_and_wrong_cluster(self):
        with self.assertRaises(SearchError):
            LocalSearch("https://example.org:9200")
        with self.assertRaisesRegex(SearchError, "scholarflow-local"):
            LocalSearch(self.url).prepare()


if __name__ == "__main__":
    unittest.main()
