#!/usr/bin/env python3
"""Records the result of a live run against one minor, and sums up the results of all minors.

Standard library only; the compatibility workflow runs it on the runner's python3.

  results.py record --minor 1.14 --out build/compatibility/1.14.json --expect LiveTalosTest \
      --set server=v1.14.7 --set commit=abc123 <directory with JUnit XML files> ...
  results.py summary --results <directory that holds the files of record> 1.12 1.13 1.14

record writes one JSON file per minor: the facts given with --set (library commit, tool versions, the server's own
version) and every test case with passed, failed or skipped. It prints a Markdown table of the tests and exits with
1 unless every expected test class ran and every test passed: a skipped test never counts as tested.

summary prints a Markdown table with one row per minor and exits with 1 unless every minor was tested. A file
whose minor or commit (with --commit) is not the one asked for counts as failed.

Both print to standard output and, when GITHUB_STEP_SUMMARY is set, append the same text to the job summary.
"""

import argparse
import json
import os
import sys
import xml.etree.ElementTree as ElementTree
from pathlib import Path


def emit(text: str) -> None:
    print(text)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")


def cases(directories: list[str]) -> list[dict]:
    found = []
    for directory in directories:
        for path in sorted(Path(directory).glob("TEST-*.xml")):
            for case in ElementTree.parse(path).getroot().iter("testcase"):
                if case.find("failure") is not None or case.find("error") is not None:
                    result = "failed"
                elif case.find("skipped") is not None:
                    result = "skipped"
                else:
                    result = "passed"
                found.append(
                    {
                        "class": case.get("classname", "").rsplit(".", 1)[-1],
                        "name": case.get("name", "").removesuffix("[jvm]"),
                        "result": result,
                        "seconds": float(case.get("time") or 0),
                    }
                )
    return found


def verdict(tests: list[dict], missing: list[str]) -> str:
    if missing or not tests or any(t["result"] == "failed" for t in tests):
        return "failed"
    if any(t["result"] == "skipped" for t in tests):
        return "incomplete"
    return "tested"


def record(args: argparse.Namespace) -> int:
    facts = dict(item.split("=", 1) for item in args.set)
    tests = cases(args.directories)
    missing = sorted(set(args.expect) - {t["class"] for t in tests})
    result = {"minor": args.minor, **facts, "verdict": verdict(tests, missing), "missingClasses": missing, "tests": tests}
    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")

    lines = [f"### {args.minor}: {result['verdict']}", ""]
    lines += [f"- {key}: `{value}`" for key, value in facts.items()]
    lines += [f"- missing test class: `{name}`" for name in missing]
    lines += ["", "| Test class | Test | Result | Seconds |", "| --- | --- | --- | --- |"]
    lines += [f"| {t['class']} | {t['name']} | {t['result']} | {t['seconds']:.1f} |" for t in tests]
    emit("\n".join(lines))
    return 0 if result["verdict"] == "tested" else 1


def summary(args: argparse.Namespace) -> int:
    lines = [
        f"## {args.title}",
        "",
        "| Minor | Server | Passed | Failed | Skipped | Result |",
        "| --- | --- | --- | --- | --- | --- |",
    ]
    all_tested = True
    for minor in args.minors:
        # A downloaded artifact keeps the paths of the job, so the file of a minor is searched for.
        path = next(Path(args.results).rglob(f"{minor}.json"), None)
        if path is None:
            lines.append(f"| {minor} | | | | | no result: the job stopped before its tests ran |")
            all_tested = False
            continue
        result = json.loads(path.read_text(encoding="utf-8"))
        count = {state: sum(1 for t in result["tests"] if t["result"] == state) for state in ("passed", "failed", "skipped")}
        verdict = result["verdict"]
        # A file of another minor or another commit says nothing about this run.
        if result.get("minor") != minor:
            verdict = f"failed: the file is of minor {result.get('minor')}"
        elif args.commit and result.get("commit") != args.commit:
            verdict = f"failed: the file is of commit {result.get('commit')}"
        all_tested = all_tested and verdict == "tested"
        lines.append(
            f"| {minor} | `{result.get('server', '?')}` | {count['passed']} | {count['failed']} | {count['skipped']} "
            f"| {verdict} |"
        )
    lines += ["", f"Library commit `{args.commit}`." if args.commit else ""]
    emit("\n".join(lines).rstrip())
    return 0 if all_tested else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)

    rec = commands.add_parser("record")
    rec.add_argument("--minor", required=True)
    rec.add_argument("--out", required=True)
    rec.add_argument("--expect", action="append", default=[], help="a test class that must have run")
    rec.add_argument("--set", action="append", default=[], help="key=value, a fact of the run")
    rec.add_argument("directories", nargs="+")

    summ = commands.add_parser("summary")
    summ.add_argument("--results", required=True)
    summ.add_argument("--title", default="Compatibility")
    summ.add_argument("--commit", default="")
    summ.add_argument("minors", nargs="+")

    args = parser.parse_args()
    return record(args) if args.command == "record" else summary(args)


if __name__ == "__main__":
    sys.exit(main())
