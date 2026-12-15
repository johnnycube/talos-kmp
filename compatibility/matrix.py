#!/usr/bin/env python3
"""Rewrites the two generated tables of docs/COMPATIBILITY.md from the committed result files.

Standard library only, like results.py.

  matrix.py            rewrites the tables between their markers in docs/COMPATIBILITY.md
  matrix.py --check    changes nothing; exits with 1 when a committed table is not what the files give

compatibility/versions.json names three kinds of Talos minors:

  "talos"     the supported ones, with their pins. They are columns of the matrix.
  "closed"    plain minors ("1.12") that were supported once. They stay columns, so that the rows of the releases
              tested on them keep their results. No new row is tested on one.
  "preview"   minors with nothing but prereleases, with the pins of one. Never a column: the runs on one stand in the
              second table, which names the prerelease.

The matrix. Its rows are listed in compatibility/rows.json, oldest first, in two kinds:

  {"label": "0.2.0", "version": "0.2.0", "minors": ["1.12", "1.13", "1.14"], "note": "3"}
      a row generated from docs/compatibility/<version>/<minor>.json, the files results.py record writes. "minors" are
      those supported at the release; they never change afterwards. A cell says "tested" only for a file whose verdict
      is tested, that lists tests of which every one passed, with no missing class, whose minor is the column's, whose
      server version is a release of that minor, and whose commit is the same in every file of the row; "failed",
      "incomplete" or "no result" otherwise. "note" is the footnote number the cell carries.
  {"label": "0.1.0", "cells": {"1.12": "expected (?)", ...}}
      a row without committed results: its wording stays as written. A static cell may not say "tested".

A row says nothing of a column outside its own minors: "not supported" for one older than them, "not tested" for one
newer. The last row is the one of the main branch and must name exactly the supported minors.

The runs since the last release. docs/compatibility/next/ holds result files of commits that are in no release, under
any name, one per run. The second table lists them, with the verdict of the file unless its tests say worse. A run on a
prerelease says so there, and which one; one on a release of a minor that is still a preview is an error.

A directory of results that no row names, a row of results without its directory, a file that does not parse, a row's
minor that is no column and a result from a prerelease in the matrix are errors, so a committed result cannot be
forgotten. Nothing here runs a test or reads the network.
"""

import argparse
import json
import re
import sys
from pathlib import Path

BEGIN = "<!-- compatibility matrix: begin -->"
END = "<!-- compatibility matrix: end -->"
NEXT_BEGIN = "<!-- compatibility runs since the last release: begin -->"
NEXT_END = "<!-- compatibility runs since the last release: end -->"
NEXT = "next"
# results.py's verdict for a run that passed on a prerelease.
PRERELEASE = "passed on a prerelease"


class MatrixError(Exception):
    pass


class Versions:
    def __init__(self, path: Path):
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            self.supported = [entry["minor"] for entry in data["talos"]]
            self.closed = list(data.get("closed", []))
            self.previews = [entry["minor"] for entry in data.get("preview", [])]
            releases = {entry["minor"]: entry["version"] for entry in data["talos"]}
            prereleases = {entry["minor"]: entry["version"] for entry in data.get("preview", [])}
            self.columns = self.closed + self.supported
            everyone = self.columns + self.previews
            ordered = sorted(set(everyone), key=numbers)
        except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
            raise MatrixError(f"{path} is not a versions file: {error}") from error
        if everyone != ordered:
            raise MatrixError(f"{path}: closed, supported and preview minors must each be there once, in this order, oldest first")
        for minor, version in releases.items():
            if not re.fullmatch(rf"v{re.escape(minor)}\.\d+", str(version)):
                raise MatrixError(
                    f"{path}: the supported {minor} names {version!r}, which is no release of it; "
                    "a prerelease goes under \"preview\""
                )
        for minor, version in prereleases.items():
            if not re.fullmatch(rf"v{re.escape(minor)}\.\d+-[0-9A-Za-z.-]+", str(version)):
                raise MatrixError(f"{path}: the preview {minor} names {version!r}, which is no prerelease of it")


def numbers(minor: str) -> list[int]:
    return [int(part) for part in minor.split(".")]


def servers(result: dict) -> list[str]:
    """The Talos tags the nodes reported; results.py joins different ones with a space."""
    return str(result.get("server") or "").split()


def is_prerelease(result: dict) -> bool:
    return any("-" in tag for tag in servers(result))


def is_of(result: dict, minor: str) -> bool:
    tags = servers(result)
    return bool(tags) and all(re.fullmatch(rf"v{re.escape(minor)}\.\d+(-[0-9A-Za-z.-]+)?", tag) for tag in tags)


def load(path: Path) -> dict:
    try:
        result = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise MatrixError(f"{path} cannot be read: {error}") from error
    if not isinstance(result, dict):
        raise MatrixError(f"{path} is not a result file")
    return result


def proven(result: dict) -> bool:
    """A file proves "tested" only when it lists tests, every one passed, and no expected class is missing."""
    tests = result.get("tests")
    return (
        isinstance(tests, list)
        and bool(tests)
        and all(isinstance(t, dict) and t.get("result") == "passed" for t in tests)
        and not result.get("missingClasses")
    )


def generated_row(row: dict, results: Path) -> dict[str, str]:
    version, minors = row["version"], row["minors"]
    directory = results / version
    if not directory.is_dir():
        raise MatrixError(f"row {row['label']}: {directory} does not exist")
    loaded = {minor: load(directory / f"{minor}.json") for minor in minors if (directory / f"{minor}.json").is_file()}
    unknown = sorted(p.stem for p in directory.glob("*.json") if p.stem not in minors)
    if unknown:
        raise MatrixError(f"{directory} has result files of minors that the row does not name: {', '.join(unknown)}")
    commits = {result.get("commit") for result in loaded.values()}
    if len(commits) > 1:
        raise MatrixError(f"{directory}: the files name more than one library commit: {sorted(map(str, commits))}")
    note = f" ({row['note']})" if row.get("note") else ""
    cells = {}
    for minor in minors:
        result = loaded.get(minor)
        if result is None:
            cells[minor] = f"no result{note}"
        elif result.get("minor") != minor:
            raise MatrixError(f"{directory / (minor + '.json')} is of minor {result.get('minor')}")
        elif is_prerelease(result):
            raise MatrixError(f"{directory / (minor + '.json')} is of the prerelease {result['server']}, which proves no minor")
        elif result.get("verdict") != "tested":
            cells[minor] = f"{result.get('verdict', 'failed')}{note}"
        elif not proven(result):
            # The verdict field alone is not trusted: the tests themselves must show it.
            cells[minor] = f"failed{note}"
        elif not is_of(result, minor):
            raise MatrixError(f"{directory / (minor + '.json')}: the server reported {result.get('server')!r}, not {minor}")
        elif not result.get("commit"):
            raise MatrixError(f"{directory / (minor + '.json')} names no library commit")
        else:
            cells[minor] = f"tested{note}"
    return cells


def static_row(row: dict) -> dict[str, str]:
    cells = {minor: str(cell) for minor, cell in row["cells"].items()}
    for minor, cell in cells.items():
        # Without the markup: "**tested**" and "<b>tested</b>" read as "tested" in the table too.
        words = re.findall(r"[a-z]+", re.sub(r"<[^>]*>", " ", cell.lower()))
        if words[:1] == ["tested"]:
            raise MatrixError(f"row {row['label']}: the cell of {minor} says tested; only result files may say that")
    return cells


def minors_of(row: dict, columns: list[str]) -> list[str]:
    """The minors a row speaks of: neighbouring columns, so that a forgotten one is an error."""
    named = row.get("minors") if "version" in row else row.get("cells")
    if not isinstance(named, (list, dict)) or not named:
        raise MatrixError(f"row {row['label']}: it names no minors")
    stray = [minor for minor in named if minor not in columns]
    if stray:
        raise MatrixError(f"row {row['label']}: {', '.join(stray)} is no column; a minor that left the window goes under \"closed\"")
    first, last = (pick(columns.index(minor) for minor in named) for pick in (min, max))
    if sorted(named, key=numbers) != columns[first : last + 1]:
        raise MatrixError(f"row {row['label']}: its minors must follow each other without a gap: {columns[first : last + 1]}")
    return columns[first : last + 1]


def table(rows_file: Path, versions_file: Path, results: Path) -> str:
    versions = Versions(versions_file)
    columns = versions.columns
    try:
        spec = json.loads(rows_file.read_text(encoding="utf-8"))
        rows, older = spec["rows"], spec["older"]
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise MatrixError(f"{rows_file} is not a rows file: {error}") from error
    named = {row.get("version") for row in rows if "version" in row}
    stray = sorted(p.name for p in results.glob("*") if p.is_dir() and p.name not in named | {NEXT})
    if stray:
        raise MatrixError(f"results of {', '.join(stray)} are committed but no row names them")
    if not rows or minors_of(rows[-1], columns) != versions.supported:
        raise MatrixError(f"the last row of {rows_file} must name exactly the supported minors {versions.supported}")
    lines = [
        BEGIN,
        "| talos-kmp | older | " + " | ".join(columns) + " |",
        "| --- | --- | " + " | ".join("---" for _ in columns) + " |",
    ]
    for row in rows:
        own = minors_of(row, columns)
        cells = generated_row(row, results) if "version" in row else static_row(row)
        shown = [
            cells[minor] if minor in own else older if numbers(minor) < numbers(own[0]) else "not tested"
            for minor in columns
        ]
        lines.append(f"| {row['label']} | {older} | " + " | ".join(shown) + " |")
    lines.append(END)
    return "\n".join(lines)


def next_table(versions_file: Path, results: Path) -> str:
    """The runs of commits that are in no release. The word "tested" belongs to the matrix and is not used here."""
    versions = Versions(versions_file)
    runs = []
    for path in sorted((results / NEXT).glob("*.json")):
        result = load(path)
        minor = result.get("minor")
        if minor not in versions.supported + versions.previews:
            raise MatrixError(f"{path} is of minor {minor}, which is neither supported nor a preview")
        if not is_of(result, minor):
            raise MatrixError(f"{path}: the server reported {result.get('server')!r}, not {minor}")
        if not result.get("commit"):
            raise MatrixError(f"{path} names no library commit")
        prerelease = is_prerelease(result)
        if minor in versions.previews and not prerelease:
            raise MatrixError(
                f"{path}: {result['server']} is a release of {minor}, which versions.json still has as a preview; "
                "move its pins to \"talos\" first (docs/COMPATIBILITY.md, \"Moving the window\")"
            )
        tests = result.get("tests") or []
        passed = sum(1 for test in tests if test.get("result") == "passed")
        verdict = str(result.get("verdict", "failed"))
        if verdict not in ("tested", PRERELEASE):
            outcome = verdict
        elif not proven(result):
            # As in the matrix: the verdict alone is not trusted.
            outcome = "failed"
        else:
            outcome = f"passed on the prerelease {result['server']}" if prerelease else "passed"
        kind = "**preview**, a prerelease" if prerelease else "supported"
        # Supported minors first, then by role.
        runs.append((
            (minor in versions.previews, numbers(minor), result["server"], str(result.get("role")), path.name),
            f"| `{result['server']}` | {kind} | `{result.get('role', '?')}` | `{result['commit'][:7]}` "
            f"| {result.get('runner', '?')} | {passed} of {len(tests)} | {outcome} |",
        ))
    lines = [NEXT_BEGIN]
    if runs:
        lines += [
            "| Talos | Kind | Role | Library commit | Ran on | Tests passed | Result |",
            "| --- | --- | --- | --- | --- | --- | --- |",
            *(line for _, line in sorted(runs)),
        ]
    else:
        lines.append("None since the last release.")
    return "\n".join([*lines, NEXT_END])


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="change nothing; exit 1 when the committed table differs")
    parser.add_argument("--doc", default="docs/COMPATIBILITY.md")
    parser.add_argument("--rows", default="compatibility/rows.json")
    parser.add_argument("--versions", default="compatibility/versions.json")
    parser.add_argument("--results", default="docs/compatibility")
    args = parser.parse_args(argv)

    doc = Path(args.doc)
    versions, results = Path(args.versions), Path(args.results)
    try:
        tables = [
            (BEGIN, END, table(Path(args.rows), versions, results)),
            (NEXT_BEGIN, NEXT_END, next_table(versions, results)),
        ]
        text = doc.read_text(encoding="utf-8")
    except (MatrixError, OSError) as error:
        print(f"matrix.py: {error}", file=sys.stderr)
        return 2
    changed = []
    for begin, end_marker, expected in tables:
        start, end = text.find(begin), text.find(end_marker)
        if start < 0 or end < start:
            print(f"matrix.py: the markers {begin} and {end_marker} are missing from {doc}", file=sys.stderr)
            return 2
        end += len(end_marker)
        if text[start:end] != expected:
            changed.append(expected)
            text = text[:start] + expected + text[end:]
    if not changed:
        print(f"{doc}: the tables are as the result files give them")
        return 0
    if args.check:
        print(f"{doc}: a table differs from the result files. It should read:\n\n" + "\n\n".join(changed) + "\n", file=sys.stderr)
        print("Run `python3 compatibility/matrix.py` to rewrite it.", file=sys.stderr)
        return 1
    doc.write_text(text, encoding="utf-8")
    print(f"{doc}: {len(changed)} of 2 tables rewritten")
    return 0


if __name__ == "__main__":
    sys.exit(main())
