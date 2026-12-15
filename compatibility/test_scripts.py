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
            "missingClasses": [],
            "tests": [{"class": "LiveTalosTest", "name": "t", "result": "passed", "seconds": 1.0}]}
    return {**base, **changes}


class MatrixCase(unittest.TestCase):
    """A versions file, rows, results and a document in a directory of their own."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.root = Path(self.dir.name)
        self.addCleanup(self.dir.cleanup)
        self.versions = self.root / "versions.json"
        self.versions.write_text(json.dumps({"talos": [{"minor": m, "version": f"v{m}.1"} for m in MINORS]}))
        self.results = self.root / "results"
        self.results.mkdir()
        self.rows = self.root / "rows.json"
        self.doc = self.root / "doc.md"
        self.doc.write_text(f"head\n{matrix.BEGIN}\nold\n{matrix.END}\n{matrix.NEXT_BEGIN}\n{matrix.NEXT_END}\ntail\n")
        self.set_rows([
            {"label": "0.1.0", "cells": {"1.12": "expected (?)", "1.13": "expected (1)"}},
            {"label": "0.2.0", "version": "0.2.0", "minors": MINORS, "note": "3"},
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


class MatrixTest(MatrixCase):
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
        self.set_rows([{"label": v, "version": v, "minors": MINORS} for v in ("0.2.0", "0.3.0", "0.9.0")])
        with self.assertRaisesRegex(matrix.MatrixError, "does not exist"):
            self.table()

    def test_a_file_must_show_what_its_verdict_says(self):
        broken = {
            "a failed test": {"tests": [{"result": "passed"}, {"result": "failed"}]},
            "a skipped test": {"tests": [{"result": "passed"}, {"result": "skipped"}]},
            "no tests": {"tests": []},
            "a missing class": {"missingClasses": ["LiveTalosTest"]},
        }
        for name, change in broken.items():
            with self.subTest(name):
                self.put("0.2.0", "1.12", result("1.12", **change))
                self.put("0.2.0", "1.13", result("1.13"))
                self.assertIn("| failed (3) | tested (3) |", self.table())

    def test_a_static_cell_cannot_say_tested(self):
        for cell in ("tested (8)", "Tested", " tested", "**tested** (8)", "`tested`", "<b>Tested</b>", "_**tested**_"):
            with self.subTest(cell):
                self.set_rows([{"label": "0.4.0", "cells": {"1.12": "expected", "1.13": cell}}])
                with self.assertRaisesRegex(matrix.MatrixError, "only result files may say that"):
                    self.table()

    def test_a_file_names_its_commit(self):
        self.put("0.2.0", "1.12", result("1.12", commit=""))
        self.put("0.2.0", "1.13", result("1.13", commit=""))
        with self.assertRaisesRegex(matrix.MatrixError, "names no library commit"):
            self.table()

    def test_a_minor_outside_versions_json(self):
        self.put_all()
        self.put("0.2.0", "1.99", result("1.99"))
        with self.assertRaisesRegex(matrix.MatrixError, "the row does not name: 1.99"):
            self.table()

    def test_the_server_is_of_the_minor_not_of_a_longer_one(self):
        # "v1.1" is a prefix of "v1.12.3" as text, but 1.12 is another minor than 1.1.
        self.versions.write_text(json.dumps({"talos": [{"minor": "1.1", "version": "v1.1.1"}]}))
        self.set_rows([{"label": "0.2.0", "version": "0.2.0", "minors": ["1.1"]}])
        self.put("0.2.0", "1.1", result("1.1", server="v1.12.3"))
        with self.assertRaisesRegex(matrix.MatrixError, "server reported"):
            self.table()

    def test_static_row_must_name_every_minor(self):
        self.set_rows([{"label": "0.1.0", "cells": {"1.12": "expected"}}])
        with self.assertRaisesRegex(matrix.MatrixError, "last row .* exactly the supported minors"):
            self.table()

    def test_missing_markers_and_broken_file(self):
        self.put_all()
        self.doc.write_text("nothing\n")
        self.assertEqual(2, self.run_main())
        (self.results / "0.2.0" / "1.12.json").write_text("{")
        self.assertEqual(2, self.run_main())


class MovedCase(MatrixCase):
    """A made-up move of the window: 2.1 to 2.3 becomes 2.2 to 2.4, with 2.4 a preview before it."""

    def setUp(self):
        super().setUp()
        self.window(["2.1", "2.2", "2.3"], preview=[("2.4", "v2.4.0-rc.0")])
        self.before = [
            {"label": "0.1.0", "cells": {"2.1": "expected (?)", "2.2": "expected (?)", "2.3": "expected (1)"}},
            {"label": "0.2.0", "version": "0.2.0", "minors": ["2.1", "2.2", "2.3"], "note": "3"},
        ]
        self.set_rows([*self.before, {"label": "next", "cells": {m: "expected" for m in ("2.1", "2.2", "2.3")}}])
        for minor in ("2.1", "2.2", "2.3"):
            self.put("0.2.0", minor, result(minor))

    def window(self, talos, closed=(), preview=()):
        self.versions.write_text(json.dumps({
            "talos": [{"minor": m, "version": f"v{m}.1"} for m in talos], "closed": list(closed),
            "preview": [{"minor": m, "version": v} for m, v in preview],
        }))

    def move(self, *released):
        """What docs/COMPATIBILITY.md, "Moving the window", asks for: pins, the last row, the new release's row."""
        self.window(["2.2", "2.3", "2.4"], closed=["2.1"])
        self.set_rows([*self.before, *released, {"label": "next", "cells": {m: "expected" for m in ("2.2", "2.3", "2.4")}}])


class MovedWindowTest(MovedCase):
    def test_a_preview_is_no_column(self):
        self.assertIn("| talos-kmp | older | 2.1 | 2.2 | 2.3 |\n", self.table())

    def test_the_results_of_the_closed_minor_stay(self):
        self.move()
        table = self.table()
        self.assertIn("| talos-kmp | older | 2.1 | 2.2 | 2.3 | 2.4 |\n", table)
        self.assertIn("| 0.1.0 | not supported | expected (?) | expected (?) | expected (1) | not tested |", table)
        self.assertIn("| 0.2.0 | not supported | tested (3) | tested (3) | tested (3) | not tested |", table)
        self.assertIn("| next | not supported | not supported | expected | expected | expected |", table)

    def test_a_release_after_the_move(self):
        self.move({"label": "0.3.0", "version": "0.3.0", "minors": ["2.2", "2.3", "2.4"], "note": "5"})
        for minor in ("2.2", "2.3", "2.4"):
            self.put("0.3.0", minor, result(minor))
        self.assertIn("| 0.3.0 | not supported | not supported | tested (5) | tested (5) | tested (5) |", self.table())

    def test_a_lost_result_of_the_closed_minor_is_not_hidden(self):
        self.move()
        (self.results / "0.2.0" / "2.1.json").unlink()
        self.assertIn("| 0.2.0 | not supported | no result (3) | tested (3) |", self.table())

    def test_a_dropped_minor_must_be_closed(self):
        self.move()
        self.window(["2.2", "2.3", "2.4"])
        with self.assertRaisesRegex(matrix.MatrixError, "2.1 .*closed"):
            self.table()

    def test_the_last_row_follows_the_window(self):
        self.window(["2.2", "2.3", "2.4"], closed=["2.1"])
        with self.assertRaisesRegex(matrix.MatrixError, "last row .* exactly the supported minors"):
            self.table()

    def test_a_row_without_a_gap(self):
        self.set_rows([{"label": "0.1.0", "cells": {"2.1": "expected", "2.3": "expected"}}, self.before[1]])
        with self.assertRaisesRegex(matrix.MatrixError, "without a gap"):
            self.table()

    def test_a_generated_row_names_its_minors(self):
        self.set_rows([{"label": "0.2.0", "version": "0.2.0"}])
        with self.assertRaisesRegex(matrix.MatrixError, "minors"):
            self.table()

    def test_a_minor_has_one_place_in_versions_json(self):
        for closed, preview in ((["2.2"], []), (["2.9"], []), ([], [("2.3", "v2.3.0-rc.1")]), ([], [("2.0", "v2.0.0-rc.1")])):
            with self.subTest(closed=closed, preview=preview):
                self.window(["2.1", "2.2", "2.3"], closed, preview)
                with self.assertRaises(matrix.MatrixError):
                    self.table()

    def test_a_preview_names_a_prerelease(self):
        self.window(["2.1", "2.2", "2.3"], preview=[("2.4", "v2.4.0")])
        with self.assertRaisesRegex(matrix.MatrixError, "prerelease"):
            self.table()

    def test_a_supported_minor_names_a_release(self):
        for version in ("v2.3.0-rc.0", "v2.2.1", "2.3.1", None):
            with self.subTest(version):
                data = json.loads(self.versions.read_text())
                data["talos"][-1]["version"] = version
                self.versions.write_text(json.dumps(data))
                with self.assertRaisesRegex(matrix.MatrixError, "supported 2.3 names .* no release of it"):
                    self.table()

    def test_a_prerelease_never_fills_a_cell(self):
        self.move({"label": "0.3.0", "version": "0.3.0", "minors": ["2.2", "2.3", "2.4"]})
        for minor in ("2.2", "2.3"):
            self.put("0.3.0", minor, result(minor))
        for changes in ({"server": "v2.4.0-rc.0"}, {"server": "v2.4.0 v2.4.0-rc.0"}, {"verdict": "passed on a prerelease"}):
            with self.subTest(changes):
                self.put("0.3.0", "2.4", result("2.4", **{"server": "v2.4.0-rc.0", **changes}))
                with self.assertRaisesRegex(matrix.MatrixError, "prerelease"):
                    self.table()


class NextRunsTest(MovedCase):
    """The second table: runs of commits that are in no release, a prerelease's among them."""

    def runs(self):
        return matrix.next_table(self.versions, self.results)

    def test_none(self):
        self.assertIn("None since the last release.", self.runs())

    def test_a_prerelease_says_which_and_never_tested(self):
        self.put("next", "v2.4.0-rc.0-reader", result("2.4", server="v2.4.0-rc.0", role="os:reader", runner="local",
                                                      commit="0123456789abcdef", verdict="passed on a prerelease"))
        self.put("next", "v2.3.1-reader", result("2.3", role="os:reader", runner="local", commit="0123456789abcdef"))
        lines = self.runs().splitlines()
        self.assertIn("| `v2.3.1` | supported | `os:reader` | `0123456` | local | 1 of 1 | passed |", lines)
        self.assertIn(
            "| `v2.4.0-rc.0` | **preview**, a prerelease | `os:reader` | `0123456` | local | 1 of 1 | passed on the prerelease v2.4.0-rc.0 |",
            lines)
        self.assertNotIn("tested", self.runs())
        self.table()  # the directory is no stray release

    def test_a_failed_run_says_so(self):
        self.put("next", "v2.4.0-rc.0-reader", result("2.4", server="v2.4.0-rc.0", tests=[{"result": "passed"}, {"result": "failed"}]))
        self.assertIn("| 1 of 2 | failed |", self.runs())

    def test_the_verdict_of_the_file_counts(self):
        """As in the matrix: every test passed, but results.py said no."""
        for server, minor in (("v2.4.0-rc.0", "2.4"), ("v2.3.1", "2.3")):
            for verdict in ("failed", "incomplete"):
                with self.subTest(server=server, verdict=verdict):
                    self.put("next", "x", result(minor, server=server, verdict=verdict))
                    self.assertIn(f"| 1 of 1 | {verdict} |", self.runs())

    def test_a_release_of_a_preview_asks_for_the_move_first(self):
        self.put("next", "v2.4.0-reader", result("2.4", server="v2.4.0"))
        with self.assertRaisesRegex(matrix.MatrixError, 'v2.4.0 is a release of 2.4.* move its pins to "talos" first'):
            self.runs()
        self.move()
        self.put("next", "v2.4.0-reader", result("2.4", server="v2.4.0"))
        self.assertIn("| `v2.4.0` | supported |", self.runs())

    def test_a_run_of_an_unknown_minor_or_without_its_facts(self):
        for data in (result("2.9"), result("2.4", server="v2.3.1"), result("2.3", commit=""), result("2.3", server="")):
            with self.subTest(data):
                self.put("next", "x", data)
                with self.assertRaises(matrix.MatrixError):
                    self.runs()

    def test_both_tables_are_rewritten_and_checked(self):
        self.doc.write_text(f"{matrix.BEGIN}\n{matrix.END}\nbetween\n{matrix.NEXT_BEGIN}\n{matrix.NEXT_END}\ntail\n")
        self.put("next", "v2.3.1-reader", result("2.3"))
        self.assertEqual(1, self.run_main("--check"))
        self.assertEqual(0, self.run_main())
        self.assertEqual(0, self.run_main("--check"))
        self.assertIn("between", self.doc.read_text())
        self.doc.write_text(self.doc.read_text().replace("1 of 1", "2 of 2"))
        self.assertEqual(1, self.run_main("--check"))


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

    def record_with(self, tests, *extra):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "TEST-X.xml").write_text(f"<testsuite>{tests}</testsuite>")
            out = Path(tmp) / "out" / "1.12.json"
            argv = ["record", "--minor", "1.12", "--out", str(out), "--expect", "LiveTalosTest", *extra, tmp]
            with mock.patch.dict(os.environ, {}, clear=True), mock.patch("sys.argv", ["results.py", *argv]), \
                    contextlib.redirect_stdout(io.StringIO()):
                code = results.main()
            return code, json.loads(out.read_text())

    def test_runner_can_be_set(self):
        ok = '<testcase classname="a.LiveTalosTest" name="t" time="1"/>'
        self.assertEqual("elsewhere", self.record_with(ok, "--set", "runner=elsewhere")[1]["runner"])

    def test_failed_skipped_and_missing_are_not_tested(self):
        head = '<testcase classname="a.LiveTalosTest" name="t" time="1">'
        cases = {
            "failed": (head + "<failure/></testcase>", "failed"),
            "error": (head + "<error/></testcase>", "failed"),
            "skipped": (head + "<skipped/></testcase>", "incomplete"),
            "missing": ('<testcase classname="a.Other" name="t" time="1"/>', "failed"),
        }
        for name, (xml, verdict) in cases.items():
            with self.subTest(name):
                code, recorded = self.record_with(xml)
                self.assertEqual(verdict, recorded["verdict"])
                self.assertEqual(1, code)

    def test_a_prerelease_is_never_recorded_as_tested(self):
        ok = '<testcase classname="a.LiveTalosTest" name="t" time="1"/>'
        code, recorded = self.record_with(ok, "--set", "server=v1.12.0-rc.0")
        self.assertEqual((0, "passed on a prerelease"), (code, recorded["verdict"]))
        failed = '<testcase classname="a.LiveTalosTest" name="t" time="1"><failure/></testcase>'
        code, recorded = self.record_with(failed, "--set", "server=v1.12.0-rc.0")
        self.assertEqual((1, "failed"), (code, recorded["verdict"]))
        self.assertEqual("tested", self.record_with(ok, "--set", "server=v1.12.3")[1]["verdict"])

    def test_runner_is_local_unless_github(self):
        self.assertEqual("local", self.record({})["runner"])
        self.assertEqual("github-actions", self.record({"GITHUB_ACTIONS": "true"})["runner"])


if __name__ == "__main__":
    unittest.main()
