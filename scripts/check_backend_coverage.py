"""Check merged JaCoCo reports against the per-module limits in the test guide."""

from __future__ import annotations

import sys
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

BACKEND = Path(__file__).resolve().parents[1] / "backend"
# The shared processing API is not an implementation of either algorithm.
LIMITS = {
    "processing.cleaning": 80,
    "processing.matching": 80,
    "search": 80,
    "statistics": 80,
    "collection": 70,
    "portal": 70,
    "notification": 70,
    "auth": 80,
}
INFORMATIONAL = ("common", "processing", "web", "worker")


def check_tests(module: Path) -> int:
    """Match each test source to its Maven phase and fully qualified suite name."""
    target = module / "target"
    name = module.name.removeprefix("scholar-")
    java = module / "src/test/java"
    expected = {"surefire": set(), "failsafe": set()}
    for source in java.rglob("*.java"):
        suite_name = ".".join(source.relative_to(java).with_suffix("").parts)
        if source.stem.endswith(("Test", "Tests", "TestCase")):
            expected["surefire"].add(suite_name)
        elif source.stem.endswith(("IT", "ITCase")):
            expected["failsafe"].add(suite_name)

    # Keep requiring established phases even if their entire source directory disappears.
    required = {"surefire": name in INFORMATIONAL, "failsafe": name == "web"}
    count = 0
    for runner, missing in expected.items():
        reports = sorted((target / f"{runner}-reports").glob("TEST-*.xml"))
        for path in reports:
            suite = ET.parse(path).getroot()
            suite_name = suite.get("name")
            if not suite_name or path.name != f"TEST-{suite_name}.xml":
                raise ValueError(f"Mismatched {runner} suite name in {path}")
            if int(suite.attrib["tests"]) <= 0 or any(
                int(suite.attrib[key]) for key in ("failures", "errors", "skipped")
            ):
                raise ValueError(f"Missing, failed or skipped tests in {path}")
            missing.discard(suite_name)
            count += int(suite.attrib["tests"])
        if missing:
            raise ValueError(f"Missing {runner} reports in {module.name}: {', '.join(sorted(missing))}")
        if required[runner] and not reports:
            raise ValueError(f"Missing {runner} reports in {module.name}")
    if count and not (target / "jacoco.exec").stat().st_size:
        raise ValueError(f"Empty JaCoCo execution data in {module}")
    return count


def read_coverage(module: Path) -> dict[str, Counter]:
    """Use source-file counters so nested classes do not count a line twice."""
    java = module / "src/main/java"
    sources = {
        path.relative_to(java).as_posix()
        for path in java.rglob("*.java")
        if path.name not in ("module-info.java", "package-info.java")
    }
    if not sources:
        return {}
    name = module.name.removeprefix("scholar-")
    site = module / "target/site/jacoco"
    if not (site / "index.html").stat().st_size:
        raise ValueError(f"Empty JaCoCo HTML in {module}")
    report = ET.parse(site / "jacoco.xml").getroot()
    if report.get("name") != module.name or report.find("sessioninfo") is None:
        raise ValueError(f"Missing JaCoCo session or wrong module in {module}")
    totals = {}
    for package in report.findall("package"):
        path = package.attrib["name"]
        scope = name
        if name == "processing":
            for part in path.split("/"):
                if f"processing.{part}" in LIMITS:
                    scope = f"processing.{part}"
                    break
        for source in package.findall("sourcefile"):
            sources.discard(f"{path}/{source.attrib['name']}")
            counters = totals.setdefault(scope, Counter())
            for counter in source.findall("counter"):
                for key in ("covered", "missed"):
                    counters[counter.attrib["type"], key] += int(counter.attrib[key])
    if sources:
        raise ValueError(f"Missing JaCoCo sources in {module.name}: {sorted(sources)}")
    return totals


def ratio(counters: Counter, metric: str) -> str:
    covered = counters[metric, "covered"]
    total = covered + counters[metric, "missed"]
    return f"{covered}/{total} ({covered / total:.2%})" if total else "—"


def summary(totals: dict[str, Counter]) -> tuple[str, bool]:
    lines = [
        "| Module | Lines | Branches | Minimum lines | Status |",
        "| --- | ---: | ---: | ---: | --- |",
    ]
    passed = True
    for scope in (*LIMITS, *INFORMATIONAL):
        limit = LIMITS.get(scope)
        counts = totals.get(scope, Counter())
        covered = counts["LINE", "covered"]
        total = covered + counts["LINE", "missed"]
        if scope not in totals and limit:
            status = "Pending implementation"
        elif not total or (limit and covered * 100 < limit * total):
            status = "FAIL"
            passed = False
        else:
            status = "PASS" if limit else "Report only"
        minimum = f"{limit}%" if limit else "—"
        lines.append(
            f"| {scope} | {ratio(counts, 'LINE')} | {ratio(counts, 'BRANCH')} | {minimum} | {status} |"
        )
    return "\n".join(lines) + "\n", passed


def main() -> int:
    try:
        if not (BACKEND / "target/jacoco.exec").stat().st_size:
            raise ValueError("Empty merged JaCoCo data")
        totals = {}
        count = 0
        for module in sorted(BACKEND.glob("scholar-*")):
            count += check_tests(module)
            totals.update(read_coverage(module))
        if not count:
            raise ValueError("No JUnit tests executed")
        report, passed = summary(totals)
        report = f"## Backend coverage ({count} JUnit tests)\n\n" + report
        (BACKEND / "target/coverage.md").write_text(report, encoding="utf-8")
        print(report)
        return 0 if passed else 1
    except (OSError, ET.ParseError, ValueError, KeyError) as error:
        print(f"Backend report error: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
