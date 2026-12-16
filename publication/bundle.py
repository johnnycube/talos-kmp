#!/usr/bin/env python3
"""Makes the archive for a manual upload to Maven Central. Uploads nothing and opens no connection of its own.

Standard library only; needs gpg. Arguments after `--` go to Gradle.

  bundle.py --key FINGERPRINT    signs with a key of your GnuPG
  bundle.py --throwaway-key      signs with a key made for this run, in a directory of its own, and deleted after it

Builds the publications of publication.gradle.kts into build/publication/repository, checks them, and writes
build/publication/talos-kmp-<version>.zip. The name ends in -rehearsal unless the version is 1.0.0 or later, the working tree
is clean, its commit has the tag v<version>, and the key is no throwaway.

What is checked: that the files are exactly those of expected_files, each with its checksums and a good signature by the key;
that no file, POM, Gradle metadata or jar names an iOS target; the fields Central requires in a POM; and that the writes and the
protocol types reach nobody's compile classpath through another module.
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ElementTree
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GROUP = "io.github.johnnycube"
MODULES = ("talos-kmp-config", "talos-kmp-writes", "talos-kmp-client", "talos-kmp-testing", "talos-kmp-protocol")
# Compile scope would let a module that does not declare them use them.
NEVER_EXPORTED = ("talos-kmp-writes", "talos-kmp-protocol")
CHECKSUMS = ("md5", "sha1", "sha256", "sha512")
IOS = re.compile(r"ios_?(?:x64|arm64|simulator|main)|\bios\b", re.I)
POM = "{http://maven.apache.org/POM/4.0.0}"


class BundleError(Exception):
    pass


def expected_files(version: str) -> set:
    """The paths in the repository, without checksums and signatures."""
    files = set()
    for module in MODULES:
        for artifact, ends in (
            (module, (".jar", "-sources.jar", "-javadoc.jar", ".module", ".pom", "-kotlin-tooling-metadata.json")),
            (f"{module}-jvm", (".jar", "-sources.jar", "-javadoc.jar", ".module", ".pom")),
        ):
            files |= {f"{GROUP.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}{end}" for end in ends}
    return files


def pom_problems(text: str, artifact: str, version: str) -> list:
    pom = ElementTree.fromstring(text)

    def value(path):
        return (pom.findtext("/".join(POM + part for part in path.split("/"))) or "").strip()

    problems = [
        f"<{path}> is {value(path)!r}, not {wanted!r}"
        for path, wanted in (("groupId", GROUP), ("artifactId", artifact), ("version", version)) if value(path) != wanted
    ]
    required = ("name", "description", "url", "licenses/license/name", "licenses/license/url", "developers/developer/name",
                "scm/connection", "scm/developerConnection", "scm/url")
    problems += [f"<{path}> is missing" for path in required if not value(path)]
    for dependency in pom.iter(POM + "dependency"):
        name, wanted, scope = (dependency.findtext(POM + tag) or "" for tag in ("artifactId", "version", "scope"))
        if not wanted or "SNAPSHOT" in wanted:
            problems.append(f"the dependency on {name} has the version {wanted!r}")
        if name.removesuffix("-jvm") in NEVER_EXPORTED and scope != "runtime":
            problems.append(f"the dependency on {name} has the scope {scope!r}, not 'runtime'")
    return problems


def module_problems(text: str) -> list:
    problems = []
    for variant in json.loads(text)["variants"]:
        platform = variant["attributes"].get("org.jetbrains.kotlin.platform.type")
        if platform not in ("jvm", "common"):
            problems.append(f"the variant {variant['name']} is for {platform}")
        if variant["attributes"].get("org.gradle.usage") == "java-api":
            exported = {d["module"] for d in variant.get("dependencies", [])} & set(NEVER_EXPORTED)
            problems += [f"the variant {variant['name']} exports {module}" for module in sorted(exported)]
    return problems


def jar_problems(file: Path) -> list:
    with zipfile.ZipFile(file) as jar:
        names = jar.namelist()
        problems = [f"has {name}" for name in names if IOS.search(name)]
        problems += [f"has no {name}" for name in ("META-INF/LICENSE", "META-INF/NOTICE") if name not in names]
        for name in names:
            if name.endswith(".json") and IOS.search(jar.read(name).decode()):
                problems.append(f"{name} names an iOS target")
    return problems


def repository_problems(repository: Path, version: str, signed_by_key) -> list:
    """What is wrong with the files in [repository]. [signed_by_key] says whether a signature file is good."""
    found = {
        str(file.relative_to(repository)) for file in repository.rglob("*")
        if file.is_file() and not file.name.startswith("maven-metadata.xml") and file.suffix[1:] not in CHECKSUMS
    }
    expected = expected_files(version)
    wanted = expected | {f"{file}.asc" for file in expected}
    problems = [f"{file}: missing" for file in sorted(wanted - found)]
    problems += [f"{file}: not an artifact of this library's publication" for file in sorted(found - wanted)]
    for name in sorted(found & expected):
        file = repository / name
        here = []
        for checksum in CHECKSUMS:
            beside = file.with_name(f"{file.name}.{checksum}")
            if not beside.is_file() or beside.read_text().strip() != hashlib.new(checksum, file.read_bytes()).hexdigest():
                here.append(f"the {checksum} is missing or wrong")
        if f"{name}.asc" in found and not signed_by_key(repository / f"{name}.asc"):
            here.append("the signature is not one of the key")
        if file.suffix == ".jar":
            here += jar_problems(file)
        else:
            text = file.read_text()
            if IOS.search(text):
                here.append("names an iOS target")
            if file.suffix == ".pom":
                here += pom_problems(text, file.parent.parent.name, version)
            if file.suffix == ".module":
                here += module_problems(text)
        problems += [f"{name}: {problem}" for problem in here]
    return problems


def write_archive(repository: Path, version: str, archive: Path) -> None:
    """Every file with its signature and checksums, in the layout of the repository, without its maven-metadata.xml."""
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as bundle:
        for name in sorted(expected_files(version)):
            for end in ("", ".asc", *(f".{checksum}" for checksum in CHECKSUMS)):
                # A fixed time: the archive depends on the files alone.
                bundle.writestr(zipfile.ZipInfo(name + end, (1980, 2, 1, 0, 0, 0)), (repository / (name + end)).read_bytes())


class Gpg:
    def __init__(self, key: str, home: str = None):
        self.command = ["gpg", "--batch"] + (["--homedir", home] if home else [])
        self.home = home
        listed = self.run("--with-colons", "--fingerprint", "--list-secret-keys", key)
        lines = [line.split(":") for line in listed.stdout.splitlines()]
        primary = [line for line in lines if line[0] == "sec"]
        if listed.returncode or len(primary) != 1:
            raise BundleError(f"gpg has no secret key, or more than one, for {key!r}: name its fingerprint")
        if any(line[0] == "ssb" and "s" in line[11] and line[1] not in "re" for line in lines):
            raise BundleError("the key has a subkey that signs; Central checks signatures against the primary key alone")
        self.fingerprint = next(line[9] for line in lines if line[0] == "fpr")

    def run(self, *arguments, **options):
        return subprocess.run([*self.command, *arguments], capture_output=True, text=True, **options)

    def unlock(self) -> None:
        """Signs nothing once, here, where gpg can ask for the passphrase; its agent then has it for Gradle's calls."""
        environment = {**os.environ, "GPG_TTY": os.ttyname(0)} if sys.stdin.isatty() else None
        if self.run("--local-user", self.fingerprint, "--armor", "--detach-sign", "--output", "-", os.devnull, env=environment).returncode:
            raise BundleError("gpg cannot sign with the key")

    def signed(self, signature: Path) -> bool:
        checked = self.run("--status-fd", "1", "--verify", str(signature), str(signature.with_suffix("")))
        return checked.returncode == 0 and re.search(rf"^\[GNUPG:\] VALIDSIG {self.fingerprint} ", checked.stdout, re.M) is not None


def git(*arguments) -> str:
    return subprocess.run(["git", "-C", str(ROOT), *arguments], capture_output=True, text=True).stdout.strip()


def version_of_build() -> str:
    return re.search(r'^    version = "([^"]+)"$', (ROOT / "build.gradle.kts").read_text(), re.M)[1]


def is_release(version: str) -> bool:
    tagged = f"v{version}" in git("tag", "--points-at", "HEAD").splitlines()
    return re.fullmatch(r"[1-9]\d*\.\d+\.\d+", version) is not None and tagged and not git("status", "--porcelain")


def make(gpg: Gpg, throwaway: bool, gradle_arguments: list) -> Path:
    version = version_of_build()
    directory = ROOT / "build/publication"
    shutil.rmtree(directory, ignore_errors=True)
    gpg.unlock()
    command = ["./gradlew", "-Ptaloskmp.publication", f"-Psigning.gnupg.keyName={gpg.fingerprint}"]
    if gpg.home:
        command.append(f"-Psigning.gnupg.homeDir={gpg.home}")
    if subprocess.run([*command, *gradle_arguments, "publishAllPublicationsToBundleRepository"], cwd=ROOT).returncode:
        raise BundleError("the build failed")
    problems = repository_problems(directory / "repository", version, gpg.signed)
    if problems:
        raise BundleError("the publication is not what it should be:\n" + "\n".join(f"  {p}" for p in problems))
    release = is_release(version) and not throwaway
    archive = directory / f"talos-kmp-{version}{'' if release else '-rehearsal'}.zip"
    write_archive(directory / "repository", version, archive)
    return archive


def main(arguments: list) -> int:
    own, gradle_arguments = arguments, []
    if "--" in arguments:
        own, gradle_arguments = arguments[:arguments.index("--")], arguments[arguments.index("--") + 1:]
    parser = argparse.ArgumentParser(description="Makes the archive for a manual upload to Maven Central.")
    parser.add_argument("--key", metavar="FINGERPRINT")
    parser.add_argument("--throwaway-key", action="store_true")
    options = parser.parse_args(own)
    try:
        if bool(options.key) == options.throwaway_key:
            raise BundleError("a bundle is signed: name the key with --key FINGERPRINT, or rehearse with --throwaway-key")
        if options.key:
            archive = make(Gpg(options.key, os.environ.get("GNUPGHOME")), False, gradle_arguments)
        else:
            with tempfile.TemporaryDirectory(prefix="talos-kmp-key-") as home:
                try:
                    subprocess.run(
                        ["gpg", "--homedir", home, "--batch", "--quiet", "--passphrase", "", "--quick-generate-key",
                         "talos-kmp rehearsal <rehearsal@example.org>", "rsa3072", "sign", "1d"],
                        check=True, capture_output=True,
                    )
                    archive = make(Gpg("rehearsal@example.org", home), True, gradle_arguments)
                finally:
                    subprocess.run(["gpgconf", "--homedir", home, "--kill", "all"])
    except BundleError as error:
        print(f"bundle.py: {error}", file=sys.stderr)
        return 1
    print(f"{archive.relative_to(ROOT)}: {len(expected_files(version_of_build()))} files with their signatures and checksums.")
    if archive.stem.endswith("-rehearsal"):
        print("A rehearsal, not for upload: a release is 1.0.0 or later, from a clean tree at its tag, with your own key.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
