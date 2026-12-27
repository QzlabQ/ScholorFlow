"""Prepare local search indices without rebuilding or switching existing indices."""

from __future__ import annotations

import json
import re
from http.client import HTTPConnection, HTTPException
from pathlib import Path
from urllib.parse import urlsplit

MAPPINGS = Path(__file__).resolve().parents[1] / "docs/构件设计/数据库设计/css"
KINDS = ("achievement", "scholar", "institution")


class SearchError(RuntimeError):
    pass


class LocalSearch:
    def __init__(self, url: str, *, test: bool = False):
        try:
            address = urlsplit(url)
            port = address.port
        except ValueError:
            raise SearchError("Invalid SF_SEARCH_URL") from None
        if (address.scheme != "http" or address.hostname not in ("localhost", "127.0.0.1")
                or not port or address.username is not None or address.path not in ("", "/")
                or address.query or address.fragment):
            raise SearchError("SF_SEARCH_URL must refer to a local HTTP node")
        self.port = port
        self.cluster = "scholarflow-test" if test else "scholarflow-local"

    def request(self, method: str, path: str, body: dict | bytes | None = None) -> dict:
        connection = HTTPConnection("127.0.0.1", self.port, timeout=15)
        try:
            if isinstance(body, bytes):
                payload, media_type = body, "application/x-ndjson"
            else:
                payload = json.dumps(body).encode() if body is not None else None
                media_type = "application/json"
            connection.request(method, path, payload, {"Content-Type": media_type})
            response = connection.getresponse()
            if not 200 <= response.status < 300:
                raise SearchError(f"{method} {path} returned HTTP {response.status}")
            data = json.loads(response.read())
            if not isinstance(data, dict):
                raise SearchError("Expected an Elasticsearch object")
            return data
        except (HTTPException, OSError, ValueError) as error:
            raise SearchError(f"Local Elasticsearch request failed: {method} {path}") from error
        finally:
            connection.close()

    def check_ready(self, name: str) -> None:
        # 已关闭的索引仍保留映射，必须单独核对开启状态和实际可用的主分片。
        state = self.request(
            "GET", f"/_cluster/state/metadata/{name}?expand_wildcards=all&filter_path=metadata.indices.*.state"
        )
        metadata = state.get("metadata", {}).get("indices", {}).get(name, {})
        if metadata.get("state") != "open":
            raise SearchError(f"Index is not open: {name}")
        health = self.request("GET", f"/_cluster/health/{name}?level=indices")
        index = health.get("indices", {}).get(name, {})
        if (health.get("timed_out") or index.get("status") not in ("green", "yellow")
                or index.get("active_primary_shards") != 1):
            raise SearchError(f"Primary shard unavailable for {name}")

    def prepare(self) -> None:
        info = self.request("GET", "/")
        if info.get("cluster_name") != self.cluster or info.get("version", {}).get("number") != "7.10.2":
            raise SearchError(f"Expected {self.cluster} on Elasticsearch 7.10.2")

        # Check all existing indices and alias targets before making any change.
        existing = self.request("GET", "/sf-*?expand_wildcards=all&allow_no_indices=true")
        aliases = self.request("GET", "/_alias?expand_wildcards=all")
        missing = {}
        actions = []
        for kind in KINDS:
            alias = f"sf-{kind}"
            name = f"{alias}-v1"
            try:
                spec = json.loads((MAPPINGS / f"{kind}.json").read_text(encoding="utf-8"))
            except (OSError, ValueError) as error:
                raise SearchError(f"Unable to read mapping for {kind}") from error
            targets = {index: data["aliases"][alias] for index, data in aliases.items()
                       if alias in data["aliases"]}
            # 重建后沿用已切换的物理索引。仍有旧版本时不能按名称猜测当前版本。
            if alias in existing or len(targets) > 1:
                raise SearchError(f"Unexpected alias configuration for {alias}")
            if targets:
                name, options = next(iter(targets.items()))
                if options != {} or name not in existing or not re.fullmatch(rf"{alias}-v[1-9][0-9]*", name):
                    raise SearchError(f"Unexpected alias configuration for {alias}")
            if not targets and any(k != name and k.startswith(alias + "-v") for k in existing):
                raise SearchError(f"Manual review required for {alias}: check index versions")
            if name not in existing:
                missing[name] = spec
            else:
                check_mapping(name, existing[name], spec)
                self.check_ready(name)
            if not targets:
                actions.append({"add": {"index": name, "alias": alias}})

        for name, spec in missing.items():
            if not self.request("PUT", f"/{name}", spec).get("acknowledged"):
                raise SearchError(f"Creation of {name} not acknowledged")
            check_mapping(name, self.request("GET", f"/{name}")[name], spec)
            self.check_ready(name)
        if actions and not self.request("POST", "/_aliases", {"actions": actions}).get("acknowledged"):
            raise SearchError("Alias update not acknowledged")


def check_mapping(name: str, index: dict, spec: dict) -> None:
    settings = index["settings"]["index"]
    if any(settings.get(key) != str(value) for key, value in spec["settings"].items()):
        raise SearchError(f"Shard settings differ for {name}")
    # Elasticsearch omits search_analyzer when it equals the field's analyzer.
    actual = index["mappings"]
    for key, field in spec["mappings"]["properties"].items():
        stored = actual.get("properties", {}).get(key, {})
        if "search_analyzer" not in stored and field.get("analyzer") == field.get("search_analyzer"):
            field.pop("search_analyzer", None)
    if actual != spec["mappings"]:
        raise SearchError(f"Mapping differs for {name}")
