"""Self-test of bundle.py: what it must find in a publication, and when it asks for a key. Needs neither gpg nor Gradle."""

import contextlib
import hashlib
import io
import json
import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

import bundle

VERSION = "1.0.0"
POM = """<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>io.github.johnnycube</groupId><artifactId>{artifact}</artifactId>
<version>1.0.0</version><name>n</name><description>d</description><url>u</url>
<licenses><license><name>Apache-2.0</name><url>u</url></license>{more}</licenses>
<developers><developer><name>n</name></developer></developers>
<scm><connection>c</connection><developerConnection>d</developerConnection><url>u</url></scm>
<dependencies><dependency><artifactId>talos-kmp-writes-jvm</artifactId><version>1.0.0</version><scope>runtime</scope></dependency>
</dependencies></project>"""


MPL = "<license><name>MPL-2.0</name><url>u</url></license>"


def pom(artifact):
    return POM.format(artifact=artifact, more=MPL if "protocol" in artifact else "").encode()


def variant(artifact="talos-kmp-client", name="jvmApiElements", platform="jvm", usage="java-api", dependencies=("talos-kmp-config",),
            version=VERSION):
    attributes = {"org.jetbrains.kotlin.platform.type": platform, "org.gradle.usage": usage, "org.gradle.category": "library"}
    constraints = [{"group": bundle.GROUP, "module": module, "version": {"requires": version}}
                   for module in bundle.MODULES if module != artifact.removesuffix("-jvm")]
    return {"name": name, "attributes": attributes, "dependencies": [{"module": module} for module in dependencies],
            "dependencyConstraints": constraints}


CONTENT = {"META-INF/LICENSE": "l", "META-INF/NOTICE": "at the tag v1.0.0, in", "META-INF/LICENSE-MPL-2.0": "m",
           "a/A.class": "c", "commonMain/a/A.kt": "k"}


def sbom(artifact, version="1.0.0", **changed):
    component = {"purl": "pkg:maven/a/b@1", "version": "1", "licenses": [{"license": {"id": "Apache-2.0"}}], **changed}
    own = {"purl": f"pkg:maven/{bundle.GROUP}/{artifact}@{version}"}
    return json.dumps({"metadata": {"component": own}, "components": [component]}).encode()


def jar(without="", **entries):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as file:
        for name, text in {**CONTENT, **entries}.items():
            if name != without:
                file.writestr(name, text)
    return data.getvalue()


class RepositoryTest(unittest.TestCase):
    """A repository with what a publication has, and one thing changed in it."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.repository = Path(directory.name)
        for name in bundle.expected_files(VERSION):
            artifact = name.split("/")[-3]
            if name.endswith(".pom"):
                self.put(name, pom(artifact))
            elif name.endswith(".module"):
                self.put(name, json.dumps({"variants": [variant(artifact)]}).encode())
            elif name.endswith(bundle.SBOM):
                self.put(name, sbom(artifact))
            else:
                self.put(name, jar() if name.endswith(".jar") else b"{}")
        self.write("io/github/johnnycube/talos-kmp-client/maven-metadata.xml", b"<metadata/>")

    def write(self, name, content):
        file = self.repository / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(content)

    def put(self, name, content):
        self.write(name, content)
        self.write(f"{name}.asc", b"good")
        for checksum in bundle.CHECKSUMS:
            self.write(f"{name}.{checksum}", hashlib.new(checksum, content).hexdigest().encode())

    def path(self, artifact, end):
        return f"io/github/johnnycube/{artifact}/{VERSION}/{artifact}-{VERSION}{end}"

    def problems(self):
        return bundle.repository_problems(self.repository, VERSION, lambda signature: signature.read_bytes() == b"good")

    def finds(self, *expected):
        problems = self.problems()
        self.assertEqual(len(expected), len(problems), problems)
        for wanted, problem in zip(expected, problems):
            self.assertIn(wanted, problem)

    def test_what_it_should_be_passes_and_the_archive_has_it(self):
        self.finds()
        archive = self.repository / "a.zip"
        bundle.write_archive(self.repository, VERSION, archive)
        names = zipfile.ZipFile(archive).namelist()
        self.assertEqual(60 * 6, len(names))
        self.assertFalse([name for name in names if "maven-metadata" in name])

    def test_a_missing_or_a_further_artifact(self):
        (self.repository / self.path("talos-kmp-testing-jvm", "-sources.jar")).unlink()
        self.put(self.path("talos-kmp-client-iosarm64", ".klib"), b"k")
        self.finds("talos-kmp-testing-jvm-1.0.0-sources.jar: missing", "iosarm64-1.0.0.klib: not an artifact",
                   "iosarm64-1.0.0.klib.asc: not an artifact")

    def test_another_version_is_not_this_one(self):
        problems = bundle.repository_problems(self.repository, "1.0.1", lambda _: True)
        self.assertIn("talos-kmp-client-1.0.1.jar: missing", "\n".join(problems))

    def test_ios_in_the_metadata(self):
        self.put(self.path("talos-kmp-client", ".module"), json.dumps({"variants": [variant("talos-kmp-client", "iosArm64ApiElements", "native", "kotlin-api")]}).encode())
        self.finds("names an iOS target", "the variant iosArm64ApiElements is for native")

    def test_ios_in_a_pom_the_tooling_metadata_and_a_jar(self):
        self.put(self.path("talos-kmp-config", ".pom"), pom("talos-kmp-config").replace(b">d<", b">for iOS<"))
        self.put(self.path("talos-kmp-config", "-kotlin-tooling-metadata.json"), b'{"target": "ios_arm64"}')
        structure = {"META-INF/kotlin-project-structure-metadata.json": '{"name": "iosArm64ApiElements"}'}
        self.put(self.path("talos-kmp-writes", ".jar"), jar(**structure))
        self.put(self.path("talos-kmp-writes", "-sources.jar"), jar(**{"iosMain/A.kt": ""}))
        self.finds("names an iOS target", "names an iOS target", "has iosMain/A.kt", "structure-metadata.json names an iOS target")

    def test_a_word_that_ends_in_ios_is_no_target(self):
        self.put(self.path("talos-kmp-writes", "-sources.jar"), jar(**{"commonMain/Scenarios.kt": ""}))
        self.finds()

    def test_every_field_central_requires(self):
        file = self.path("talos-kmp-client", ".pom")
        text = pom("talos-kmp-client").decode()
        for field, part in (
            ("description", "<description>d</description>"), ("name", "<name>n</name><description>"), ("url", "</description><url>u</url>"),
            ("licenses/license/url", "<url>u</url></license>"), ("developers/developer/name", "<developer><name>n</name></developer>"),
            ("scm/connection", "<connection>c</connection>"), ("scm/url", "</developerConnection><url>u</url>"),
        ):
            kept = {"name": "<description>", "url": "</description>", "scm/url": "</developerConnection>", "licenses/license/url": "</license>"}
            with self.subTest(field):
                self.assertIn(part, text)
                self.put(file, text.replace(part, kept.get(field, "")).encode())
                self.finds(f"<{field}> is missing")
        self.put(file, pom("talos-kmp-writes"))
        self.finds("<artifactId> is 'talos-kmp-writes', not 'talos-kmp-client'")

    def test_the_protocol_types_go_with_their_licence(self):
        self.put(self.path("talos-kmp-protocol-jvm", ".pom"), pom("talos-kmp-protocol-jvm").replace(MPL.encode(), b""))
        for end in (".jar", "-sources.jar", "-javadoc.jar"):
            self.put(self.path("talos-kmp-protocol-jvm", end), jar(without="META-INF/LICENSE-MPL-2.0"))
        missing = "has no META-INF/LICENSE-MPL-2.0"
        self.finds(missing, missing, missing, "the licences are ['Apache-2.0'], not ['Apache-2.0', 'MPL-2.0']")

    def test_a_jar_has_its_classes_its_sources_and_a_true_notice(self):
        self.put(self.path("talos-kmp-client-jvm", ".jar"), jar(without="a/A.class"))
        self.put(self.path("talos-kmp-client-jvm", "-sources.jar"), jar(without="commonMain/a/A.kt"))
        self.put(self.path("talos-kmp-client", ".jar"), jar(without="a/A.class"))
        self.put(self.path("talos-kmp-config-jvm", ".jar"), jar(**{"META-INF/NOTICE": "at the tag of the version, in"}))
        self.finds("has no .kt file", "has no .class file", "META-INF/NOTICE does not name the tag v1.0.0")

    def test_the_writes_on_a_compile_classpath(self):
        file = self.path("talos-kmp-client-jvm", ".pom")
        self.put(file, pom("talos-kmp-client-jvm").replace(b"runtime", b"compile"))
        self.put(self.path("talos-kmp-testing-jvm", ".module"), json.dumps({"variants": [variant("talos-kmp-testing", dependencies=("talos-kmp-writes",))]}).encode())
        self.finds("talos-kmp-writes-jvm has the scope 'compile'", "jvmApiElements exports talos-kmp-writes")

    def test_a_constraint_is_no_dependency(self):
        managed = b"<dependencyManagement><dependencies><dependency><artifactId>talos-kmp-writes</artifactId><version>1.0.0</version>" \
                  b"<scope>compile</scope></dependency></dependencies></dependencyManagement><dependencies>"
        self.put(self.path("talos-kmp-client-jvm", ".pom"), pom("talos-kmp-client-jvm").replace(b"<dependencies>", managed))
        self.finds()

    def test_every_artifact_raises_the_others(self):
        without = variant("talos-kmp-config")
        del without["dependencyConstraints"][0]
        elsewhere = {"name": "jvm-published", "attributes": without["attributes"], "available-at": {}}
        documentation = {"name": "sources", "attributes": {"org.gradle.category": "documentation", "org.jetbrains.kotlin.platform.type": "jvm"}}
        self.put(self.path("talos-kmp-config-jvm", ".module"), json.dumps({"variants": [without, elsewhere, documentation]}).encode())
        self.put(self.path("talos-kmp-writes", ".module"), json.dumps({"variants": [variant("talos-kmp-writes", version="0.9.0")]}).encode())
        self.finds("the variant jvmApiElements has the constraints", "the variant jvmApiElements has the constraints")

    def test_the_next_version_is_the_same_files_under_its_number(self):
        root = {"component": {"group": bundle.GROUP, "module": "talos-kmp-client", "version": VERSION}, "variants": [variant()],
                "files": [{"url": f"../../talos-kmp-client-jvm/{VERSION}/talos-kmp-client-jvm-{VERSION}.module"}]}
        other = {"group": "org.example", "module": "x", "version": {"requires": VERSION}}
        root["variants"][0]["dependencies"] = [other]
        self.put(self.path("talos-kmp-client", ".module"), json.dumps(root).encode())
        self.put(self.path("talos-kmp-client", ".pom"), pom("talos-kmp-client"))
        directory = self.repository / "next"
        self.assertEqual("1.1.0", bundle.write_next(self.repository, VERSION, directory))
        client = directory / "io/github/johnnycube/talos-kmp-client/1.1.0"
        module = json.loads((client / "talos-kmp-client-1.1.0.module").read_text())
        self.assertEqual("1.1.0", module["component"]["version"])
        self.assertEqual("../../talos-kmp-client-jvm/1.1.0/talos-kmp-client-jvm-1.1.0.module", module["files"][0]["url"])
        self.assertEqual({"1.1.0"}, {c["version"]["requires"] for c in module["variants"][0]["dependencyConstraints"]})
        self.assertEqual([other], module["variants"][0]["dependencies"])
        self.assertIn("<artifactId>talos-kmp-client</artifactId>\n<version>1.1.0</version>", (client / "talos-kmp-client-1.1.0.pom").read_text())

    def test_the_list_of_what_an_artifact_brings(self):
        self.put(self.path("talos-kmp-client-jvm", bundle.SBOM), sbom("talos-kmp-client-jvm", version="0.9.0"))
        self.put(self.path("talos-kmp-config-jvm", bundle.SBOM), sbom("talos-kmp-config-jvm", licenses=[]))
        self.put(self.path("talos-kmp-writes-jvm", bundle.SBOM), sbom("talos-kmp-writes-jvm").replace(b'"components": [{', b'"components": [], "x": [{'))
        self.finds("is the list of pkg:maven/io.github.johnnycube/talos-kmp-client-jvm@0.9.0", "has no licence", "lists nothing")

    def test_a_dependency_on_a_snapshot(self):
        file = self.path("talos-kmp-client-jvm", ".pom")
        self.put(file, pom("talos-kmp-client-jvm").replace(b"<version>1.0.0</version><scope>", b"<version>1.0.0-SNAPSHOT</version><scope>"))
        self.finds("has the version '1.0.0-SNAPSHOT'")

    def test_checksums_signatures_and_licences(self):
        jar_file = self.path("talos-kmp-client-jvm", ".jar")
        self.write(f"{jar_file}.sha1", b"0" * 40)
        self.write(f"{jar_file}.asc", b"bad")
        self.put(self.path("talos-kmp-client-jvm", ".pom"), pom("talos-kmp-client-jvm"))
        (self.repository / (self.path("talos-kmp-client-jvm", ".pom") + ".asc")).unlink()
        self.put(self.path("talos-kmp-config-jvm", ".jar"), jar(without="META-INF/NOTICE"))
        self.finds(".pom.asc: missing", "the sha1 is missing or wrong", "the signature is not one of the key", "has no META-INF/NOTICE")


class KeyTest(unittest.TestCase):
    def test_without_a_key_it_says_what_is_missing(self):
        for arguments in ([], ["--key", "A", "--throwaway-key"]):
            errors = io.StringIO()
            with contextlib.redirect_stderr(errors):
                self.assertEqual(1, bundle.main(arguments))
            self.assertIn("a bundle is signed: name the key with --key FINGERPRINT", errors.getvalue())


class ReleaseTest(unittest.TestCase):
    """A repository with a tag signed by an SSH key, each made for the test."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.dir = Path(directory.name)
        self.source = self.dir / "source"
        for name in ("key", "other"):
            subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(self.dir / name)], check=True)
        self.git("init", "-q", str(self.source), where=self.dir)
        (self.source / "a.txt").write_text("tagged\n")
        (self.source / ".gitignore").write_text("ignored/\n")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "x")
        self.tag("v1.0.0")

    def git(self, *arguments, where=None):
        settings = ("user.name=t", "user.email=t@example.org", "commit.gpgsign=false", "gpg.format=ssh", "core.hooksPath=/dev/null",
                    f"user.signingkey={self.dir / 'key'}")
        command = ["git", "-C", str(where or self.source), *(part for setting in settings for part in ("-c", setting)), *arguments]
        # Not with the settings of who runs the test: they may sign every tag.
        environment = {**os.environ, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}
        return subprocess.run(command, check=True, capture_output=True, text=True, env=environment).stdout.strip()

    def tag(self, name, *options):
        self.git("tag", *(options or ("-s", "-m", name)), name)

    def checkout(self, key="key", version="1.0.0"):
        target = self.dir / "clone"
        shutil.rmtree(target, ignore_errors=True)
        bundle.checkout_of_tag(self.source, version, self.dir / f"{key}.pub", target)
        return {str(f.relative_to(target)): f.read_text() for f in target.rglob("*") if f.is_file() and ".git" not in f.relative_to(target).parts}

    def refused(self, expected, **arguments):
        with self.assertRaisesRegex(bundle.BundleError, expected):
            self.checkout(**arguments)

    def test_nothing_of_the_checkout_gets_in(self):
        tagged = {"a.txt": "tagged\n", ".gitignore": "ignored/\n"}
        self.assertEqual(tagged, self.checkout())
        (self.source / "Untracked.kt").write_text("x")
        (self.source / "ignored").mkdir()
        (self.source / "ignored/A.kt").write_text("x")
        (self.source / "a.txt").write_text("changed\n")
        self.git("update-index", "--assume-unchanged", "a.txt")
        self.git("config", "status.showUntrackedFiles", "no")
        self.assertEqual("", self.git("status", "--porcelain"))
        self.assertEqual(tagged, self.checkout())

    def test_no_setting_or_replacement_of_git_gets_in(self):
        (self.source / ".git/info/attributes").write_text("a.txt filter=planted\n")
        self.git("config", "filter.planted.smudge", "echo planted")
        (self.source / "a.txt").write_text("replaced\n")
        self.git("commit", "-q", "-a", "-m", "y")
        self.git("replace", "v1.0.0^{commit}", "HEAD")
        (self.dir / "gitconfig").write_text("[gpg \"ssh\"]\n\tprogram = true\n[core]\n\tautocrlf = true\n")
        planted = {"GIT_CONFIG_GLOBAL": str(self.dir / "gitconfig"), "GIT_DIR": str(self.dir / "nowhere")}
        with mock.patch.dict(os.environ, planted):
            self.assertEqual("tagged\n", self.checkout()["a.txt"])
            self.refused("is not signed with", key="other")

    def test_the_tag_has_to_be_signed_with_the_key(self):
        self.refused("is not signed with .*other.pub", key="other")
        self.refused("there is no signed tag v1.0.1", version="1.0.1")
        self.tag("v1.0.1", "-a", "-m", "unsigned")
        self.refused("is not signed with", version="1.0.1")
        self.git("tag", "v1.0.2")
        self.refused("there is no signed tag v1.0.2", version="1.0.2")
        (self.dir / "text.pub").write_text("nothing")
        self.refused("is no public SSH key", key="text")

    def test_a_signed_tag_under_another_name_is_not_that_version(self):
        self.git("update-ref", "refs/tags/v1.1.0", "refs/tags/v1.0.0")
        self.refused("there is no signed tag v1.1.0", version="1.1.0")

    def release(self, *arguments, version="1.1.0", spoil=None, **environment):
        """What a release of a repository with stand-ins for Gradle and the baseline script does, step by step."""
        steps = self.dir / "steps"
        steps.write_text("")
        for name, text in {
            "build.gradle.kts": f'    version = "{version}"\n',
            "publication/bundle.py": Path(bundle.__file__).read_text(),
            "compatibility/api_baseline.py": f"open({str(steps)!r}, 'a').write('baseline ')",
            "gradlew": f"#!/bin/sh\nprintf 'gradle ' >> {steps}\n",
            **({"compatibility/api-baseline/1.0.0/a.api": "one"} if version == "1.0.0" else {}),
            **({"compatibility/api-baseline/1.0.0/a.api": spoil} if spoil else {}),
        }.items():
            (self.source / name).parent.mkdir(parents=True, exist_ok=True)
            (self.source / name).write_text(text)
        (self.source / "gradlew").chmod(0o755)
        self.git("add", "-A")
        self.git("commit", "-q", "--allow-empty", "-m", version)
        self.git("tag", "-f", "-s", "-m", version, f"v{version}")

        class Key:
            def unlock(self):
                steps.write_text(steps.read_text() + "unlock ")

        def publish(root, *_):
            steps.write_text(steps.read_text() + "publish ")
            return root

        home = {"GRADLE_USER_HOME": str(self.dir / "gradle"), **environment}
        with mock.patch.dict(os.environ, home), mock.patch.multiple(bundle, ROOT=self.source, publish=publish, write_archive=mock.DEFAULT):
            bundle.release(Key(), version, self.dir / "key.pub", list(arguments))
        return steps.read_text().split()

    def test_the_key_is_unlocked_again_before_the_signing(self):
        steps = ["unlock", "gradle", "baseline", "unlock", "publish"]
        self.assertEqual(steps, self.release("-Da=b", "-Pa", "--max-workers=2", "--console=plain", version="1.0.0"))

    def test_the_baseline_of_an_earlier_release_is_what_its_tag_has(self):
        self.release(version="1.0.0")
        self.assertIn("publish", self.release())
        with self.assertRaisesRegex(bundle.BundleError, "api-baseline/1.0.0 is not what the tag v1.0.0 has"):
            self.release(version="1.2.0", spoil="two")
        self.git("tag", "-d", "v1.0.0")
        with self.assertRaisesRegex(bundle.BundleError, "api-baseline/1.0.0 is not what the tag v1.0.0 has"):
            self.release(version="1.2.0", spoil="one")

    def test_no_other_code_gets_into_the_build_of_a_release(self):
        for argument in ("-I", "--init-script=x", "--include-build=x", "-x", "test", "-g", "--offline", "-D"):
            with self.subTest(argument), self.assertRaisesRegex(bundle.BundleError, "a release gives Gradle only"):
                self.release(argument)
        for arguments, environment in ((["-Dgradle.user.home=x"], {}), ([], {"GRADLE_OPTS": "-Dgradle.user.home=x"})):
            with self.assertRaisesRegex(bundle.BundleError, "by GRADLE_USER_HOME alone"):
                self.release(*arguments, **environment)
        for name in ("init.gradle", "init.gradle.kts", "init.d/a.gradle.kts"):
            script = self.dir / "gradle" / name
            script.parent.mkdir(parents=True, exist_ok=True)
            script.write_text("")
            with self.subTest(name), self.assertRaisesRegex(bundle.BundleError, "an init script would change"):
                self.release()
            script.unlink()

    def test_a_release_names_its_version_and_both_keys(self):
        for arguments in (["--release", "1.0.0"], ["--key", "A", "--release", "1.0.0"], ["--key", "A", "--tag-key", "f"],
                          ["--throwaway-key", "--release", "1.0.0", "--tag-key", "f"]):
            errors = io.StringIO()
            with contextlib.redirect_stderr(errors):
                self.assertEqual(1, bundle.main(arguments))
            self.assertRegex(errors.getvalue(), "a release needs all of|a bundle is signed")
        for version in ("0.5.0", "1.0.0-rc.1", "1.0"):
            with self.assertRaisesRegex(bundle.BundleError, "is no release"):
                bundle.release(None, version, Path("f"), [])


if __name__ == "__main__":
    unittest.main()
