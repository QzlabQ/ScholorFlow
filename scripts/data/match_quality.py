"""PROC-08：在冻结调参结果后，测量独立标注集上的推荐质量。"""

import argparse
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
import sys

KINDS = ("achievement", "scholar")
TARGETS = {"achievement": (0.95, 0.90), "scholar": (0.95, 0.85)}
ROOT = Path(__file__).resolve().parents[2]


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def checked_config(path, version):
    config = json.loads(path.read_text(encoding="utf-8-sig"))
    if "algorithm_version" in config and config["algorithm_version"] != version:
        raise ValueError("配置中的算法版本不一致")
    for name, expected in config.get("source_sha256", {}).items():
        source = (ROOT / name).resolve()
        if not source.is_relative_to(ROOT) or digest(source) != expected:
            raise ValueError(f"{name} 与冻结配置中的源码摘要不符")


def rows(path):
    result = {}
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            raise ValueError(f"{path.name}:{number} 存在空行")
        row = json.loads(line)
        key = row.get("pair_id")
        if not isinstance(key, str) or not key or key in result:
            raise ValueError(f"{path.name}:{number} 样本编号缺失或重复")
        result[key] = row
    if not result:
        raise ValueError(f"{path.name} 为空")
    return result


def checked_labels(directory):
    manifest_path = directory / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    reviewers = manifest.get("reviewers")
    named_reviewers = (isinstance(reviewers, list) and len(reviewers) == 2
                       and all(isinstance(name, str) and name.strip() for name in reviewers)
                       and reviewers[0].casefold() != reviewers[1].casefold())
    total_pairs = sum(sum(sum(decisions.values()) for decisions in kinds.values())
                      for kinds in manifest.get("counts", {}).values())
    groups = manifest.get("review_source_groups")
    archived_reviews = (total_pairs > 0 and manifest.get("review_count") == 2 * total_pairs
                        and isinstance(groups, dict) and sum(groups.values()) == total_pairs
                        and isinstance(manifest.get("resolved"), int)
                        and 0 <= manifest["resolved"] <= total_pairs)
    if manifest.get("simulated") is not True or not (named_reviewers or archived_reviews):
        raise ValueError("需要已完成双人复核的模拟标注清单")
    source_root = directory.parent.resolve()
    for name, expected in manifest.get("input_sha256", {}).items():
        source = (source_root / name).resolve()
        if not source.is_relative_to(source_root) or digest(source) != expected:
            raise ValueError(f"{name} 与标注来源摘要不符")
    if "pairs_sha256" in manifest:
        pairs = source_root.parent / "pairs.jsonl"
        if digest(pairs) != manifest["pairs_sha256"]:
            raise ValueError("原始配对样本与标注清单摘要不符")
    result = {}
    used_records = {}
    for split in ("tuning", "holdout"):
        path = directory / f"{split}.jsonl"
        if manifest.get("sha256", {}).get(path.name) != digest(path):
            raise ValueError(f"{path.name} 与标注清单摘要不符")
        result[split] = rows(path)
        for key, row in result[split].items():
            if row.get("kind") not in KINDS or row.get("decision") not in ("same", "different"):
                raise ValueError(f"{key} 缺少最终判断或类型无效")
            reviews = row.get("reviews")
            if (not isinstance(reviews, list) or len(reviews) != 2
                    or any(not isinstance(review, dict)
                           or review.get("decision") not in ("same", "different", "unsure")
                           or not isinstance(review.get("reason"), str)
                           or not review["reason"].strip() for review in reviews)):
                raise ValueError(f"{key} 缺少两份独立判断及依据")
            conflict = reviews[0]["decision"] != reviews[1]["decision"] or any(
                review["decision"] == "unsure" for review in reviews)
            resolution = row.get("resolution")
            if conflict and (not isinstance(resolution, dict)
                             or resolution.get("decision") != row["decision"]
                             or not isinstance(resolution.get("reason"), str)
                             or not resolution["reason"].strip()):
                raise ValueError(f"{key} 分歧或存疑尚未完成复议")
            if not conflict and (resolution is not None
                                 or reviews[0]["decision"] != row["decision"]):
                raise ValueError(f"{key} 最终判断与两份原判不一致")
            for side in ("left", "right"):
                record_id = row.get(side, {}).get("record_id")
                if not record_id or used_records.setdefault(record_id, split) != split:
                    raise ValueError(f"{key} 来源记录跨调参集和留出集")
        for kind in KINDS:
            actual = Counter(row["decision"] for row in result[split].values()
                             if row["kind"] == kind)
            if actual != manifest.get("counts", {}).get(split, {}).get(kind):
                raise ValueError(f"{split}/{kind} 数量与标注清单不符")
            if not actual["same"] or not actual["different"]:
                raise ValueError(f"{split}/{kind} 缺少正例或反例")
    if result["tuning"].keys() & result["holdout"].keys():
        raise ValueError("样本编号跨调参集和留出集")
    return manifest, result


def checked_predictions(path, labels, version):
    predictions = rows(path)
    if predictions.keys() != labels.keys():
        raise ValueError(f"{path.name} 的样本编号与标注集不一致")
    for key, row in predictions.items():
        if set(row) != {"pair_id", "kind", "candidate", "needs_review", "algorithm_version"}:
            raise ValueError(f"{key} 预测字段不完整或含额外字段")
        if row["kind"] != labels[key]["kind"] or row["algorithm_version"] != version:
            raise ValueError(f"{key} 类型或算法版本不一致")
        if type(row["candidate"]) is not bool or type(row["needs_review"]) is not bool:
            raise ValueError(f"{key} 预测值必须是布尔值")
        if row["candidate"] and not row["needs_review"]:
            raise ValueError(f"{key} 推荐候选仍须人工复核")
    return predictions


def measure(labels, predictions):
    report = {}
    for kind in KINDS:
        keys = [key for key, row in labels.items() if row["kind"] == kind]
        tp = sum(labels[key]["decision"] == "same" and predictions[key]["candidate"]
                 for key in keys)
        fp = [key for key in keys if labels[key]["decision"] == "different"
              and predictions[key]["candidate"]]
        fn = [key for key in keys if labels[key]["decision"] == "same"
              and not predictions[key]["candidate"]]
        recommended = tp + len(fp)
        positives = tp + len(fn)
        review = sum(predictions[key]["needs_review"] for key in keys)
        precision = tp / recommended if recommended else None
        recall = tp / positives if positives else None
        target_precision, target_recall = TARGETS[kind]
        report[kind] = {
            "samples": len(keys), "recommended": recommended, "true_positive": tp,
            "labeled_positive": positives, "precision": precision, "recall": recall,
            "review_count": review, "reviews_per_100": review * 100 / len(keys),
            "false_recommendation_ids": fp, "missed_match_ids": fn,
            "targets": {"precision": target_precision, "recall": target_recall},
            "unmet_targets": [name for name, value, target in
                              (("precision", precision, target_precision),
                               ("recall", recall, target_recall))
                              if value is None or value < target],
        }
    return report


def freeze(directory, tuning, config, version, output):
    manifest, labels = checked_labels(directory)
    checked_predictions(tuning, labels["tuning"], version)
    if not version.strip() or not config.is_file():
        raise ValueError("算法版本和已定稿配置文件必填")
    checked_config(config, version)
    frozen = {
        "annotation_version": manifest["version"],
        "annotation_manifest_sha256": digest(directory / "manifest.json"),
        "tuning_predictions_sha256": digest(tuning),
        "config_sha256": digest(config),
        "algorithm_version": version,
    }
    if output.exists():
        raise ValueError("冻结记录已存在；请另开一轮，不覆盖原记录")
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(frozen, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def evaluate(directory, holdout, config, frozen_path, output):
    frozen = json.loads(frozen_path.read_text(encoding="utf-8"))
    manifest, labels = checked_labels(directory)
    if (frozen.get("annotation_version") != manifest["version"]
            or frozen.get("annotation_manifest_sha256") != digest(directory / "manifest.json")
            or frozen.get("config_sha256") != digest(config)):
        raise ValueError("标注集或算法配置与冻结记录不一致")
    version = frozen["algorithm_version"]
    checked_config(config, version)
    predictions = checked_predictions(holdout, labels["holdout"], version)
    report = {
        "algorithm_version": version, "annotation_version": manifest["version"],
        "annotation_manifest_sha256": frozen["annotation_manifest_sha256"],
        "config_sha256": frozen["config_sha256"],
        "holdout_predictions_sha256": digest(holdout),
        "metrics": measure(labels["holdout"], predictions),
    }
    if output.exists():
        raise ValueError("评测报告已存在；请另开一轮，不覆盖原报告")
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("freeze", "evaluate"))
    parser.add_argument("--annotations", type=Path, required=True)
    parser.add_argument("--predictions", type=Path, required=True)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version", help="freeze 时指定已定稿的算法版本")
    parser.add_argument("--frozen", type=Path, help="evaluate 时指定冻结记录")
    args = parser.parse_args()
    try:
        if args.command == "freeze":
            if not args.version:
                raise ValueError("freeze 需要 --version")
            freeze(args.annotations, args.predictions, args.config, args.version, args.output)
        else:
            if args.frozen is None:
                raise ValueError("evaluate 需要 --frozen")
            evaluate(args.annotations, args.predictions, args.config, args.frozen, args.output)
    except (OSError, ValueError, KeyError, TypeError, json.JSONDecodeError) as error:
        print(f"质量评测失败：{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
