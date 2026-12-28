"""QA-05 离线试读。重建模拟页，核对两组书目，输出可复查的清单。"""

import csv
from hashlib import sha256
import json
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2] / "tests/fixtures"
SOURCES = ROOT / "sources"
MOCK = SOURCES / "mock"
APPROVED = ROOT / "imports/approved"
TOPICS = ("人工智能", "软件工程", "数据库", "网络", "安全", "人机交互")
Row = dict[str, Any]


def read(path: Path) -> Row:
    return json.loads(path.read_text(encoding="utf-8"))


def digest(value: object) -> str:
    raw = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return sha256(raw.encode("utf-8")).hexdigest()


def simulated_page() -> list[Row]:
    first, second = read(MOCK / "D01.json")["results"]
    rows = [first, second]
    for n in range(3, 100):
        year = 2020 + n % 7
        rows.append({
            **first,
            "id": f"https://data.invalid/W{n}",
            "doi": f"https://doi.org/10.1000/sf-sim-{n:02}",
            "title": f"模拟论文：{TOPICS[n % len(TOPICS)]}案例 {n}",
            "publication_year": year,
            "publication_date": f"{year}-04-01",
        })
    return rows + [first.copy()]


def ingest(rows: list[Row], known: dict[str, str]) -> dict[str, int]:
    """仅模拟同源摘要判定。变更留待核对，不覆盖初次读取的内容。"""
    counts = {"new": 0, "duplicate": 0, "revision": 0}
    for row in rows:
        key = row["id"]
        fingerprint = digest(row)
        if key not in known:
            known[key] = fingerprint
            counts["new"] += 1
        elif known[key] == fingerprint:
            counts["duplicate"] += 1
        else:
            counts["revision"] += 1
    return counts


def compare(work: Row, catalog: Path, registration: Row) -> Row:
    with catalog.open(encoding="utf-8", newline="") as stream:
        book, = csv.DictReader(stream)
    doi = work["doi"].strip().casefold().removeprefix("https://doi.org/")
    if not doi or doi != book["doi"].strip().casefold() or doi != registration["DOI"].strip().casefold():
        raise ValueError("三处 DOI 不一致")
    if work["publication_year"] != int(book["year"]):
        raise ValueError("目录年份不一致")
    return {
        "doi": doi,
        "D01": [work["id"], work["title"], work["publication_date"]],
        "D02": [book["source_record_id"], book["title"], book["year"]],
        "D03": [registration["title"][0], registration["published"]["date-parts"][0]],
    }


def report() -> Row:
    approved = APPROVED / "D02-dblp.csv"
    metadata = read(APPROVED / "manifest.json")["files"]["D02"]
    public = SOURCES / "public.json"
    if (sha256(approved.read_bytes()).hexdigest() != metadata["output"]["sha256"]
            or sha256(public.read_bytes()).hexdigest() != metadata["selection"]["paper_sample_sha256"]):
        raise ValueError("公开样本与 DBLP 筛选清单不符")
    extracts = read(public)
    known: dict[str, str] = {}
    rows = simulated_page()
    first = ingest(rows, known)
    replay = ingest(simulated_page(), known)
    if (first != {"new": 99, "duplicate": 1, "revision": 0}
            or replay != {"new": 0, "duplicate": 100, "revision": 0}):
        raise ValueError("模拟批次计数与预期不符")
    return {
        "live_requests": 0,
        "approved_extracts": compare(extracts["D01"]["raw"], approved, extracts["D03"]["raw"]["message"]),
        "模拟D01": {
            "version": "sim-v1",
            "rows": len(rows),
            "sha256": digest(rows),
            "first": first,
            "replay": replay,
            "unique": len(known),
            "candidate": compare(rows[0], MOCK / "D02.csv", read(MOCK / "D03.json")["message"]),
        },
    }


if __name__ == "__main__":
    print(json.dumps(report(), ensure_ascii=False, indent=2))
