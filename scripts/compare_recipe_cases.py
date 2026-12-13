"""Capture per-recipe test evidence and compare the passed cases across revisions."""

import argparse
from collections import Counter
import json
from pathlib import Path
import re
import sys
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
KINDS = ("direct", "composed", "process")
STATUSES = ("passed", "failed", "ignored", "measured")
CARGO_TARGET = re.compile(r"Running (unittests )?(.+) \((.+)\)")
DOC_TARGET = re.compile(r"Doc-tests (\S+)")
BUILD_HASH = re.compile(r"-[0-9a-f]{16}(?:\.exe)?$")
RUST_RUN = re.compile(r"running (\d+) tests?")
RUST_CASE = re.compile(r"test (.+) \.\.\. (ok|FAILED|ignored(?:, .+)?|bench: .+)")
RUST_SUMMARY = re.compile(
    r"test result: (?:ok|FAILED)\. (\d+) passed; (\d+) failed; "
    r"(\d+) ignored; (\d+) measured; \d+ filtered out;.*"
)


def missing_cases(base: dict[str, str], candidate: dict[str, str]) -> list[str]:
    return sorted(case for case, status in base.items()
                  if status == "passed" and candidate.get(case) != "passed")


def case_id(suite, target, name):
    return json.dumps([suite, target, name], ensure_ascii=False, separators=(",", ":"))


def record_case(cases, case, status, source):
    if case in cases:
        raise ValueError(f"{source}: duplicate case {case}; use distinct targets or separate captures")
    cases[case] = status


def read_junit(path, target, cases):
    reports = sorted(path.glob("TEST-*.xml")) if path.is_dir() else [path]
    if not reports:
        raise ValueError(f"{path}: no TEST-*.xml files")
    for report in reports:
        root = ElementTree.parse(report).getroot()
        if root.tag not in ("testsuite", "testsuites"):
            raise ValueError(f"{report}: expected JUnit testsuite XML")
        for suite in root.iter("testsuite"):
            for node in suite.findall("testcase"):
                name = node.get("name")
                suite_name = suite.get("name")
                if not name or not suite_name:
                    raise ValueError(f"{report}: a testcase is missing its suite or name")
                class_name = node.get("classname") or suite_name
                status = "passed"
                if node.find("failure") is not None or node.find("error") is not None:
                    status = "failed"
                elif node.find("skipped") is not None:
                    status = "ignored"
                record_case(cases, case_id(suite_name, target, f"{class_name}#{name}"), status, report)


def cargo_target(line):
    if match := DOC_TARGET.fullmatch(line):
        return "doc-tests", match[1]
    if match := CARGO_TARGET.fullmatch(line):
        suite = "unittests" if match[1] else "integration"
        executable = BUILD_HASH.sub("", Path(match[3]).name)
        return suite, f"{executable} ({match[2]})"
    return None


def rust_status(result):
    if result.startswith("ignored"):
        return "ignored"
    if result.startswith("bench:"):
        return "measured"
    return "passed" if result == "ok" else "failed"


def read_rust(path, cases, standalone=None):
    target = ("libtest", standalone) if standalone else None
    summaries = 0
    expected = None
    counts = Counter()

    def require_summary():
        if target is not None and (expected is not None or not summaries):
            raise ValueError(f"{path}: missing libtest summary for {target[1]}")

    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not standalone and (new_target := cargo_target(line)):
            require_summary()
            target, summaries = new_target, 0
        elif match := RUST_RUN.fullmatch(line):
            if target is None:
                raise ValueError(f"{path}: missing Cargo target header; merge stdout and stderr "
                                 "or supply --rust TARGET LOG for a standalone harness")
            if expected is not None:
                require_summary()
            expected = int(match[1])
            counts.clear()
        elif expected is not None and (match := RUST_CASE.fullmatch(line)):
            status = rust_status(match[2])
            record_case(cases, case_id(*target, match[1]), status, path)
            counts[status] += 1
        elif expected is not None and (match := RUST_SUMMARY.fullmatch(line)):
            totals = tuple(int(value) for value in match.groups())
            if sum(totals) != expected or tuple(counts[status] for status in STATUSES) != totals:
                raise ValueError(f"{path}: case counts for {target[1]} disagree with the summary; "
                                 "capture complete libtest output using --format pretty")
            expected = None
            summaries += 1
    require_summary()
    if not summaries:
        raise ValueError(f"{path}: no libtest summaries found; use --format pretty")


def capture(args):
    has_reports = bool(args.junit or args.cargo or args.rust)
    if args.kind == "process":
        if has_reports or args.process_exit_code is None:
            raise ValueError("process captures require --process-exit-code")
    elif not has_reports or args.process_exit_code is not None:
        raise ValueError("direct and composed captures require --junit, --cargo or --rust")

    if args.output.resolve().is_relative_to(ROOT):
        raise ValueError(f"{args.output}: place snapshots outside the checkout")
    cases = {}
    for target, path in args.junit:
        read_junit(Path(path), target, cases)
    for path in args.cargo:
        read_rust(path, cases)
    for target, path in args.rust:
        read_rust(Path(path), cases, standalone=target)

    snapshot = {
        "schema": 1,
        "revision": args.revision,
        "recipe": args.recipe,
        "kind": args.kind,
        "features": sorted(set(args.feature)),
        "modules": sorted(set(args.module)),
        "projects": sorted(set(args.project)),
        "manifests": [{"path": str(path), "contents": path.read_text(encoding="utf-8")}
                      for path in args.manifest],
        "cases": cases,
    }
    if args.kind == "process":
        snapshot["process_exit_code"] = args.process_exit_code
    args.output.write_text(json.dumps(snapshot, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
                           encoding="utf-8")
    return 0


def unique_pairs(pairs):
    values = {}
    for key, value in pairs:
        if key in values:
            raise ValueError(f"duplicate key {key}")
        values[key] = value
    return values


def read_snapshot(path):
    try:
        snapshot = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_pairs)
        if not isinstance(snapshot, dict) or snapshot.get("schema") != 1:
            raise ValueError("expected schema 1")
        if not snapshot.get("recipe") or snapshot.get("kind") not in KINDS:
            raise ValueError("expected recipe and verification kind")
        cases = snapshot.get("cases")
        if not isinstance(cases, dict) or any(status not in STATUSES for status in cases.values()):
            raise ValueError("expected cases with valid statuses")
        if snapshot["kind"] == "process" and (cases or type(snapshot.get("process_exit_code")) is not int):
            raise ValueError("expected only a process exit code")
        return snapshot
    except ValueError as error:
        raise ValueError(f"{path}: {error}") from error


def compare(args):
    base = read_snapshot(args.base)
    candidate = read_snapshot(args.candidate)
    for field, label in (("recipe", "recipe"), ("kind", "verification kind")):
        if base[field] != candidate[field]:
            raise ValueError(f"{label} differs: {base[field]} vs {candidate[field]}")

    renames = unique_pairs(args.rename)
    for source in renames.keys() - base["cases"].keys():
        raise ValueError(f"rename source not in baseline: {source}")
    matching = {source: renames.get(source, source) for source in base["cases"]}
    if len(set(matching.values())) != len(matching):
        collisions = sorted(target for target, count in Counter(matching.values()).items() if count > 1)
        raise ValueError(f"rename collision at candidate ID(s): {', '.join(collisions)}")

    statuses = {source: candidate["cases"][target] for source, target in matching.items()
                if target in candidate["cases"]}
    missing = missing_cases(base["cases"], statuses)
    process_regression = (base["kind"] == "process" and base["process_exit_code"] == 0
                          and candidate["process_exit_code"] != 0)
    result = {"missing": missing, "process_regression": process_regression}
    if renames:
        result["renames"] = renames
    print(json.dumps(result, ensure_ascii=False))
    return int(bool(missing) or process_regression)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    record = commands.add_parser("capture", help="save a revision and recipe snapshot")
    record.set_defaults(run=capture)
    record.add_argument("--revision", required=True)
    record.add_argument("--recipe", required=True)
    record.add_argument("--kind", choices=KINDS, required=True,
                        help="direct build tests, composed recipe tests, or process-only verification")
    record.add_argument("--output", required=True, type=Path, help="snapshot JSON outside the checkout")
    record.add_argument("--junit", nargs=2, metavar=("TARGET", "XML_OR_DIR"), action="append", default=[],
                        help="Gradle project/task and a JUnit report or TEST-*.xml directory")
    record.add_argument("--cargo", metavar="LOG", type=Path, action="append", default=[],
                        help="cargo test --color never ... -- --format pretty with stdout and stderr merged")
    record.add_argument("--rust", nargs=2, metavar=("TARGET", "LOG"), action="append", default=[],
                        help="standalone libtest target and log captured with --format pretty")
    record.add_argument("--process-exit-code", type=int, help="exit code for a process-only verification")
    record.add_argument("--feature", action="append", default=[], help="resolved feature (repeatable)")
    record.add_argument("--module", action="append", default=[], help="resolved module (repeatable)")
    record.add_argument("--project", action="append", default=[], help="compiled project or crate (repeatable)")
    record.add_argument("--manifest", type=Path, action="append", default=[],
                        help="manifest to embed in the snapshot (repeatable)")

    diff = commands.add_parser("compare", help="check for missing passed cases or process regression",
                               description="Exit 0 for no loss, 1 for a regression, 2 for invalid evidence.")
    diff.set_defaults(run=compare)
    diff.add_argument("base", type=Path)
    diff.add_argument("candidate", type=Path)
    diff.add_argument("--rename", nargs=2, metavar=("OLD_ID", "NEW_ID"), action="append", default=[],
                      help="map one baseline ID to a candidate ID, using keys from the snapshots")
    args = parser.parse_args()
    try:
        return args.run(args)
    except (OSError, ValueError, ElementTree.ParseError) as error:
        print(f"{parser.prog}: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
