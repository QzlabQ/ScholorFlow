"""按 OpenAPI 操作汇总本次网站 JUnit 测试实际收到的响应。"""

from __future__ import annotations

import re
import xml.etree.ElementTree as ET
from collections import defaultdict

import yaml

from check_backend_coverage import BACKEND, check_tests

SPEC = BACKEND.parent / "docs/构件设计/接口设计/openapi.yaml"
WEB = BACKEND / "scholar-web"
REPORT = BACKEND / "target/operations.md"
EVENT = re.compile(r"^SF_OPERATION ([A-Z]+) /api/v1(/\S+) ([1-5]\d\d)$", re.MULTILINE)


def route(method, path):
    # Spring 和 OpenAPI 的路径变量名可不同，固定路径与 HTTP 方法必须一致。
    return method.upper(), re.sub(r"\{[^{}]+\}", "{}", path)


def observations(suites):
    results = defaultdict(lambda: defaultdict(set))
    for suite in suites:
        for case in suite.findall("testcase"):
            if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
                raise ValueError("存在失败或跳过的网站测试")
            name = case.attrib["classname"].split(".")[-1] + "." + case.attrib["name"].split("(")[0]
            for method, path, code in EVENT.findall(case.findtext("system-out") or ""):
                results[route(method, path)][code].add(name)
    return results


def summary(paths, results):
    rows = []
    ids = set()
    covered = 0
    for path, item in paths.items():
        for method, op in item.items():
            if method not in {"get", "put", "post", "delete", "patch", "options", "head", "trace"}:
                continue
            key = op["operationId"]
            if key in ids:
                raise ValueError(f"重复的 operationId: {key}")
            ids.add(key)
            cases = results.get(route(method, path), {})
            good, bad = [], []
            for status, names in sorted(cases.items()):
                if status not in op["responses"]:
                    continue
                if status.startswith("2"):
                    column = good
                elif status.startswith(("4", "5")):
                    column = bad
                else:
                    continue
                column.extend(f"{status} `{name}`" for name in sorted(names))
            unexpected = sorted(set(cases) - set(op["responses"]))
            covered += int(bool(good and bad and not unexpected))
            positive = "<br>".join(good) or "未验证成功调用"
            negative = "<br>".join(bad) or "缺少反例"
            other = ", ".join(unexpected) or "—"
            rows.append(f"| `{key}` | `{method.upper()} {path}` | {positive} | {negative} | {other} |")
    if not rows:
        raise ValueError("没有接口定义")
    title = f"正反例均通过且响应码符合定义的操作数为 {covered}/{len(rows)}。"
    header = ["| operationId | 请求 | 正例 | 反例 | 未定义响应码 |", "| --- | --- | --- | --- | --- |"]
    return "\n".join([title, "", *header, *rows]) + "\n", covered == len(rows)


def main():
    REPORT.unlink(missing_ok=True)
    check_tests(WEB)
    reports = (WEB / "target").glob("*-reports/TEST-*.xml")
    results = observations(ET.parse(path).getroot() for path in sorted(reports))
    report, passed = summary(yaml.safe_load(SPEC.read_text(encoding="utf8"))["paths"], results)
    REPORT.parent.mkdir(exist_ok=True)
    REPORT.write_text(report, encoding="utf8")
    print(report.splitlines()[0], REPORT)
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
