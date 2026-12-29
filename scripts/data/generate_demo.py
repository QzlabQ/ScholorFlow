"""复用性能集生成器，独立重建本地演示模拟数据。"""

from collections import Counter
from dataclasses import replace
import json

from catalog import SIZES
from demo_plan import DEFAULT_DEMO_DIR, DEMO_COUNTS, ROOT, validate_demo_plan
from generate import render
from validate import validate_dataset


def main() -> None:
    plan = validate_demo_plan(DEFAULT_DEMO_DIR, ROOT)["cloud_demo_plan"]
    output = ROOT / ".local/demo/fixtures"
    # 每批最多 100 条，预留第二份出处的空间。仅本命令使用演示配置。
    SIZES["demo"] = replace(SIZES["performance"], works=DEMO_COUNTS.copy(), tasks=114)
    try:
        for relative, content in render("demo").items():
            path = output / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
        total = validate_dataset(output, "demo")
    finally:
        del SIZES["demo"]

    data = json.loads((output / "demo/data.json").read_bytes())
    counts = Counter(row["type"] for row in data["achievements"])
    if counts != plan["simulated_composition"]["planned_counts_by_type"] or total != sum(counts.values()):
        raise ValueError(f"演示模拟产量与清单不符：{counts}")
    print(f"模拟成果共 {total} 项，{dict(counts)}")


if __name__ == "__main__":
    main()
