"""Self-test of matrix.py and of the runner fact of results.py: python3 -B -m unittest discover -s compatibility."""

import contextlib
import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import matrix
import results

MINORS = ["1.12", "1.13"]


def result(minor, **changes):
    base = {"minor": minor, "attempt": 1, "commit": "abc", "server": f"v{minor}.1", "verdict": "tested",
            "missingClasses": [], "tests": []}
    return {**base, **changes}


class MatrixTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.root = Path(self.dir.name)
        self.addCleanup(self.dir.cleanup)
        self.versions = self.root / "versions.json"
        self.versions.write_text(json.dumps({"talos": [{"minor": m} for m in MINORS]}))
        self.results = self.root / "results"
        self.results.mkdir()
        self.rows = self.root / "rows.json"
        self.doc = self.root / "doc.md"
        self.doc.write_text(f"head\n{matrix.BEGIN}\nold\n{matrix.END}\ntail\n")
        self.set_rows([
            {"label": "0.1.0", "cells": {"1.12": "expected (?)", "1.13": "expected (1)"}},
            {"label": "0.2.0", "version": "0.2.0", "note": "3"},
        ])

    def set_rows(self, rows):
        self.rows.write_text(json.dumps({"older": "not supported", "rows": rows}))

    def put(self, version, minor, data):
        (self.results / version).mkdir(exist_ok=True)
        (self.results / version / f"{minor}.json").write_text(json.dumps(data))

    def put_all(self):
        for minor in MINORS:
            self.put("0.2.0", minor, result(minor))

    def run_main(self, *extra):
        args = ["--doc", str(self.doc), "--rows", str(self.rows), "--versions", str(self.versions),
                "--results", str(self.results), *extra]
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            return matrix.main(args)

    def table(self):
        return matrix.table(self.rows, self.versions, self.results)

    def test_rewrites_and_then_checks_clean(self):
        self.put_all()
        self.assertEqual(1, self.run_main("--check"))
        self.assertEqual(0, self.run_main())
        self.assertEqual(0, self.run_main("--check"))
        text = self.doc.read_text()
        self.assertTrue(text.startswith("head\n") and text.endswith("tail\n"))
        self.assertIn("| 0.1.0 | not supported | expected (?) | expected (1) |", text)
        self.assertIn("| 0.2.0 | not supported | tested (3) | tested (3) |", text)

    def test_check_changes_nothing(self):
        self.put_all()
        before = self.doc.read_text()
        self.run_main("--check")
        self.assertEqual(before, self.doc.read_text())

    def test_a_hand_edit_fails_the_check(self):
        self.put_all()
        self.run_main()
        self.doc.write_text(self.doc.read_text().replace("tested (3) | tested (3)", "tested (3) | expected"))
        self.assertEqual(1, self.run_main("--check"))

    def test_verdicts_other_than_tested(self):
        self.put("0.2.0", "1.12", result("1.12", verdict="failed"))
        self.put("0.2.0", "1.13", result("1.13", verdict="incomplete"))
        self.assertIn("| failed (3) | incomplete (3) |", self.table())

    def test_missing_file_is_no_result(self):
        self.put("0.2.0", "1.12", result("1.12"))
        self.assertIn("| tested (3) | no result (3) |", self.table())

    def test_errors(self):
        self.put_all()
        self.put("0.2.0", "1.13", result("1.13", commit="other"))
        with self.assertRaisesRegex(matrix.MatrixError, "more than one library commit"):
            self.table()
        self.put("0.2.0", "1.13", result("1.13", server="v1.12.3"))
        with self.assertRaisesRegex(matrix.MatrixError, "server reported"):
            self.table()
        self.put("0.2.0", "1.13", result("1.12"))
        with self.assertRaisesRegex(matrix.MatrixError, "is of minor 1.12"):
            self.table()

    def test_stray_results_and_missing_directory(self):
        self.put_all()
        self.put("0.3.0", "1.12", result("1.12"))
        with self.assertRaisesRegex(matrix.MatrixError, "no row names them"):
            self.table()
        self.set_rows([{"label": "0.2.0", "version": "0.2.0"}, {"label": "0.3.0", "version": "0.3.0"},
                       {"label": "0.9.0", "version": "0.9.0"}])
        with self.assertRaisesRegex(matrix.MatrixError, "does not exist"):
            self.table()

    def test_static_row_must_name_every_minor(self):
        self.set_rows([{"label": "0.1.0", "cells": {"1.12": "expected"}}])
        with self.assertRaisesRegex(matrix.MatrixError, "exactly the minors"):
            self.table()

    def test_missing_markers_and_broken_file(self):
        self.put_all()
        self.doc.write_text("nothing\n")
        self.assertEqual(2, self.run_main())
        (self.results / "0.2.0" / "1.12.json").write_text("{")
        self.assertEqual(2, self.run_main())


class RunnerFactTest(unittest.TestCase):
    def record(self, env):
        with tempfile.TemporaryDirectory() as tmp:
            report = Path(tmp) / "TEST-X.xml"
            report.write_text('<testsuite><testcase classname="a.LiveTalosTest" name="t" time="1"/></testsuite>')
            out = Path(tmp) / "out" / "1.12.json"
            argv = ["record", "--minor", "1.12", "--out", str(out), "--expect", "LiveTalosTest", tmp]
            with mock.patch.dict(os.environ, env, clear=True), mock.patch("sys.argv", ["results.py", *argv]), \
                    contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(0, results.main())
            return json.loads(out.read_text())

    def test_runner_is_local_unless_github(self):
        self.assertEqual("local", self.record({})["runner"])
        self.assertEqual("github-actions", self.record({"GITHUB_ACTIONS": "true"})["runner"])


if __name__ == "__main__":
    unittest.main()
