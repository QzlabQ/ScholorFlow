"""只为首次导入的公开快照建索引，后续业务修订交给正常的同步流程。"""

from collections import defaultdict
from collections.abc import Iterator
import json
from uuid import UUID, uuid4

from psycopg import Connection
from catalog import Row
from local_search import LocalSearch, SearchError


def documents(data: Row) -> Iterator[tuple[str, str, Row]]:
    """白名单仅从已核对摘要的模拟资料投影，不序列化证明、账号或原件。"""
    domains = {d["id"]: d["name"] for d in data["domains"]}
    orgs = {i["id"]: i["name"] for i in data["institutions"]}
    related = defaultdict(list)
    for work in data["achievements"]:
        topic = work["domain_assignment"]["domain_id"]
        detail = work["detail"]
        codes = [detail[key] for key in ("doi", "application_no", "approval_no", "award_no") if key in detail]
        codes.extend(item["publication_no"] for item in detail.get("documents", []))
        authors = work["contributions"]
        for key in [c["scholar_id"] for c in authors] + work["institution_ids"]:
            related[key].append(work)
        doc = {k: work[k] for k in ("title", "title_normalized", "year", "type", "institution_ids")}
        doc.update(authors=[c["raw_name"] for c in authors], author_ids=[c["scholar_id"] for c in authors],
                   identifiers=codes, domain_ids=[topic], domains=[domains[topic]], primary_domain_id=topic,
                   institutions=[orgs[i] for i in work["institution_ids"]])
        yield "achievement", work["id"], doc
    for kind in ("scholar", "institution"):
        for row in data[kind + "s"]:
            works = related[row["id"]]
            topics = sorted({w["domain_assignment"]["domain_id"] for w in works})
            doc = dict(name=row["name"], achievement_ids=sorted(w["id"] for w in works),
                       domain_ids=topics, domains=[domains[t] for t in topics],
                       year=max(w["year"] for w in works), identifiers=[])
            if kind == "institution":
                doc.update(institution_ids=[row["id"]], aliases=[])
            else:
                ids = [a["institution_id"] for a in row["affiliations"]]
                doc.update(institution_ids=ids, institutions=[orgs[i] for i in ids])
            yield kind, row["id"], doc


def publish(node: LocalSearch, group: list[tuple[str, str, Row]]) -> None:
    lines = []
    for kind, key, doc in group:
        lines.append(json.dumps({"create": {"_index": "sf-" + kind, "_id": key}}))
        lines.append(json.dumps(doc, ensure_ascii=False))
    result = node.request("POST", "/_bulk?require_alias=true", ("\n".join(lines) + "\n").encode())
    conflicts = []
    for (kind, key, doc), item in zip(group, result["items"], strict=True):
        ack = item["create"]
        if ack["_id"] != key or ack["_index"] != f"sf-{kind}-v1":
            raise SearchError("unexpected destination")
        if ack["status"] == 409:
            conflicts.append((kind, key, doc))
        elif ack["status"] != 201 or ack["_shards"]["failed"] or not ack["_shards"]["successful"]:
            raise SearchError("create failed")
    if conflicts:
        # 超时可能实际写入成功。只接受内容完全相同的文档，不覆盖人工修改或更新版本。
        refs = [{"_index": "sf-" + kind, "_id": key} for kind, key, _ in conflicts]
        existing = node.request("POST", "/_mget", {"docs": refs})["docs"]
        for (_, key, expected), actual in zip(conflicts, existing, strict=True):
            if actual["_id"] != key or actual.get("_source") != expected:
                raise SearchError("document changed")


def original_epoch(db: Connection, request: UUID) -> bool:
    return db.execute("""
        SELECT 1 FROM audit_log l JOIN cache_epoch e ON e.namespace='public'
        WHERE l.object_type='dataset' AND l.request_id=%s AND e.version=(l.after_ref->>'epoch')::bigint
    """, (request,)).fetchone() is not None


def unchanged(db: Connection, request: UUID) -> None:
    if not original_epoch(db, request):
        raise SearchError("public data changed during initial sync")


class IndexNotReady(SearchError):
    """样本尚未完成同步，须交由正常同步流程处理。"""


def verify_public(node: LocalSearch, kind: str, expected: dict[str, int]) -> None:
    # 使用与公开检索一致的条件。按实际编号逐项比对版本，避免总数相同却含旧版。
    keys = sorted(expected)
    for start in range(0, len(keys), 500):
        batch = keys[start:start + 500]
        result = node.request("POST", f"/sf-{kind}/_search", {
            "size": len(batch), "track_total_hits": True, "_source": ["record_version", kind + "_id"],
            "query": {"bool": {"filter": [
                {"ids": {"values": batch}},
                {"term": {"visibility": "public"}},
                {"term": {"review_status": "reviewed"}},
            ]}},
        })
        if result["timed_out"] or result["_shards"]["failed"]:
            raise SearchError("incomplete search")
        hits = result["hits"]["hits"]
        actual = {hit["_id"]: hit["_source"]["record_version"] for hit in hits}
        if (actual != {key: expected[key] for key in batch}
                or any(hit["_source"].get(kind + "_id") != hit["_id"] for hit in hits)):
            raise IndexNotReady("incomplete or stale public documents")


def verify_counts(db: Connection, node: LocalSearch, data: Row) -> None:
    # 只核对样本编号。公开范围改变后以当前数据库为准，不能用旧回执确认新索引。
    epoch = "SELECT version FROM cache_epoch WHERE namespace='public'"
    version = db.execute(epoch).fetchone()[0]
    refresh = node.request("POST", "/sf-achievement,sf-scholar,sf-institution/_refresh")
    if refresh["_shards"]["failed"]:
        raise SearchError("refresh failed")
    queries = {
        "achievement": "SELECT id::text,record_version FROM public_work WHERE id=ANY(%s::uuid[])",
        "scholar": """
            SELECT id::text,s.version FROM scholar s WHERE s.is_public AND id=ANY(%s::uuid[])
            AND EXISTS (SELECT FROM profile_source p WHERE p.scholar_id=s.id AND p.display_allowed)
        """,
        "institution": """
            SELECT id::text,i.version FROM institution i WHERE i.is_public AND id=ANY(%s::uuid[])
            AND EXISTS (SELECT FROM profile_source p WHERE p.institution_id=i.id AND p.display_allowed)
        """,
    }
    for kind, statement in queries.items():
        keys = [row["id"] for row in data[kind + "s"]]
        if db.execute("""
            SELECT 1 FROM update_record u JOIN index_task t ON t.update_id=u.id
            WHERE u.entity_type=%s AND u.entity_id=ANY(%s::uuid[])
              AND t.state NOT IN ('done','obsolete') LIMIT 1
        """, (kind, keys)).fetchone():
            raise IndexNotReady("unfinished index task")
        public = dict(db.execute(statement, (keys,)))
        verify_public(node, kind, public)
        # 已撤回的样本不应残留，即使文档已不满足公开查询条件。
        removed = sorted(set(keys) - public.keys())
        if removed:
            result = node.request("POST", f"/sf-{kind}/_count", {"query": {"ids": {"values": removed}}})
            if result["_shards"]["failed"] or result["count"]:
                raise IndexNotReady("withdrawn documents remain")
    if db.execute(epoch).fetchone()[0] != version:
        raise SearchError("public data changed during verification")


def synchronize(db: Connection, node: LocalSearch, request: UUID, data: Row) -> None:
    pending = db.execute("""
        SELECT u.id, u.entity_type, u.entity_id::text, t.state, u.to_version,
               coalesce(w.updated_at,u.changed_at), r.id::text,d.source_name,r.source_url,r.collected_at
        FROM update_record u JOIN index_task t ON t.update_id=u.id JOIN audit_log l ON l.id=u.audit_id
        LEFT JOIN public_work w ON u.entity_type='achievement' AND w.id=u.entity_id AND w.record_version=1
        LEFT JOIN achievement a ON a.id=w.id
        LEFT JOIN LATERAL (
            SELECT ps.record_id FROM profile_source ps JOIN source_record sr ON sr.id=ps.record_id
            WHERE ps.display_allowed AND (ps.scholar_id=u.entity_id OR ps.institution_id=u.entity_id)
            ORDER BY sr.collected_at DESC,sr.id LIMIT 1
        ) p ON u.entity_type<>'achievement'
        JOIN source_record r ON r.id=coalesce(a.primary_source_id,p.record_id)
        JOIN data_source d ON d.id=r.source_id
        WHERE l.request_id=%s AND t.state NOT IN ('done','obsolete')
    """, (request,)).fetchall()
    remaining = db.execute("""
        SELECT count(*) FROM index_task t JOIN update_record u ON t.update_id=u.id
        JOIN audit_log l ON l.id=u.audit_id WHERE l.request_id=%s AND t.state NOT IN ('done','obsolete')
    """, (request,)).fetchone()[0]
    if len(pending) != remaining:
        raise SearchError("missing public source")
    if not pending:
        verify_counts(db, node, data)
        return
    unchanged(db, request)
    sources = {s["id"]: s["source_name"] for s in data["sources"]}
    allowed = {r["id"]: (sources[r["source_id"]], r["source_url"])
               for work in data["achievements"] for r in work["sources"]}
    tasks = {}
    for uid, kind, key, state, version, updated, record, name, url, collected in pending:
        if allowed.get(record) != (name, url):
            raise SearchError("source no longer matches the validated fixture")
        if state not in ("pending", "failed", "running") or version != 1:
            raise SearchError("unexpected task")
        fields = dict(visibility="public", review_status="reviewed", record_version=1, quality_flags=[],
                      source_name=name, source_url=url, updated_at=updated.isoformat(),
                      collected_at=collected.isoformat())
        tasks[kind, key] = (uid, fields)
    queue = [(kind, key, {kind + "_id": key, **doc, **tasks[kind, key][1]})
             for kind, key, doc in documents(data) if (kind, key) in tasks]
    if len(queue) != remaining:
        raise SearchError("unexpected task count")
    for start in range(0, len(queue), 100):
        group = queue[start:start + 100]
        ids = [tasks[kind, key][0] for kind, key, _ in group]
        unchanged(db, request)
        lease = uuid4()
        with db.transaction():
            changed = db.execute("""
                UPDATE index_task SET state='running',attempts=attempts+1,lease_id=%s,
                    lease_until=clock_timestamp()+interval '90 seconds'
                WHERE update_id=ANY(%s) AND (state IN ('pending','failed')
                    OR (state='running' AND lease_until<=clock_timestamp()))
            """, (lease, ids)).rowcount
            if changed != len(ids):
                raise SearchError("tasks already claimed")
        try:
            publish(node, group)
            unchanged(db, request)
        except (SearchError, KeyError, TypeError, ValueError) as exc:
            db.execute("""
                UPDATE index_task SET state='failed',lease_id=NULL,lease_until=NULL,last_error='INDEX_SYNC_FAILED'
                WHERE update_id=ANY(%s) AND lease_id=%s
            """, (ids, lease))
            raise SearchError("seed sync failed") from exc
        changed = db.execute("""
            UPDATE index_task SET state='done',lease_id=NULL,lease_until=NULL,last_error=NULL
            WHERE update_id=ANY(%s) AND lease_id=%s AND lease_until>clock_timestamp()
        """, (ids, lease)).rowcount
        if changed != len(ids):
            raise SearchError("lease expired")
    verify_counts(db, node, data)
