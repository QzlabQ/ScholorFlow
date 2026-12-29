"""QA-05 来源接入试读、重读核对与云端演示清单校验工具。"""

from __future__ import annotations

import argparse
import csv
from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import re
import sys
import time
from typing import Any
import urllib.error
import urllib.parse
import urllib.request


ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DEMO_DIR = ROOT / "tests/fixtures/demo"
DEFAULT_PUBLIC_SAMPLES = ROOT / "tests/fixtures/sources/public.json"
DEFAULT_DBLP_CSV = ROOT / "tests/fixtures/imports/approved/D02-dblp.csv"
DEFAULT_DBLP_MANIFEST = ROOT / "tests/fixtures/imports/approved/manifest.json"
DEFAULT_SIMULATED_MANIFEST = ROOT / "tests/fixtures/imports/simulated/manifest.json"
DEFAULT_PERFORMANCE_MANIFEST = ROOT / "tests/fixtures/performance/manifest.json"
SOURCE_DRAFTS_REL = "docs/开发约定/来源登记.json"
DEFAULT_SOURCE_DRAFTS = ROOT / SOURCE_DRAFTS_REL

OPENALEX_ENDPOINT = "https://api.openalex.org/works"
CROSSREF_ENDPOINT = "https://api.crossref.org/works"
USER_AGENT = "ScholarFlow/1.0 (https://github.com/QzlabQ/ScholorFlow; mailto:team@scholarflow.invalid)"
OPENALEX_SELECT = "id,doi,title,publication_year,publication_date,type,authorships,concepts"
MIN_INTERVAL_SECONDS = 1.05
TARGET_TRIAL_COUNT = 100
DEMO_COUNTS = dict(paper=10000, patent=500, project=500, award=200)

TRIAL_INSTITUTIONS: tuple[tuple[str, str, str], ...] = (
    ("I20231570", "Peking University", "CN"),
    ("I99065089", "Tsinghua University", "CN"),
    ("I76130692", "Zhejiang University", "CN"),
    ("I881766915", "Nanjing University", "CN"),
    ("I183067930", "Shanghai Jiao Tong University", "CN"),
    ("I63966007", "Massachusetts Institute of Technology", "US"),
    ("I97018004", "Stanford University", "US"),
    ("I74973139", "Carnegie Mellon University", "US"),
    ("I95457486", "University of California, Berkeley", "US"),
)

TRIAL_SUBFIELDS: tuple[tuple[str, str, str], ...] = (
    ("C154945302", "人工智能", "Artificial intelligence"),
    ("C115903868", "软件工程", "Software engineering"),
    ("C77088390", "数据库", "Database"),
    ("C31258907", "计算机网络", "Computer network"),
    ("C38652104", "计算机安全", "Computer security"),
    ("C107457646", "人机交互", "Human–computer interaction"),
)

FORBIDDEN_RAW_KEYS = frozenset({"abstract_inverted_index", "fulltext", "fulltext_origin"})
DOI_PREFIX = re.compile(r"^(?:doi:|https?://(?:dx\.)?doi\.org/)", re.I)
DOI_VALUE = re.compile(r"10\.[0-9]{4,9}/\S+")


def canonical_bytes(payload: object) -> bytes:
    """按采集约定生成键排序的紧凑 UTF-8 JSON 字节。"""
    return json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def canonical_digest(payload: object) -> str:
    """计算单条载荷的规范化 SHA-256 摘要。"""
    return sha256(canonical_bytes(payload)).hexdigest()


def file_sha256(path: Path) -> str:
    data = path.read_bytes()
    # 已检出的 Windows 工作目录可能还保留旧换行。登记表按 Git 中的 LF 计算，其余样本逐字节校验。
    if path.match(SOURCE_DRAFTS_REL):
        data = data.replace(b"\r\n", b"\n")
    return sha256(data).hexdigest()


def normalize_doi(value: object) -> str | None:
    if not isinstance(value, str):
        return None
    normalized = DOI_PREFIX.sub("", value.strip(), count=1).casefold()
    return normalized if DOI_VALUE.fullmatch(normalized) else None


def short_openalex_id(value: str) -> str:
    return value.rstrip("/").rsplit("/", 1)[-1]


def project_openalex_work(work: dict[str, Any]) -> dict[str, Any]:
    """保留 OpenAlexReader 与导入筛选所需属性，移除摘要、全文与冗余附属文本。"""
    authorships: list[dict[str, Any]] = []
    for entry in work.get("authorships") or []:
        if not isinstance(entry, dict):
            continue
        author = entry.get("author") or {}
        institutions = []
        for inst in entry.get("institutions") or []:
            if not isinstance(inst, dict):
                continue
            institutions.append(
                {
                    "id": inst.get("id"),
                    "display_name": inst.get("display_name"),
                    "country_code": inst.get("country_code"),
                }
            )
        authorships.append(
            {
                "author": {
                    "id": author.get("id"),
                    "display_name": author.get("display_name"),
                    "orcid": author.get("orcid"),
                },
                "institutions": institutions,
            }
        )

    concepts: list[dict[str, Any]] = []
    for concept in work.get("concepts") or []:
        if not isinstance(concept, dict):
            continue
        cid = short_openalex_id(str(concept.get("id") or ""))
        level = concept.get("level")
        score = concept.get("score")
        if (isinstance(level, int) and level <= 1) or cid in {c[0] for c in TRIAL_SUBFIELDS} or (
            isinstance(score, (int, float)) and score >= 0.2
        ):
            concepts.append(
                {
                    "id": concept.get("id"),
                    "display_name": concept.get("display_name"),
                    "level": level,
                    "score": score,
                }
            )

    return {
        "id": work.get("id"),
        "doi": work.get("doi"),
        "title": work.get("title"),
        "publication_year": work.get("publication_year"),
        "publication_date": work.get("publication_date"),
        "type": work.get("type"),
        "authorships": authorships,
        "concepts": concepts[:15],
    }


def is_reader_compatible(work: dict[str, Any]) -> bool:
    """检查记录是否满足 OpenAlexReader 的基本解析约定。"""
    wid = work.get("id")
    title = work.get("title")
    year = work.get("publication_year")
    if not isinstance(wid, str) or not wid.startswith("https://openalex.org/W"):
        return False
    if not isinstance(title, str) or not title.strip():
        return False
    if type(year) is not int or not 2020 <= year <= 2026:
        return False
    authorships = work.get("authorships")
    if not isinstance(authorships, list) or not authorships:
        return False
    for entry in authorships:
        author = entry.get("author") if isinstance(entry, dict) else None
        if not isinstance(author, dict) or not isinstance(author.get("display_name"), str) or not author["display_name"].strip():
            return False
    return isinstance(work.get("concepts"), list)


def summarize_trial_records(records: list[dict[str, Any]]) -> dict[str, Any]:
    """统计首批试读记录的覆盖特征与合规检查结果。"""
    seen_ids: set[str] = set()
    years: list[int] = []
    target_insts = {item[0] for item in TRIAL_INSTITUTIONS}
    target_subfields = {item[0] for item in TRIAL_SUBFIELDS}
    represented_insts: set[str] = set()
    represented_subfields: set[str] = set()
    multi_author = 0
    multi_institution = 0
    missing_doi = 0
    missing_orcid_records = 0
    reader_compatible = 0
    forbidden_hits = 0

    for work in records:
        wid = str(work.get("id") or "")
        if wid:
            seen_ids.add(wid)
        if FORBIDDEN_RAW_KEYS & work.keys():
            forbidden_hits += 1
        year = work.get("publication_year")
        if type(year) is int:
            years.append(year)
        if not normalize_doi(work.get("doi")):
            missing_doi += 1
        authorships = work.get("authorships") or []
        if len(authorships) >= 2:
            multi_author += 1
        work_insts: set[str] = set()
        has_missing_orcid = False
        for entry in authorships:
            author = entry.get("author") or {}
            if not author.get("orcid"):
                has_missing_orcid = True
            for inst in entry.get("institutions") or []:
                iid = inst.get("id")
                if isinstance(iid, str) and iid:
                    work_insts.add(iid)
                    short = short_openalex_id(iid)
                    if short in target_insts:
                        represented_insts.add(short)
        if has_missing_orcid:
            missing_orcid_records += 1
        if len(work_insts) >= 2:
            multi_institution += 1
        for concept in work.get("concepts") or []:
            cid = short_openalex_id(str(concept.get("id") or ""))
            if cid in target_subfields:
                represented_subfields.add(cid)
        if is_reader_compatible(work):
            reader_compatible += 1

    return {
        "record_count": len(records),
        "unique_ids": len(seen_ids),
        "year_min": min(years) if years else None,
        "year_max": max(years) if years else None,
        "multi_author_count": multi_author,
        "multi_institution_count": multi_institution,
        "missing_doi_count": missing_doi,
        "missing_orcid_record_count": missing_orcid_records,
        "reader_compatible_count": reader_compatible,
        "forbidden_key_hits": forbidden_hits,
        "represented_institutions": sorted(represented_insts),
        "represented_subfields": sorted(represented_subfields),
    }


def _http_get_json(url: str) -> tuple[dict[str, Any], dict[str, str]]:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(request, timeout=25) as response:
            headers = {key.lower(): value for key, value in response.headers.items()}
            payload = json.loads(response.read().decode("utf-8"))
            return payload, headers
    except urllib.error.HTTPError as error:
        if error.code == 429:
            retry_after = error.headers.get("Retry-After", "unknown")
            raise RuntimeError(f"上游触发限流 HTTP 429（Retry-After={retry_after}）") from error
        raise RuntimeError(f"HTTP 请求失败：{error.code} {url}") from error


def _openalex_query_url(filters: str, *, per_page: int, cursor: str = "*") -> str:
    params = {
        "filter": filters,
        "per-page": str(per_page),
        "cursor": cursor,
        "select": OPENALEX_SELECT,
    }
    return f"{OPENALEX_ENDPOINT}?{urllib.parse.urlencode(params)}"


def fetch_trial_100() -> tuple[list[dict[str, Any]], dict[str, dict[str, Any]], dict[str, Any]]:
    """按 6 个计算机研究方向与 9 所高校分批匿名试读 OpenAlex 首批 100 条记录。"""
    institution_filter = "|".join(item[0] for item in TRIAL_INSTITUTIONS)
    batches: list[dict[str, Any]] = []
    batch_results: list[list[dict[str, Any]]] = []
    last_remaining_usd: str | None = None

    for index, (concept_id, zh_name, en_name) in enumerate(TRIAL_SUBFIELDS):
        if index > 0:
            time.sleep(MIN_INTERVAL_SECONDS)
        filters = (
            f"concepts.id:{concept_id},"
            "from_publication_date:2020-01-01,"
            "to_publication_date:2026-12-31,"
            f"institutions.id:{institution_filter}"
        )
        url = _openalex_query_url(filters, per_page=25, cursor="*")
        payload, headers = _http_get_json(url)
        last_remaining_usd = headers.get("x-ratelimit-remaining-usd")
        results = payload.get("results") or []
        batches.append(
            {
                "kind": "subfield",
                "concept_id": concept_id,
                "name": zh_name,
                "english_name": en_name,
                "fetched_count": len(results),
                "total_hits": (payload.get("meta") or {}).get("count"),
            }
        )
        batch_results.append(results)

    # 补充高校维度的抽样，确保九所高校均在候选池中并产生跨批次重复命中。
    for inst_id, inst_name, country in TRIAL_INSTITUTIONS:
        time.sleep(MIN_INTERVAL_SECONDS)
        filters = (
            "concepts.id:C41008148,"
            "from_publication_date:2020-01-01,"
            "to_publication_date:2026-12-31,"
            f"institutions.id:{inst_id}"
        )
        url = _openalex_query_url(filters, per_page=10, cursor="*")
        payload, headers = _http_get_json(url)
        last_remaining_usd = headers.get("x-ratelimit-remaining-usd")
        results = payload.get("results") or []
        batches.append(
            {
                "kind": "institution",
                "institution_id": inst_id,
                "name": inst_name,
                "country_code": country,
                "fetched_count": len(results),
                "total_hits": (payload.get("meta") or {}).get("count"),
            }
        )
        batch_results.append(results)

    selected_raw: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    cross_batch_duplicates = 0
    cursor_index = 0
    while len(selected_raw) < TARGET_TRIAL_COUNT:
        progressed = False
        for results in batch_results:
            if cursor_index >= len(results):
                continue
            progressed = True
            work = results[cursor_index]
            wid = work.get("id")
            if not isinstance(wid, str) or not wid:
                continue
            if wid in seen_ids:
                cross_batch_duplicates += 1
                continue
            seen_ids.add(wid)
            selected_raw.append(work)
            if len(selected_raw) == TARGET_TRIAL_COUNT:
                break
        if not progressed:
            break
        cursor_index += 1

    if len(selected_raw) != TARGET_TRIAL_COUNT:
        raise RuntimeError(f"仅取得 {len(selected_raw)} 条 OpenAlex 去重样本，不足 {TARGET_TRIAL_COUNT} 条")

    raw_digests: dict[str, dict[str, Any]] = {}
    projected: list[dict[str, Any]] = []
    for work in selected_raw:
        wid = str(work["id"])
        compact = project_openalex_work(work)
        projected.append(compact)
        raw_digests[wid] = {
            "raw_sha256": canonical_digest(work),
            "projected_sha256": canonical_digest(compact),
        }

    meta = {
        "batch_count": len(batches),
        "raw_rows_fetched": sum(item["fetched_count"] for item in batches),
        "cross_batch_duplicates": cross_batch_duplicates,
        "remaining_usd_after_fetch": last_remaining_usd,
        "batches": batches,
    }
    return projected, raw_digests, meta


def verify_reread(
    projected: list[dict[str, Any]],
    first_read_digests: dict[str, dict[str, Any]],
) -> dict[str, Any]:
    """按 OpenAlex 编号分批重读全部 100 条记录，核对摘要稳定性（T-01）。"""
    ids = [short_openalex_id(str(work["id"])) for work in projected]
    reread_raw: dict[str, dict[str, Any]] = {}
    for start in range(0, len(ids), 50):
        time.sleep(MIN_INTERVAL_SECONDS)
        chunk = ids[start : start + 50]
        url = _openalex_query_url("openalex:" + "|".join(chunk), per_page=50, cursor="*")
        payload, _ = _http_get_json(url)
        for work in payload.get("results") or []:
            wid = work.get("id")
            if isinstance(wid, str):
                reread_raw[wid] = work

    exact_raw_matches = 0
    exact_projected_matches = 0
    missing_on_reread: list[str] = []
    drifted_ids: list[str] = []
    for work in projected:
        wid = str(work["id"])
        second = reread_raw.get(wid)
        if second is None:
            missing_on_reread.append(wid)
            continue
        first_meta = first_read_digests[wid]
        if canonical_digest(second) == first_meta["raw_sha256"]:
            exact_raw_matches += 1
        else:
            drifted_ids.append(wid)
        if canonical_digest(project_openalex_work(second)) == first_meta["projected_sha256"]:
            exact_projected_matches += 1

    return {
        "reread_requested": len(ids),
        "reread_returned": len(reread_raw),
        "exact_raw_digest_matches": exact_raw_matches,
        "exact_projected_digest_matches": exact_projected_matches,
        "missing_on_reread": missing_on_reread,
        "drifted_ids": drifted_ids,
    }


def directory_baseline(root: Path):
    public = json.loads((root / "tests/fixtures/sources/public.json").read_text(encoding="utf-8"))
    d01_sample = public["D01"]
    d03_sample = public["D03"]
    with (root / "tests/fixtures/imports/approved/D02-dblp.csv").open(encoding="utf-8", newline="") as stream:
        d02_rows = list(csv.DictReader(stream))
    baseline_doi = normalize_doi(d01_sample["raw"]["doi"])
    d03_doi = normalize_doi(d03_sample["raw"]["message"]["DOI"])
    d02_dois = {normalize_doi(row.get("doi")) for row in d02_rows}

    return d01_sample, baseline_doi, d03_doi, d02_dois


def validate_directory_checks(root: Path, evidence: dict, results: list[dict]) -> None:
    _, baseline, crossref, dblp = directory_baseline(root)
    flags = (
        "public_json_d01_d03_doi_matched", "approved_dblp_has_baseline_doi",
        "live_d01_baseline_id_matched", "live_d03_baseline_doi_matched",
    )
    if (not baseline or baseline != crossref or baseline not in dblp
            or not isinstance(evidence, dict) or normalize_doi(evidence.get("baseline_doi")) != baseline
            or any(evidence.get(flag) is not True for flag in flags)):
        raise ValueError("目录核对未通过或缺少基准依据")

    checks = evidence.get("trial_crossref_spot_checks")
    if not isinstance(checks, list) or len(checks) != 2:
        raise ValueError("目录核对需要两条 Crossref 抽检记录")
    remaining = {work["id"]: normalize_doi(work.get("doi")) for work in results}
    for check in checks:
        doi = remaining.pop(check.get("openalex_id"), None) if isinstance(check, dict) else None
        if (not doi or normalize_doi(check.get("doi")) != doi or normalize_doi(check.get("crossref_doi")) != doi
                or check.get("doi_matched") is not True or check.get("crossref_title_present") is not True):
            raise ValueError("目录核对的 Crossref 抽检与试读记录不符")


def cross_check_live_directories(projected: list[dict[str, Any]], root: Path) -> dict[str, Any]:
    """核对本地目录样本（public.json 与 D02-dblp.csv），并在线抽检 Crossref（D03）与基准 OpenAlex 条目。"""
    d01_sample, baseline_doi, d03_doi, d02_dois = directory_baseline(root)
    time.sleep(MIN_INTERVAL_SECONDS)
    oa_single_url = (
        f"{OPENALEX_ENDPOINT}/https://doi.org/{baseline_doi}"
        "?select=id,doi,title,publication_year,publication_date"
    )
    oa_single, _ = _http_get_json(oa_single_url)

    time.sleep(MIN_INTERVAL_SECONDS)
    cr_single, _ = _http_get_json(f"{CROSSREF_ENDPOINT}/{urllib.parse.quote(str(baseline_doi), safe='/')}")
    cr_msg = cr_single.get("message") or {}

    trial_doi_checks: list[dict[str, Any]] = []
    for work in projected:
        doi = normalize_doi(work.get("doi"))
        if not doi:
            continue
        time.sleep(MIN_INTERVAL_SECONDS)
        try:
            cr_item, _ = _http_get_json(f"{CROSSREF_ENDPOINT}/{urllib.parse.quote(doi, safe='/')}")
        except RuntimeError:
            continue
        msg = cr_item.get("message") or {}
        trial_doi_checks.append(
            {
                "openalex_id": work["id"],
                "doi": doi,
                "crossref_doi": normalize_doi(msg.get("DOI")),
                "doi_matched": normalize_doi(msg.get("DOI")) == doi,
                "crossref_title_present": bool(msg.get("title")),
            }
        )
        if len(trial_doi_checks) == 2:
            break

    return {
        "baseline_doi": baseline_doi,
        "public_json_d01_d03_doi_matched": baseline_doi == d03_doi,
        "approved_dblp_has_baseline_doi": baseline_doi in d02_dois,
        "live_d01_baseline_id_matched": oa_single.get("id") == d01_sample["raw"]["id"],
        "live_d03_baseline_doi_matched": normalize_doi(cr_msg.get("DOI")) == baseline_doi,
        "live_d03_published_precision": (cr_msg.get("published") or {}).get("date-parts"),
        "trial_crossref_spot_checks": trial_doi_checks,
    }


def build_source_status_matrix(drafts: dict[str, Any]) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """根据来源登记草稿和核验结论区分已验证来源与待验证或停用来源。"""
    verified_details = {
        "D01": {
            "mode": "自动读取",
            "status": "已验证（首批 100 条试读、重读与核对完成）",
            "cloud_strategy": "匿名仅允许 cursor=* 首页；配置 SF_OPENALEX_API_KEY 后可按 next_cursor 翻页并按限定范围 full 重读",
        },
        "D02": {
            "mode": "文件导入",
            "status": "已验证（2024-11-04 快照 CC0 许可与筛选管道已核对）",
            "cloud_strategy": "运行环境准备 911 MB 完整快照并核对 MD5 后，使用 import_preparation.py dblp 提取与 D01 交集的 2,000 至 5,000 条",
        },
        "D03": {
            "mode": "自动读取",
            "status": "已验证（按 DOI 单条公开核对）",
            "cloud_strategy": "遵守每秒上限 5 次与并发 1，仅核对书目事实，不保存摘要和全文",
        },
    }
    pending_details = {
        "D04": {
            "mode": "人工核验",
            "status": "人工核验专用（禁止采集任务）",
            "fallback": "仅在认领审核时由审核人按申请人提供的 iD 查阅公开档案，演练使用 tests/fixtures/sources/mock/manual.json",
        },
        "D05": {
            "mode": "文件导入",
            "status": "待验证（缺少导入和展示许可，保持停用）",
            "fallback": "使用 tests/fixtures/imports/simulated/D05-projects.jsonl 与模拟 demo 集提供 500 项模拟项目",
        },
        "D06": {
            "mode": "文件导入",
            "status": "待验证（缺少批量导入和展示许可，保持停用）",
            "fallback": "使用 tests/fixtures/imports/simulated/D06-patents.jsonl 与模拟 demo 集提供 500 项模拟专利",
        },
        "D07": {
            "mode": "文件导入",
            "status": "待验证（缺少名单导入和展示许可，保持停用）",
            "fallback": "使用 tests/fixtures/imports/simulated/D07-awards.jsonl 与模拟 demo 集提供 200 项模拟奖励",
        },
        "D08": {
            "mode": "人工核验",
            "status": "待验证（缺少具体站点与条款，保持停用）",
            "fallback": "仅在取得申请网址并核实条款后人工核对，演练使用 tests/fixtures/sources/mock/manual.json",
        },
    }

    verified: list[dict[str, Any]] = []
    pending: list[dict[str, Any]] = []
    for code in sorted(drafts):
        draft = drafts[code]
        base = {
            "code": code,
            "source_name": draft["source_name"],
            "endpoint": draft["endpoint"],
            "default_enabled": draft["enabled"],
            "min_interval_ms": draft["min_interval_ms"],
        }
        if code in verified_details:
            verified.append({**base, **verified_details[code]})
        elif code in pending_details:
            pending.append({**base, **pending_details[code]})
        else:
            raise ValueError(f"来源登记草稿出现未分类编号 {code}")
    return verified, pending


def build_demo_manifest(
    root: Path,
    trial_payload: dict[str, Any],
    trial_path: Path,
    cross_check: dict[str, Any],
    reread: dict[str, Any],
    verified_at: str,
) -> dict[str, Any]:
    """生成可在云端重建的 QA-05 演示清单。"""
    drafts = json.loads((root / SOURCE_DRAFTS_REL).read_text(encoding="utf-8"))
    verified, pending = build_source_status_matrix(drafts)
    dblp_manifest = json.loads((root / "tests/fixtures/imports/approved/manifest.json").read_text(encoding="utf-8"))
    sim_manifest = json.loads((root / "tests/fixtures/imports/simulated/manifest.json").read_text(encoding="utf-8"))
    perf_manifest = json.loads((root / "tests/fixtures/performance/manifest.json").read_text(encoding="utf-8"))

    summary = summarize_trial_records(trial_payload["results"])
    real_papers = summary["unique_ids"]
    simulated_composition = DEMO_COUNTS.copy()
    total_by_type = {
        "paper": real_papers + simulated_composition["paper"],
        "patent": simulated_composition["patent"],
        "project": simulated_composition["project"],
        "award": simulated_composition["award"],
    }
    artifacts = {
        "tests/fixtures/demo/openalex-trial-100.json": file_sha256(trial_path),
        "tests/fixtures/sources/public.json": file_sha256(root / "tests/fixtures/sources/public.json"),
        "tests/fixtures/imports/approved/D02-dblp.csv": file_sha256(root / "tests/fixtures/imports/approved/D02-dblp.csv"),
        "tests/fixtures/imports/approved/manifest.json": file_sha256(root / "tests/fixtures/imports/approved/manifest.json"),
        "tests/fixtures/imports/simulated/manifest.json": file_sha256(root / "tests/fixtures/imports/simulated/manifest.json"),
        "tests/fixtures/performance/manifest.json": file_sha256(root / "tests/fixtures/performance/manifest.json"),
        SOURCE_DRAFTS_REL: file_sha256(root / SOURCE_DRAFTS_REL),
    }

    return {
        "format_version": "1.0",
        "task": "QA-05",
        "issue": 109,
        "verified_at": verified_at,
        "sources": {
            "verified": verified,
            "pending_or_manual": pending,
        },
        "trial_verification": {
            "d01_summary": summary,
            "sampling_meta": trial_payload["sampling"],
            "reread_check": reread,
            "directory_cross_check": cross_check,
        },
        "cloud_demo_plan": {
            "dataset": "demo",
            "isolation_policy": "真实成果与模拟学者严格分开，模拟记录与虚拟人物均标注模拟属性，验收时分别统计真实与模拟数量",
            "real_verified_composition": {
                "simulated": False,
                "d01_openalex_papers": real_papers,
                "d02_dblp_baseline_records": dblp_manifest["files"]["D02"]["output"]["record_count"],
                "d02_dblp_cloud_target_range": [2000, 5000],
                "note": "D02 与 D01 按规范化 DOI 合并去重，不直接将两处来源数量相加",
            },
            "simulated_composition": {
                "simulated": True,
                "baseline_generator": {
                    "seed": perf_manifest["seed"],
                    "reference_time": perf_manifest["reference_time"],
                    "faker_version": perf_manifest["faker_version"],
                    "locale": perf_manifest["locale"],
                    "performance_baseline_counts": perf_manifest["expected_by_type"],
                    "simulated_import_files": {
                        code: sim_manifest["files"][code]["output"] for code in ("D05", "D06", "D07")
                    },
                },
                "planned_counts_by_type": simulated_composition,
            },
            "planned_total_by_type": total_by_type,
            "planned_total_deduplicated": sum(total_by_type.values()),
            "rebuild_steps": [
                {
                    "step": 1,
                    "phase": "CLOUD-10",
                    "description": "离线复核试读摘要与目录抽检记录，不写入来源桶",
                    "command": "python scripts/data/demo_plan.py check",
                },
                {
                    "step": 2,
                    "phase": "CLOUD-10",
                    "description": "用首批 98 个不同 DOI 和另备的完整 DBLP 快照试提取。目标 2000 至 5000 条交集需扩大 D01 输入后替换 --papers 文件重跑",
                    "command": "python scripts/data/import_preparation.py dblp --snapshot <DBLP_XML_GZ> --dtd <DBLP_DTD> --papers tests/fixtures/demo/openalex-trial-100.json --output-dir .local/demo/approved",
                },
                {
                    "step": 3,
                    "phase": "CLOUD-10",
                    "description": "生成模拟项目、专利与奖励导入文件（D05-D07 停用来源走模拟流程）",
                    "command": "python scripts/data/import_preparation.py simulated --output-dir .local/demo/simulated",
                },
                {
                    "step": 4,
                    "phase": "CLOUD-15",
                    "description": "按演示配比独立生成并校验 11200 项模拟成果，不叠加性能集或目录样本。真实论文另行导入并核对",
                    "command": "python scripts/data/generate_demo.py",
                },
            ],
        },
        "artifacts": artifacts,
    }


def run_live(demo_dir: Path, root: Path) -> dict[str, Any]:
    """执行真实 OpenAlex 首批 100 条试读、重读与目录样本核对，并写入演示清单。"""
    demo_dir.mkdir(parents=True, exist_ok=True)
    trial_path = demo_dir / "openalex-trial-100.json"
    manifest_path = demo_dir / "manifest.json"
    collected_at = datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")

    projected, raw_digests, sampling_meta = fetch_trial_100()
    reread = verify_reread(projected, raw_digests)
    cross_check = cross_check_live_directories(projected, root)

    trial_payload = {
        "source_name": "D01 OpenAlex 作品",
        "license_note": "CC0，OpenAlex 作品元数据（排除摘要、全文、附件和联系方式）",
        "collected_at": collected_at,
        "query_scope": {
            "year_from": 2020,
            "year_to": 2026,
            "institutions": [
                {"id": inst_id, "name": name, "country_code": country}
                for inst_id, name, country in TRIAL_INSTITUTIONS
            ],
            "subfields": [
                {"id": cid, "name": zh, "english_name": en}
                for cid, zh, en in TRIAL_SUBFIELDS
            ],
        },
        "sampling": sampling_meta,
        "digests": raw_digests,
        "results": projected,
    }
    trial_path.write_bytes((json.dumps(trial_payload, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))

    manifest = build_demo_manifest(root, trial_payload, trial_path, cross_check, reread, collected_at)
    manifest_path.write_bytes((json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8"))
    return manifest


def validate_demo_plan(demo_dir: Path, root: Path) -> dict[str, Any]:
    """离线校验 OpenAlex 试读样本、来源分类和云端演示清单。"""
    trial_path = demo_dir / "openalex-trial-100.json"
    manifest_path = demo_dir / "manifest.json"
    if not trial_path.is_file() or not manifest_path.is_file():
        raise ValueError("缺少 tests/fixtures/demo/openalex-trial-100.json 或 manifest.json")

    trial_payload = json.loads(trial_path.read_text(encoding="utf-8"))
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    results = trial_payload.get("results")
    if not isinstance(results, list) or len(results) != TARGET_TRIAL_COUNT:
        raise ValueError(f"D01 试读样本必须恰好包含 {TARGET_TRIAL_COUNT} 条记录")

    digests = trial_payload.get("digests") or {}
    for work in results:
        wid = work.get("id")
        if wid not in digests:
            raise ValueError(f"试读记录缺少摘要登记 {wid}")
        if digests[wid].get("projected_sha256") != canonical_digest(work):
            raise ValueError(f"试读记录投影摘要与内容不符 {wid}")

    summary = summarize_trial_records(results)
    if summary["unique_ids"] != TARGET_TRIAL_COUNT:
        raise ValueError(f"试读记录编号存在重复：unique={summary['unique_ids']}")
    if summary["forbidden_key_hits"] != 0:
        raise ValueError("试读记录包含禁止保存的摘要或全文内容")
    if summary["reader_compatible_count"] != TARGET_TRIAL_COUNT:
        raise ValueError("存在不满足 OpenAlexReader 规范的试读记录")
    if summary["multi_author_count"] == 0 or summary["multi_institution_count"] == 0:
        raise ValueError("试读样本未覆盖多作者或多机构情形")
    if summary["missing_doi_count"] == 0 or summary["missing_orcid_record_count"] == 0:
        raise ValueError("试读样本未覆盖缺失标识情形")
    if set(summary["represented_institutions"]) != {item[0] for item in TRIAL_INSTITUTIONS}:
        raise ValueError("试读样本未覆盖全部九所目标高校")
    if set(summary["represented_subfields"]) != {item[0] for item in TRIAL_SUBFIELDS}:
        raise ValueError("试读样本未覆盖全部六个计算机研究方向")

    validate_directory_checks(root, manifest["trial_verification"].get("directory_cross_check"), results)
    recorded_summary = manifest.get("trial_verification", {}).get("d01_summary")
    if recorded_summary != summary:
        raise ValueError("清单中的 d01_summary 与试读文件统计不一致")

    reread = manifest.get("trial_verification", {}).get("reread_check") or {}
    if reread.get("reread_requested") != TARGET_TRIAL_COUNT or reread.get("exact_projected_digest_matches") != TARGET_TRIAL_COUNT:
        raise ValueError("二次重读核对未全部匹配")

    drafts = json.loads((root / SOURCE_DRAFTS_REL).read_text(encoding="utf-8"))
    for code, draft in drafts.items():
        if draft.get("enabled") is not False or draft.get("min_interval_ms", 0) < 1000:
            raise ValueError(f"来源登记草稿状态或间隔不合规 {code}")

    sources = manifest.get("sources") or {}
    verified_codes = {item["code"] for item in sources.get("verified", [])}
    pending_codes = {item["code"] for item in sources.get("pending_or_manual", [])}
    if verified_codes != {"D01", "D02", "D03"} or pending_codes != {"D04", "D05", "D06", "D07", "D08"}:
        raise ValueError("已验证与待验证来源分组与核验结论不符")

    plan = manifest.get("cloud_demo_plan") or {}
    totals = plan.get("planned_total_by_type") or {}
    if not 10000 <= totals.get("paper", 0) <= 20000:
        raise ValueError("演示清单论文总数超出 10,000 至 20,000 范围")
    if (totals.get("patent"), totals.get("project"), totals.get("award")) != (500, 500, 200):
        raise ValueError("演示清单专利、项目或奖励数量与 demo 约定不符")
    simulated = plan.get("simulated_composition", {}).get("planned_counts_by_type")
    if simulated != DEMO_COUNTS or totals != dict(DEMO_COUNTS, paper=DEMO_COUNTS["paper"] + summary["unique_ids"]):
        raise ValueError("模拟数量与试读、演示合计不符")
    total_dedup = plan.get("planned_total_deduplicated")
    if not 11200 <= total_dedup <= 21200 or total_dedup != sum(totals.values()):
        raise ValueError("演示清单去重总数与各类型合计或目标范围不符")

    artifacts = manifest.get("artifacts") or {}
    required_artifacts = {
        "tests/fixtures/demo/openalex-trial-100.json",
        "tests/fixtures/sources/public.json",
        "tests/fixtures/imports/approved/D02-dblp.csv",
        "tests/fixtures/imports/approved/manifest.json",
        "tests/fixtures/imports/simulated/manifest.json",
        "tests/fixtures/performance/manifest.json",
        SOURCE_DRAFTS_REL,
    }
    if not required_artifacts <= set(artifacts):
        raise ValueError("清单缺少必需的文件校验摘要")
    for rel, expected_digest in artifacts.items():
        target = root / rel
        if not target.is_file() or file_sha256(target) != expected_digest:
            raise ValueError(f"文件缺失或校验摘要不匹配：{rel}")

    return manifest


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("check", "live"), nargs="?", default="check")
    parser.add_argument("--demo-dir", type=Path, default=DEFAULT_DEMO_DIR)
    parser.add_argument("--root", type=Path, default=ROOT)
    args = parser.parse_args(argv)

    try:
        if args.command == "live":
            manifest = run_live(args.demo_dir, args.root)
            validate_demo_plan(args.demo_dir, args.root)
        else:
            manifest = validate_demo_plan(args.demo_dir, args.root)
    except (OSError, ValueError, RuntimeError) as error:
        print(f"演示清单处理失败：{error}", file=sys.stderr)
        return 1

    summary = manifest["trial_verification"]["d01_summary"]
    plan = manifest["cloud_demo_plan"]
    print(
        f"QA-05 {args.command} 通过："
        f"D01={summary['unique_ids']} 条，"
        f"高校={len(summary['represented_institutions'])}/9，"
        f"方向={len(summary['represented_subfields'])}/6，"
        f"演示计划合计={plan['planned_total_deduplicated']} 项"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
