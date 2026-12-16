"""Self-test of api_baseline.py: what each rule of the README's "What 1.x will keep" refuses and allows."""

import contextlib
import io
import subprocess
import tempfile
import unittest
from pathlib import Path

import api_baseline as api

P = api.PACKAGE
MARK = api.MARKER
CLIENT = f"""\
public abstract interface class {P}client/TalosClient : java/lang/AutoCloseable {{
	public abstract fun version (Ljava/lang/String;)Ljava/lang/Object;
	public static synthetic fun version$default (L{P}client/TalosClient;Ljava/lang/String;ILjava/lang/Object;)Ljava/lang/Object;
}}

public final class {P}client/TalosClients {{
	public static final field INSTANCE L{P}client/TalosClients;
	public final fun create (Ljava/util/List;)L{P}client/TalosClient;
}}

public final class {P}client/Disk {{
	public fun <init> (Ljava/lang/String;J)V
	public synthetic fun <init> (Ljava/lang/String;JI{MARK})V
	public final fun getId ()Ljava/lang/String;
	public final fun getSize ()J
}}

public abstract class {P}client/TalosException : java/lang/Exception {{
}}

public class {P}client/TalosException$Unavailable : {P}client/TalosException {{
	public fun <init> (Ljava/lang/String;)V
	public fun advice ()Ljava/lang/String;
}}

public final class {P}client/TalosException$ClientClosed : {P}client/TalosException$Unavailable {{
	public fun <init> (Ljava/lang/String;)V
}}
"""
WRITES = f"""\
public abstract interface class {P}writes/SendCheck {{
	public abstract fun allows (L{P}writes/OutgoingWrite;)Z
}}

public final class {P}writes/WriteAction : java/lang/Enum {{
	public static final field REBOOT L{P}writes/WriteAction;
	public static final field SHUTDOWN L{P}writes/WriteAction;
	public static fun valueOf (Ljava/lang/String;)L{P}writes/WriteAction;
}}
"""
OLD_CONSTRUCTOR = "\tpublic fun <init> (Ljava/lang/String;J)V\n"
NEW_CONSTRUCTOR = (
    "\tpublic fun <init> (Ljava/lang/String;JZ)V\n"
    f"\tpublic synthetic fun <init> (Ljava/lang/String;JZI{MARK})V\n"
)
HIDDEN = OLD_CONSTRUCTOR.replace("public fun", "public synthetic fun")


class RulesTest(unittest.TestCase):
    def problems(self, *edits):
        """What the check says when each (before, after) of [edits] is made in the dumps of a release."""
        client, writes = CLIENT, WRITES
        for before, after in edits:
            self.assertEqual(1, (client + writes).count(before), before)
            client, writes = client.replace(before, after), writes.replace(before, after)
        old = {"client": api.parse(CLIENT, "c"), "writes": api.parse(WRITES, "w")}
        return api.compare(old, {"client": api.parse(client, "c"), "writes": api.parse(writes, "w")})

    def allowed(self, *edits):
        self.assertEqual([], self.problems(*edits))

    def refused(self, expected, *edits):
        problems = self.problems(*edits)
        self.assertEqual(1, len(problems), problems)
        self.assertIn(expected, problems[0])

    def test_the_same_api_passes(self):
        self.allowed()

    def test_what_is_gone_is_refused(self):
        self.refused("gone: public final fun getSize ()J", ("\tpublic final fun getSize ()J\n", ""))
        self.refused("gone: public static final field INSTANCE", (f"\tpublic static final field INSTANCE L{P}client/TalosClients;\n", ""))
        start = CLIENT.index(f"public final class {P}client/TalosClients")
        end = CLIENT.index(f"public final class {P}client/Disk")
        self.refused("TalosClients: the class is gone", (CLIENT[start:end], ""))

    def test_a_member_belongs_to_its_class(self):
        # Every line is still there, in the wrong class.
        line = "\tpublic final fun getSize ()J\n"
        create = f"\tpublic final fun create (Ljava/util/List;)L{P}client/TalosClient;\n"
        self.refused("Disk: gone: public final fun getSize ()J", (line, ""), (create, create + line))

    def test_another_result_type_is_refused(self):
        self.refused("gone: public final fun getSize ()J", ("getSize ()J", "getSize ()Ljava/lang/Long;"))

    # Rule 1

    def test_1_a_last_property_with_the_old_constructor_hidden_passes(self):
        getter = "\tpublic final fun getSize ()J\n"
        self.allowed((OLD_CONSTRUCTOR, HIDDEN + NEW_CONSTRUCTOR), (getter, getter + "\tpublic final fun getCdrom ()Z\n"))

    def test_1_without_the_old_constructor_is_refused(self):
        self.refused("gone: public fun <init>", (OLD_CONSTRUCTOR, NEW_CONSTRUCTOR))

    def test_1_the_hidden_constructor_keeps_its_defaults(self):
        twin = f"\tpublic synthetic fun <init> (Ljava/lang/String;JI{MARK})V\n"
        self.refused("gone: public synthetic fun <init>", (OLD_CONSTRUCTOR, HIDDEN + NEW_CONSTRUCTOR), (twin, ""))

    def test_1_a_constructor_hidden_without_a_wider_one_is_refused(self):
        not_last = NEW_CONSTRUCTOR.replace("(Ljava/lang/String;JZ", "(ZLjava/lang/String;J")
        for constructors in (HIDDEN, HIDDEN + not_last, HIDDEN + NEW_CONSTRUCTOR.splitlines(keepends=True)[0]):
            self.refused("now hidden, and no public constructor", (OLD_CONSTRUCTOR, constructors))

    def test_1_more_than_32_parameters_have_two_masks(self):
        wide = "Ljava/lang/String;J" + "Z" * 31
        new = f"\tpublic fun <init> ({wide})V\n\tpublic synthetic fun <init> ({wide}II{MARK})V\n"
        self.allowed((OLD_CONSTRUCTOR, HIDDEN + new))

    # Rule 2

    def test_2_a_member_of_a_library_only_interface_passes(self):
        line = "\tpublic abstract fun version (Ljava/lang/String;)Ljava/lang/Object;\n"
        self.allowed((line, line + "\tpublic abstract fun containers (Ljava/lang/String;)Ljava/lang/Object;\n"))

    def test_2_a_member_callers_would_have_to_implement_is_refused(self):
        line = f"\tpublic abstract fun allows (L{P}writes/OutgoingWrite;)Z\n"
        self.refused("a new abstract member", (line, line + "\tpublic abstract fun name ()Ljava/lang/String;\n"))
        self.allowed((line, line + "\tpublic fun name ()Ljava/lang/String;\n"))
        self.refused("a new supertype", ("writes/SendCheck {", "writes/SendCheck : java/lang/AutoCloseable {"))

    # Rule 3

    def test_3_a_new_constant_passes_and_a_missing_one_is_refused(self):
        line = f"\tpublic static final field SHUTDOWN L{P}writes/WriteAction;\n"
        self.allowed((line, line + line.replace("SHUTDOWN", "UPGRADE")))
        self.refused("gone: public static final field SHUTDOWN", (line, ""))

    # Rule 4

    def test_4_a_failure_below_a_kind_passes_and_a_new_direct_kind_is_refused(self):
        def added(parent):
            closed = f"public final class {P}client/TalosException$ClientClosed"
            return closed, f"public final class {P}client/TalosException$New : {P}client/{parent} {{\n}}\n\n{closed}"

        self.allowed(added("TalosException$Unavailable"))
        self.refused("a new direct kind of TalosException", added("TalosException"))

    def test_4_a_failure_stays_below_its_kind(self):
        header = f"TalosException$ClientClosed : {P}client/TalosException"
        self.refused("ClientClosed: no longer a", (header + "$Unavailable", header))

    # Rule 5

    def test_5_an_overload_passes_and_a_further_parameter_is_refused(self):
        old = f"\tpublic final fun create (Ljava/util/List;)L{P}client/TalosClient;\n"
        new = old.replace("List;)", "List;I)")
        self.allowed((old, old + new))
        self.refused("gone: public final fun create", (old, new))
        self.refused("now hidden: public final fun create", (old, old.replace("final fun", "final synthetic fun") + new))

    # Class headers

    def test_a_header_grows_only_compatibly(self):
        disk = f"public final class {P}client/Disk {{"
        self.allowed((disk, f"public class {P}client/Disk : java/lang/Comparable {{"))
        self.refused("Disk: now abstract", (disk, f"public abstract class {P}client/Disk {{"))
        self.refused("Disk: no longer public", (disk, disk.replace("public", "protected")))
        unavailable = f"public class {P}client/TalosException$Unavailable"
        self.refused("Unavailable: now final", (unavailable, unavailable.replace("class", "final class")))
        self.refused("TalosClient: no longer a java/lang/AutoCloseable", ("TalosClient : java/lang/AutoCloseable {", "TalosClient {"))
        self.refused("TalosClient: interface or not", (f"abstract interface class {P}client/TalosClient ", f"abstract class {P}client/TalosClient "))

    def test_a_supertype_may_move_up(self):
        closed = f"public final class {P}client/TalosException$ClientClosed : {P}client/TalosException$Unavailable {{"
        middle = f"public class {P}client/Middle : {P}client/TalosException$Unavailable {{\n}}\n\n"
        self.allowed((closed, middle + closed.replace("TalosException$Unavailable", "Middle")))

    def test_member_modifiers(self):
        advice = "\tpublic fun advice ()Ljava/lang/String;\n"
        self.refused("now final", (advice, advice.replace("public", "public final")))
        self.refused("now abstract", (advice, advice.replace("public", "public abstract")))
        self.refused("static or not", (advice, advice.replace("public", "public static")))
        self.refused("no longer public", (advice, advice.replace("public", "protected")))
        size = "public final fun getSize ()J"
        self.allowed((size, size.replace("final ", "")))

    def test_a_member_may_move_up_to_a_supertype(self):
        disk = f"public final class {P}client/Disk {{"
        size = "\tpublic final fun getSize ()J\n"
        sized = f"public abstract class {P}client/Sized {{\n{size}}}\n\n"
        self.allowed((size, ""), (disk, sized + disk.replace("Disk {", f"Disk : {P}client/Sized {{")))

    def test_a_line_that_is_no_dump_is_an_error(self):
        for text in ("", "\tpublic fun a ()V\n", CLIENT + "something else\n"):
            with self.assertRaises(api.BaselineError):
                api.parse(text, "c")


SOURCES = {
    "talos-kmp-client/src/commonMain/kotlin/A.kt": """\
package io.github.johnnycube.taloskmp.client
@SubclassOptInRequired(TalosClientImplementation::class)
public interface TalosClient : AutoCloseable
@SubclassOptInRequired(TalosClientImplementation::class)
public interface TalosWriterProvider
@RequiresOptIn(
    message = "x",
)
@Retention(AnnotationRetention.BINARY)
public annotation class TalosClientImplementation
@RequiresOptIn
internal annotation class TalosExceptionSubclass
""",
    "talos-kmp-writes/src/commonMain/kotlin/B.kt": """\
package io.github.johnnycube.taloskmp.writes
@RequiresOptIn
public annotation class TalosWriteApi
@RequiresOptIn
public annotation class TalosWriterImplementation
@SubclassOptInRequired(TalosWriterImplementation::class)
@TalosWriteApi
public interface TalosWriter
""",
}


class RepositoryTest(unittest.TestCase):
    """A repository of its own, with the dumps, the sources' markers and no baseline."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.baselines = self.root / "compatibility/api-baseline"
        self.baselines.mkdir(parents=True)
        self.experimental("# none\n")
        for path, text in SOURCES.items():
            self.write(path, text)
        for module in api.MODULES:
            self.dump(module, CLIENT if module == "talos-kmp-client" else WRITES)
        self.version("0.5.0")

    def write(self, path, text):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)

    def version(self, version):
        self.write("build.gradle.kts", f'allprojects {{\n    version = "{version}"\n}}\n')

    def dump(self, module, text):
        self.write(f"{module}/api/{module}.api", text)

    def experimental(self, text):
        self.write("compatibility/api-baseline/experimental.txt", text)

    def run_it(self, *arguments):
        errors = io.StringIO()
        with contextlib.redirect_stderr(errors), contextlib.redirect_stdout(io.StringIO()):
            code = api.main(list(arguments), self.root)
        return code, errors.getvalue()

    def passes(self, *arguments):
        self.assertEqual((0, ""), self.run_it(*arguments))

    def fails(self, expected, *arguments):
        code, errors = self.run_it(*arguments)
        self.assertEqual(1, code)
        self.assertIn(expected, errors)

    def test_a_break_fails_until_a_0_x_takes_a_new_baseline(self):
        self.fails("version 0.5.0 has no baseline", "check")
        self.passes("take", "0.5.0")
        self.passes("check")
        self.dump("talos-kmp-client", CLIENT.replace("\tpublic final fun getSize ()J\n", ""))
        self.fails("0.5.0: talos-kmp-client: " + P + "client/Disk: gone: public final fun getSize ()J", "check")
        self.passes("take", "0.6.0")
        self.passes("check")
        self.assertEqual(["0.6.0"], [p.name for p in self.baselines.iterdir() if p.is_dir()])

    def test_1_0_0_needs_its_baseline_and_keeps_it(self):
        self.passes("take", "0.5.0")
        self.version("1.0.0")
        self.fails("take 1.0.0", "check")
        self.passes("take", "1.0.0")
        self.passes("check")
        self.assertFalse((self.baselines / "0.5.0").exists())
        self.fails("never overwritten", "take", "1.0.0")
        self.fails("a baseline of 1.x already", "take", "0.6.0")
        self.fails("a patch release", "take", "1.0.1")
        self.fails("not a release's version", "take", "1.1.0-rc.1")

    def test_every_minor_of_1_x_is_held(self):
        self.version("1.0.0")
        self.passes("take", "1.0.0")
        self.version("1.0.1")
        self.passes("check")
        grown = WRITES.replace("\tpublic static fun valueOf", f"\tpublic static final field UPGRADE L{P}writes/WriteAction;\n\tpublic static fun valueOf")
        self.dump("talos-kmp-writes", grown)
        self.version("1.1.0")
        self.fails("take 1.1.0", "check")
        self.passes("take", "1.1.0")
        self.passes("check")
        self.dump("talos-kmp-writes", WRITES)
        self.fails("1.1.0: talos-kmp-writes: " + P + "writes/WriteAction: gone: public static final field UPGRADE", "check")
        self.dump("talos-kmp-writes", grown.replace("REBOOT", "RESTART"))
        self.fails("1.0.0: talos-kmp-writes", "check")

    def test_a_released_baseline_is_not_taken_again_when_its_folder_is_gone(self):
        git = ["git", "-C", str(self.root), "-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false",
               "-c", "tag.gpgsign=false", "-c", "core.hooksPath=/dev/null"]
        for command in (["init", "-q"], ["commit", "-q", "--allow-empty", "-m", "x"], ["tag", "v1.0.0"]):
            subprocess.run(git + command, check=True)
        self.fails("1.0.0 is released", "take", "1.0.0")
        self.passes("take", "1.1.0")

    def test_the_protocol_and_the_ios_dumps_are_not_read(self):
        self.passes("take", "0.5.0")
        self.dump("talos-kmp-protocol", "anything")
        self.write("talos-kmp-client/api/talos-kmp-client.klib.api", "anything")
        self.passes("check")
        self.assertEqual({f"{m}.api" for m in api.MODULES}, {p.name for p in (self.baselines / "0.5.0").iterdir()})

    def test_a_module_without_its_dump_fails(self):
        self.passes("take", "0.5.0")
        (self.root / "talos-kmp-config/api/talos-kmp-config.api").unlink()
        self.fails("talos-kmp-config.api is missing", "check")

    def test_what_is_experimental_is_left_out_when_taken(self):
        version = f"{P}client/TalosClient.version (Ljava/lang/String;)Ljava/lang/Object;"
        self.experimental(f"# two\n{P}client/Disk\n{version}\n")
        self.passes("take", "0.5.0")
        taken = (self.baselines / "0.5.0/talos-kmp-client.api").read_text()
        self.assertNotIn("client/Disk", taken)
        self.assertNotIn("abstract fun version", taken)
        self.assertIn("client/TalosException$Unavailable", taken)
        start, end = CLIENT.index(f"public final class {P}client/Disk"), CLIENT.index(f"public abstract class {P}client/TalosException")
        self.dump("talos-kmp-client", CLIENT[:start] + CLIENT[end:])
        self.passes("check")

    def test_experimental_later_frees_nothing(self):
        self.version("1.0.0")
        self.passes("take", "1.0.0")
        self.experimental(f"{P}client/Disk\n")
        self.dump("talos-kmp-client", CLIENT.replace("\tpublic final fun getSize ()J\n", ""))
        self.fails("gone: public final fun getSize ()J", "check")

    def test_experimental_names_what_there_is(self):
        self.experimental(f"{P}client/Gone\n")
        self.fails("names what no dump has", "take", "0.5.0")

    def test_a_new_marker_or_library_only_interface_has_to_be_classified(self):
        self.passes("take", "0.5.0")
        self.write("talos-kmp-client/src/jvmMain/kotlin/C.kt", "package x\n@RequiresOptIn\npublic annotation class ExperimentalX\n")
        self.fails("ExperimentalX", "check")
        self.write("talos-kmp-client/src/jvmMain/kotlin/C.kt", "package x\n@SubclassOptInRequired(Y::class)\npublic fun interface Z\n")
        self.fails("x/Z", "check")


if __name__ == "__main__":
    unittest.main()
