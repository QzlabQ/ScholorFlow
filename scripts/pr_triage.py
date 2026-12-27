"""Local parallel PR triage helper powered by gh CLI and DeepSeek API."""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Any

# Support running both as `python scripts/pr_triage.py` and module import.
SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from ai_review import deepseek_chat, filter_diff, scan_doc_prohibited_terms  # noqa: E402


ROOT = SCRIPT_DIR.parent


def load_env_local_value(key: str, env_path: Path | None = None) -> str:
    value = os.environ.get(key, "").strip()
    if value:
        return value
    candidate = env_path or (ROOT / ".env.local")
    if not candidate.is_file():
        return ""
    for raw in candidate.read_text(encoding="utf-8", errors="ignore").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        if k.strip() == key:
            return v.strip().strip('"').strip("'")
    return ""


def run_gh_json(args: list[str]) -> Any:
    result = subprocess.run(
        ["gh", *args],
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=60,
    )
    return json.loads(result.stdout) if result.stdout.strip() else None


def run_gh_text(args: list[str], timeout: int = 60) -> tuple[bool, str]:
    result = subprocess.run(
        ["gh", *args],
        check=False,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
    )
    return result.returncode == 0, (result.stdout if result.returncode == 0 else "")


def summarize_checks(pr: dict[str, Any]) -> tuple[str, list[str]]:
    checks = pr.get("statusCheckRollup") or []
    failed: list[str] = []
    pending = False
    for check in checks:
        name = check.get("name") or check.get("context") or "unknown"
        conclusion = (check.get("conclusion") or "").upper()
        status = (check.get("status") or "").upper()
        state = (check.get("state") or "").upper()
        if conclusion in {"FAILURE", "CANCELLED", "TIMED_OUT", "ERROR"} or state in {
            "FAILURE",
            "ERROR",
        }:
            failed.append(name)
        elif (status and status != "COMPLETED") or state in {"PENDING", "EXPECTED"}:
            pending = True
    if failed:
        return "failed", failed
    if pending:
        return "pending", []
    if not checks:
        return "none", []
    return "passed", []


def classify_bucket(item: dict[str, Any]) -> str:
    if item["mergeable"] == "CONFLICTING":
        return "conflict"
    if item["ci_state"] == "failed" or item["ai_verdict"] == "needs_fix":
        return "needs_fix"
    if item["ai_verdict"] == "error":
        return "other"
    if item["mergeable"] == "MERGEABLE" and item["ci_state"] in {"passed", "none"}:
        return "ready"
    return "other"


def triage_one_pr(
    repo: str,
    pr: dict[str, Any],
    api_key: str,
    base_url: str,
    model: str,
    dry_run: bool,
) -> dict[str, Any]:
    number = pr["number"]
    ci_state, failed_checks = summarize_checks(pr)
    base_info = {
        "number": number,
        "title": pr.get("title", ""),
        "author": (pr.get("author") or {}).get("login", ""),
        "mergeable": pr.get("mergeable") or "UNKNOWN",
        "review_decision": pr.get("reviewDecision") or "NONE",
        "ci_state": ci_state,
        "failed_checks": failed_checks,
        "ai_verdict": "skipped",
        "ai_summary": "",
        "doc_hits": [],
    }
    if dry_run or not api_key:
        base_info["ai_summary"] = "dry-run（未调用 DeepSeek API）" if dry_run else "未配置 DEEPSEEK_API_KEY"
        base_info["bucket"] = classify_bucket(base_info)
        return base_info

    ok, diff_text = run_gh_text(["pr", "diff", str(number), "-R", repo], timeout=90)
    if not ok:
        base_info["ai_verdict"] = "error"
        base_info["ai_summary"] = "获取 PR diff 失败"
        base_info["bucket"] = classify_bucket(base_info)
        return base_info
    filtered, truncated, _ = filter_diff(diff_text, max_chars=24000)
    doc_hits = scan_doc_prohibited_terms(diff_text)
    base_info["doc_hits"] = doc_hits
    prompt = (
        f"PR #{number}: {base_info['title']}\n"
        f"作者: {base_info['author']} | 可合并: {base_info['mergeable']} | "
        f"评审: {base_info['review_decision']} | CI: {ci_state} {failed_checks}\n\n"
        f"描述:\n<<<PR_BODY\n{(pr.get('body') or '')[:1500]}\nPR_BODY>>>\n\n"
        f"Diff{'（已截断）' if truncated else ''}:\n<<<DIFF\n{filtered}\nDIFF>>>"
    )
    try:
        review = deepseek_chat(prompt, api_key=api_key, base_url=base_url, model=model, timeout=90)
        base_info["ai_verdict"] = review["verdict"]
        base_info["ai_summary"] = review["summary"]
    except Exception as exc:  # noqa: BLE001 - report per-PR failure without aborting batch
        base_info["ai_verdict"] = "error"
        base_info["ai_summary"] = f"调用失败：{type(exc).__name__}"
    base_info["bucket"] = classify_bucket(base_info)
    return base_info


def render_report(repo: str, results: list[dict[str, Any]]) -> str:
    sections = [
        ("ready", "1. 可优先合并或批准"),
        ("conflict", "2. 需先解决合并冲突"),
        ("needs_fix", "3. CI 失败或存在待修问题"),
        ("other", "4. 其他 / 待人工确认"),
    ]
    lines = [f"# {repo} Open PR 并行分诊报告", ""]
    for key, title in sections:
        group = sorted((r for r in results if r["bucket"] == key), key=lambda r: r["number"])
        lines.append(f"## {title}（{len(group)}）")
        if not group:
            lines.append("- 无")
        else:
            for item in group:
                extra = f" | 失败检查: {', '.join(item['failed_checks'])}" if item["failed_checks"] else ""
                doc_note = f" | 文档措辞: {len(item['doc_hits'])} 处" if item["doc_hits"] else ""
                lines.append(
                    f"- **#{item['number']}** {item['title']}（@{item['author']}）"
                    f" | `{item['mergeable']}` | 评审: `{item['review_decision']}` | CI: `{item['ci_state']}`"
                    f"{extra} | AI: `{item['ai_verdict']}` — {item['ai_summary']}{doc_note}"
                )
        lines.append("")
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description="并发分诊 GitHub Open PR（支持 DeepSeek API）")
    parser.add_argument("--repo", default="QzlabQ/ScholorFlow", help="GitHub 仓库（owner/repo）")
    parser.add_argument("--workers", type=int, default=4, help="并发线程数")
    parser.add_argument("--limit", type=int, default=50, help="最多拉取的 open PR 数")
    parser.add_argument("--model", default=load_env_local_value("DEEPSEEK_MODEL") or "deepseek-chat")
    parser.add_argument(
        "--base-url",
        default=load_env_local_value("DEEPSEEK_BASE_URL") or "https://api.deepseek.com",
    )
    parser.add_argument("--dry-run", action="store_true", help="仅按 GitHub 状态分类，不调用 DeepSeek API")
    parser.add_argument("--output", help="可选：将 Markdown 报告写入指定文件")
    args = parser.parse_args()

    api_key = "" if args.dry_run else load_env_local_value("DEEPSEEK_API_KEY")
    if not args.dry_run and not api_key:
        print("提示：未找到 DEEPSEEK_API_KEY，自动降级为仅按 GitHub 状态分诊。", file=sys.stderr)

    prs = run_gh_json(
        [
            "pr",
            "list",
            "-R",
            args.repo,
            "--state",
            "open",
            "--limit",
            str(args.limit),
            "--json",
            "number,title,author,body,mergeable,reviewDecision,isDraft,statusCheckRollup",
        ]
    ) or []
    prs = [pr for pr in prs if not pr.get("isDraft")]

    workers = max(1, min(args.workers, 8))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        futures = [
            pool.submit(
                triage_one_pr,
                args.repo,
                pr,
                api_key,
                args.base_url,
                args.model,
                args.dry_run,
            )
            for pr in prs
        ]
        results = [future.result() for future in futures]

    report = render_report(args.repo, results)
    if args.output:
        Path(args.output).write_text(report, encoding="utf-8")
    print(report)
    return 0


if __name__ == "__main__":
    sys.exit(main())
