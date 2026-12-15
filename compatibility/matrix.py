#!/usr/bin/env python3
"""Rewrites the matrix of docs/COMPATIBILITY.md from the result files committed for each release.

Standard library only, like results.py.

  matrix.py            rewrites the table between the two markers in docs/COMPATIBILITY.md
  matrix.py --check    changes nothing; exits with 1 when the committed table is not what the files give

The columns are the minors of compatibility/versions.json. The rows are listed in compatibility/rows.json, oldest
first, in two kinds:

  {"label": "0.2.0", "version": "0.2.0", "note": "3"}
      a row generated from docs/compatibility/<version>/<minor>.json, the files results.py record writes. A cell says
      "tested" only for a file whose verdict is tested, that lists tests of which every one passed, with no missing
      class, whose minor is the column's, whose server version is of that minor, and whose commit is the same in
      every file of the row; "failed", "incomplete" or "no result" otherwise. A static cell may not say "tested".
      "note" is the footnote number the cell carries.
  {"label": "0.1.0", "cells": {"1.12": "expected (?)", ...}}
      a row of a version without committed results: its wording stays as written, one cell per minor.

A directory of results that no row names, a row of results without its directory, a file that does not parse and a
static row that misses a minor are errors, so a committed result cannot be forgotten. Nothing here runs a test or
reads the network.
"""

import argparse
import json
import sys
from pathlib import Path

BEGIN = "<!-- compatibility matrix: begin -->"
END = "<!-- compatibility matrix: end -->"


class MatrixError(Exception):
    pass


def minors_of(versions: Path) -> list[str]:
    try:
        entries = json.loads(versions.read_text(encoding="utf-8"))["talos"]
        return [entry["minor"] for entry in entries]
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise MatrixError(f"{versions} is not a versions file: {error}") from error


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


def generated_row(row: dict, minors: list[str], results: Path) -> list[str]:
    version = row["version"]
    directory = results / version
    if not directory.is_dir():
        raise MatrixError(f"row {row['label']}: {directory} does not exist")
    loaded = {minor: load(directory / f"{minor}.json") for minor in minors if (directory / f"{minor}.json").is_file()}
    unknown = sorted(p.stem for p in directory.glob("*.json") if p.stem not in minors)
    if unknown:
        raise MatrixError(f"{directory} has result files of minors that are not in versions.json: {', '.join(unknown)}")
    commits = {result.get("commit") for result in loaded.values()}
    if len(commits) > 1:
        raise MatrixError(f"{directory}: the files name more than one library commit: {sorted(map(str, commits))}")
    note = f" ({row['note']})" if row.get("note") else ""
    cells = []
    for minor in minors:
        result = loaded.get(minor)
        if result is None:
            cells.append(f"no result{note}")
        elif result.get("minor") != minor:
            raise MatrixError(f"{directory / (minor + '.json')} is of minor {result.get('minor')}")
        elif result.get("verdict") != "tested":
            cells.append(f"{result.get('verdict', 'failed')}{note}")
        elif not proven(result):
            # The verdict field alone is not trusted: the tests themselves must show it.
            cells.append(f"failed{note}")
        elif not str(result.get("server", "")).startswith(f"v{minor}."):
            raise MatrixError(f"{directory / (minor + '.json')}: the server reported {result.get('server')!r}, not {minor}")
        elif not result.get("commit"):
            raise MatrixError(f"{directory / (minor + '.json')} names no library commit")
        else:
            cells.append(f"tested{note}")
    return cells


def static_row(row: dict, minors: list[str]) -> list[str]:
    cells = row.get("cells")
    if not isinstance(cells, dict) or sorted(cells) != sorted(minors):
        raise MatrixError(f"row {row['label']}: its cells must name exactly the minors {minors}")
    for minor, cell in cells.items():
        if str(cell).strip().lower().startswith("tested"):
            raise MatrixError(f"row {row['label']}: the cell of {minor} says tested; only result files may say that")
    return [str(cells[minor]) for minor in minors]


def table(rows_file: Path, versions: Path, results: Path) -> str:
    minors = minors_of(versions)
    try:
        spec = json.loads(rows_file.read_text(encoding="utf-8"))
        rows, older = spec["rows"], spec["older"]
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise MatrixError(f"{rows_file} is not a rows file: {error}") from error
    named = {row.get("version") for row in rows if "version" in row}
    stray = sorted(p.name for p in results.glob("*") if p.is_dir() and p.name not in named)
    if stray:
        raise MatrixError(f"results of {', '.join(stray)} are committed but no row names them")
    lines = [
        BEGIN,
        "| talos-kmp | older | " + " | ".join(minors) + " |",
        "| --- | --- | " + " | ".join("---" for _ in minors) + " |",
    ]
    for row in rows:
        cells = generated_row(row, minors, results) if "version" in row else static_row(row, minors)
        lines.append(f"| {row['label']} | {older} | " + " | ".join(cells) + " |")
    lines.append(END)
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="change nothing; exit 1 when the committed table differs")
    parser.add_argument("--doc", default="docs/COMPATIBILITY.md")
    parser.add_argument("--rows", default="compatibility/rows.json")
    parser.add_argument("--versions", default="compatibility/versions.json")
    parser.add_argument("--results", default="docs/compatibility")
    args = parser.parse_args(argv)

    doc = Path(args.doc)
    try:
        expected = table(Path(args.rows), Path(args.versions), Path(args.results))
        text = doc.read_text(encoding="utf-8")
    except (MatrixError, OSError) as error:
        print(f"matrix.py: {error}", file=sys.stderr)
        return 2
    start, end = text.find(BEGIN), text.find(END)
    if start < 0 or end < start:
        print(f"matrix.py: the markers {BEGIN} and {END} are missing from {doc}", file=sys.stderr)
        return 2
    current = text[start : end + len(END)]
    if current == expected:
        print(f"{doc}: the matrix is as the result files give it")
        return 0
    if args.check:
        print(f"{doc}: the matrix differs from the result files. It should read:\n\n{expected}\n", file=sys.stderr)
        print("Run `python3 compatibility/matrix.py` to rewrite it.", file=sys.stderr)
        return 1
    doc.write_text(text[:start] + expected + text[end + len(END) :], encoding="utf-8")
    print(f"{doc}: the matrix is rewritten")
    return 0


if __name__ == "__main__":
    sys.exit(main())
