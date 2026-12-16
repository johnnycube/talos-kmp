"""Self-test of bundle.py: what it must find in a publication, and when it asks for a key. Needs neither gpg nor Gradle."""

import contextlib
import hashlib
import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

import bundle

VERSION = "1.0.0"
POM = """<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>io.github.johnnycube</groupId><artifactId>{artifact}</artifactId>
<version>1.0.0</version><name>n</name><description>d</description><url>u</url>
<licenses><license><name>Apache-2.0</name><url>u</url></license></licenses>
<developers><developer><name>n</name></developer></developers>
<scm><connection>c</connection><developerConnection>d</developerConnection><url>u</url></scm>
<dependencies><dependency><artifactId>talos-kmp-writes-jvm</artifactId><version>1.0.0</version><scope>runtime</scope></dependency>
</dependencies></project>"""


def variant(name="jvmApiElements", platform="jvm", usage="java-api", dependencies=("talos-kmp-config",)):
    attributes = {"org.jetbrains.kotlin.platform.type": platform, "org.gradle.usage": usage}
    return {"name": name, "attributes": attributes, "dependencies": [{"module": module} for module in dependencies]}


def jar(**entries):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as file:
        for name, text in {"META-INF/LICENSE": "l", "META-INF/NOTICE": "n", **entries}.items():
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
                self.put(name, POM.format(artifact=artifact).encode())
            elif name.endswith(".module"):
                self.put(name, json.dumps({"variants": [variant()]}).encode())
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
        self.assertEqual(55 * 6, len(names))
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
        self.put(self.path("talos-kmp-client", ".module"), json.dumps({"variants": [variant("iosArm64ApiElements", "native", "kotlin-api")]}).encode())
        self.finds("names an iOS target", "the variant iosArm64ApiElements is for native")

    def test_ios_in_a_pom_the_tooling_metadata_and_a_jar(self):
        pom = self.path("talos-kmp-config", ".pom")
        self.put(pom, (self.repository / pom).read_bytes().replace(b">d<", b">for iOS<"))
        self.put(self.path("talos-kmp-config", "-kotlin-tooling-metadata.json"), b'{"target": "ios_arm64"}')
        structure = {"META-INF/kotlin-project-structure-metadata.json": '{"name": "iosArm64ApiElements"}'}
        self.put(self.path("talos-kmp-writes", ".jar"), jar(**structure))
        self.put(self.path("talos-kmp-writes", "-sources.jar"), jar(**{"iosMain/A.kt": ""}))
        self.finds("names an iOS target", "names an iOS target", "has iosMain/A.kt", "structure-metadata.json names an iOS target")

    def test_a_word_that_ends_in_ios_is_no_target(self):
        self.put(self.path("talos-kmp-writes", "-sources.jar"), jar(**{"commonMain/Scenarios.kt": ""}))
        self.finds()

    def test_every_field_central_requires(self):
        pom = self.path("talos-kmp-client", ".pom")
        text = POM.format(artifact="talos-kmp-client")
        for field, part in (
            ("description", "<description>d</description>"), ("name", "<name>n</name><description>"), ("url", "</description><url>u</url>"),
            ("licenses/license/name", "<name>Apache-2.0</name>"), ("developers/developer/name", "<developer><name>n</name></developer>"),
            ("scm/connection", "<connection>c</connection>"), ("scm/url", "</developerConnection><url>u</url>"),
        ):
            kept = {"name": "<description>", "url": "</description>", "scm/url": "</developerConnection>"}.get(field, "")
            with self.subTest(field):
                self.assertIn(part, text)
                self.put(pom, text.replace(part, kept).encode())
                self.finds(f"<{field}> is missing")
        self.put(pom, POM.format(artifact="talos-kmp-writes").encode())
        self.finds("<artifactId> is 'talos-kmp-writes', not 'talos-kmp-client'")

    def test_the_writes_on_a_compile_classpath(self):
        pom = self.path("talos-kmp-client-jvm", ".pom")
        self.put(pom, (self.repository / pom).read_bytes().replace(b"runtime", b"compile"))
        self.put(self.path("talos-kmp-testing-jvm", ".module"), json.dumps({"variants": [variant(dependencies=("talos-kmp-writes",))]}).encode())
        self.finds("talos-kmp-writes-jvm has the scope 'compile'", "jvmApiElements exports talos-kmp-writes")

    def test_a_dependency_on_a_snapshot(self):
        pom = self.path("talos-kmp-client-jvm", ".pom")
        self.put(pom, (self.repository / pom).read_bytes().replace(b"<version>1.0.0</version><scope>", b"<version>1.0.0-SNAPSHOT</version><scope>"))
        self.finds("has the version '1.0.0-SNAPSHOT'")

    def test_checksums_signatures_and_licences(self):
        jar_file = self.path("talos-kmp-client-jvm", ".jar")
        self.write(f"{jar_file}.sha1", b"0" * 40)
        self.write(f"{jar_file}.asc", b"bad")
        self.put(self.path("talos-kmp-client-jvm", ".pom"), POM.format(artifact="talos-kmp-client-jvm").encode())
        (self.repository / (self.path("talos-kmp-client-jvm", ".pom") + ".asc")).unlink()
        data = io.BytesIO()
        with zipfile.ZipFile(data, "w") as empty:
            empty.writestr("META-INF/LICENSE", "l")
        self.put(self.path("talos-kmp-config-jvm", ".jar"), data.getvalue())
        self.finds(".pom.asc: missing", "the sha1 is missing or wrong", "the signature is not one of the key", "has no META-INF/NOTICE")


class KeyTest(unittest.TestCase):
    def test_without_a_key_it_says_what_is_missing(self):
        for arguments in ([], ["--key", "A", "--throwaway-key"]):
            errors = io.StringIO()
            with contextlib.redirect_stderr(errors):
                self.assertEqual(1, bundle.main(arguments))
            self.assertIn("a bundle is signed: name the key with --key FINGERPRINT", errors.getvalue())


class ReleaseTest(unittest.TestCase):
    def test_only_a_clean_tag_of_1_0_or_later_is_a_release(self):
        for version, tags, changes, release in (
            ("1.0.0", "v1.0.0", "", True), ("1.0.0", "", "", False), ("1.0.0", "v1.0.1", "", False),
            ("1.0.0", "v1.0.0", " M README.md", False), ("0.5.0", "v0.5.0", "", False), ("1.0.0-rc.1", "v1.0.0-rc.1", "", False),
        ):
            with self.subTest(version=version, tags=tags, changes=changes):
                with mock.patch.object(bundle, "git", lambda command, *_: tags if command == "tag" else changes):
                    self.assertEqual(release, bundle.is_release(version))


if __name__ == "__main__":
    unittest.main()
