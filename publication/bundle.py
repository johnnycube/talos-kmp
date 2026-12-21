#!/usr/bin/env python3
"""Makes the archive for a manual upload to Maven Central. Uploads nothing and opens no connection of its own.

Standard library only; needs gpg. Arguments after `--` go to Gradle.

  bundle.py --throwaway-key      a rehearsal, signed with a key made for this run in a directory of its own, and deleted
  bundle.py --key FINGERPRINT    a rehearsal, signed with a key of your GnuPG
  bundle.py --key FINGERPRINT --release 1.0.0 --tag-key FILE
                                 the release. FILE is the public SSH key the tag v1.0.0 is signed with

Builds the publications of publication.gradle.kts into build/publication/repository, checks them, and writes
build/publication/talos-kmp-<version>.zip, with -rehearsal at the end of the name unless it is a release.

A rehearsal takes the working tree as it is. A release takes nothing from it: the tag is cloned into an empty folder under
build/, with no Git configuration, hook or attribute of this machine or checkout, its signature is checked against FILE, and
there `./gradlew build` and `api_baseline.py check --release` pass before anything is published. The baseline of each earlier
release has to be what its tag has. Gradle's own home and its cache are the machine's, but an init script there stops it, and
of Gradle's arguments after `--` a release takes only -D, -P, --max-workers= and --console=.

What is checked of every publication: that the files are exactly those of expected_files, each with its checksums and a good
signature by the key; that no file, POM, Gradle metadata or jar names an iOS target; that the jars have classes, sources and
the licences; the fields Central requires in a POM; that the list of what an artifact brings (its SBOM) is its own; that the
writes and the protocol types reach nobody's compile classpath through another module; and that every artifact has the others
of its version as constraints. Then a build of its own, publication/consumer, takes the artifacts by their coordinates, once
by Gradle's metadata and once by the POMs alone, compiles PublicApi.kt against them, makes a call, and asks for each at a
higher version, which has to raise all.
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
# How the name of the list of what an artifact brings ends, as the Maven plugin of CycloneDX names it too.
SBOM = "-cyclonedx.json"


class BundleError(Exception):
    pass


def expected_files(version: str) -> set:
    """The paths in the repository, without checksums and signatures."""
    files = set()
    for module in MODULES:
        for artifact, ends in (
            (module, (".jar", "-sources.jar", "-javadoc.jar", ".module", ".pom", "-kotlin-tooling-metadata.json")),
            (f"{module}-jvm", (".jar", "-sources.jar", "-javadoc.jar", ".module", ".pom", SBOM)),
        ):
            files |= {f"{GROUP.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}{end}" for end in ends}
    return files


def is_protocol(artifact: str) -> bool:
    """Generated from files under the MPL, whose text and name have to go with it."""
    return artifact.removesuffix("-jvm") == "talos-kmp-protocol"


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
    licences = [(licence.findtext(POM + "name") or "").strip() for licence in pom.iter(POM + "license")]
    wanted = ["Apache-2.0"] + ["MPL-2.0"] * is_protocol(artifact)
    if licences != wanted:
        problems.append(f"the licences are {licences}, not {wanted}")
    # Not those of dependencyManagement, the constraints: they bring nothing.
    for dependency in pom.iterfind(f"{POM}dependencies/{POM}dependency"):
        name, wanted, scope = (dependency.findtext(POM + tag) or "" for tag in ("artifactId", "version", "scope"))
        if not wanted or "SNAPSHOT" in wanted:
            problems.append(f"the dependency on {name} has the version {wanted!r}")
        if name.removesuffix("-jvm") in NEVER_EXPORTED and scope != "runtime":
            problems.append(f"the dependency on {name} has the scope {scope!r}, not 'runtime'")
    return problems


def module_problems(text: str, artifact: str, version: str) -> list:
    problems = []
    others = {module: version for module in MODULES if module != artifact.removesuffix("-jvm")}
    for variant in json.loads(text)["variants"]:
        # A variant that is in another artifact has its constraints there, and documentation has none.
        if "available-at" not in variant and variant["attributes"].get("org.gradle.category") == "library":
            constraints = {c["module"]: c["version"].get("requires")
                           for c in variant.get("dependencyConstraints", []) if c["group"] == GROUP}
            if constraints != others:
                problems.append(f"the variant {variant['name']} has the constraints {constraints}, not {others}")
        platform = variant["attributes"].get("org.jetbrains.kotlin.platform.type")
        if platform not in ("jvm", "common"):
            problems.append(f"the variant {variant['name']} is for {platform}")
        if variant["attributes"].get("org.gradle.usage") == "java-api":
            exported = {d["module"] for d in variant.get("dependencies", [])} & set(NEVER_EXPORTED)
            problems += [f"the variant {variant['name']} exports {module}" for module in sorted(exported)]
    return problems


def sbom_problems(text: str, artifact: str, version: str) -> list:
    """What is wrong with the list of what [artifact] brings: whose it is, and that it says version and licence of each."""
    sbom = json.loads(text)
    own, wanted = sbom["metadata"]["component"]["purl"], f"pkg:maven/{GROUP}/{artifact}@{version}"
    problems = [] if own == wanted else [f"is the list of {own}, not {wanted}"]
    if not sbom["components"]:
        problems.append("lists nothing, not even the standard library")
    for component in sbom["components"]:
        if "SNAPSHOT" in component["version"] or not component["licenses"]:
            problems.append(f"{component['purl']} is a snapshot or has no licence")
    return problems


def jar_problems(file: Path, artifact: str, version: str) -> list:
    with zipfile.ZipFile(file) as jar:
        names = jar.namelist()
        problems = [f"has {name}" for name in names if IOS.search(name)]
        texts = ["META-INF/LICENSE", "META-INF/NOTICE"] + ["META-INF/LICENSE-MPL-2.0"] * is_protocol(artifact)
        problems += [f"has no {name}, or an empty one" for name in texts if name not in names or not jar.read(name).strip()]
        if "META-INF/NOTICE" in names and f"tag v{version}," not in jar.read("META-INF/NOTICE").decode():
            problems.append(f"META-INF/NOTICE does not name the tag v{version}")
        # The artifact without -jvm has the metadata alone.
        content = {f"{artifact}-{version}.jar": ".class", f"{artifact}-{version}-sources.jar": ".kt"}.get(file.name)
        if artifact.endswith("-jvm") and content and not any(name.endswith(content) for name in names):
            problems.append(f"has no {content} file")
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
            here += jar_problems(file, file.parent.parent.name, version)
        else:
            text = file.read_text()
            if IOS.search(text):
                here.append("names an iOS target")
            if file.suffix == ".pom":
                here += pom_problems(text, file.parent.parent.name, version)
            if file.suffix == ".module":
                here += module_problems(text, file.parent.parent.name, version)
            if file.name.endswith(SBOM):
                here += sbom_problems(text, file.parent.parent.name, version)
        problems += [f"{name}: {problem}" for problem in here]
    return problems


def raised(value, version: str, higher: str):
    """The Gradle metadata [value] of this library at [version] as that of [higher]."""
    if isinstance(value, list):
        return [raised(item, version, higher) for item in value]
    if not isinstance(value, dict):
        return value
    value = {name: raised(item, version, higher) for name, item in value.items()}
    if value.get("group") == GROUP:
        value["version"] = {"requires": higher} if isinstance(value["version"], dict) else higher
    if "url" in value:
        value["url"] = value["url"].replace(f"/{version}/", f"/{higher}/").replace(f"-{version}", f"-{higher}")
    return value


def write_next(repository: Path, version: str, directory: Path) -> str:
    """A copy of [repository] in [directory] as the minor version after [version], which a consumer can ask for; its version."""
    major, minor = re.match(r"(\d+)\.(\d+)\.", version).groups()
    higher = f"{major}.{int(minor) + 1}.0"
    for name in expected_files(version):
        if name.endswith((".module", ".pom", ".jar")) and not name.endswith(("-sources.jar", "-javadoc.jar")):
            content = (repository / name).read_bytes()
            if name.endswith(".module"):
                content = json.dumps(raised(json.loads(content), version, higher)).encode()
            if name.endswith(".pom"):
                ours = rf"(<groupId>{GROUP}</groupId>\s*<artifactId>[^<]*</artifactId>\s*<version>){re.escape(version)}<"
                content = re.sub(ours, rf"\g<1>{higher}<", content.decode()).encode()
            file = directory / name.replace(f"/{version}/", f"/{higher}/").replace(f"-{version}", f"-{higher}")
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(content)
    return higher


def consume(root: Path, version: str, gradle_arguments: list) -> None:
    """Builds and runs publication/consumer of [root] against the repository that publish made there."""
    consumer = root / "build/publication/consumer"
    shutil.copytree(root / "publication/consumer", consumer, ignore=shutil.ignore_patterns("build", ".gradle", ".kotlin"))
    shutil.copy(root / "consumer-check/src/test/kotlin/io/github/johnnycube/taloskmp/consumer/PublicApi.kt", consumer / "src")
    (consumer / "gradle").mkdir()
    shutil.copy(root / "gradle/libs.versions.toml", consumer / "gradle")
    # The same sums as in the main build, and none for what that has just made.
    sums = (root / "gradle/verification-metadata.xml").read_text()
    own_group = f'<trusted-artifacts>\n         <trust group="{GROUP}"/>'
    (consumer / "gradle/verification-metadata.xml").write_text(sums.replace("<trusted-artifacts>", own_group, 1))
    higher = write_next(consumer.parent / "repository", version, consumer.parent / "next")
    command = ["./gradlew", "-p", str(consumer), *gradle_arguments, f"-Ptaloskmp.version={version}", f"-Ptaloskmp.next={higher}", "check"]
    if subprocess.run(command, cwd=root).returncode:
        raise BundleError("a project that takes the artifacts by their coordinates fails: see publication/consumer")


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


def version_of_build(root: Path) -> str:
    return re.search(r'^    version = "([^"]+)"$', (root / "build.gradle.kts").read_text(), re.M)[1]


def git(*arguments):
    """Git without any setting of this machine or its environment."""
    environment = {name: value for name, value in os.environ.items() if not name.startswith("GIT_")}
    environment |= {"GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1", "GIT_ATTR_NOSYSTEM": "1", "GIT_NO_REPLACE_OBJECTS": "1"}
    return subprocess.run(["git", *arguments], capture_output=True, text=True, env=environment)


def checkout_of_tag(source: Path, version: str, tag_key: Path, directory: Path) -> None:
    """A clone of [source] in [directory], at the tag of [version], signed with [tag_key]. Git's settings do not count."""
    tag = f"v{version}"
    cloned = git("clone", "--quiet", "--no-checkout", "--no-local", "--template=", str(source), str(directory))
    if cloned.returncode:
        raise BundleError(f"git cannot clone {source}: {cloned.stderr.strip()}")
    # A signed tag keeps its signature under another name: the one inside has to be this one.
    named = git("-C", str(directory), "for-each-ref", "--format=%(objecttype) %(tag) %(*objecttype)", f"refs/tags/{tag}")
    if named.stdout.strip() != f"tag {tag} commit":
        raise BundleError(f"there is no signed tag {tag}")
    key = tag_key.read_text().split()
    if len(key) < 2 or not key[0].startswith(("ssh-", "sk-", "ecdsa-")):
        raise BundleError(f"{tag_key} is no public SSH key")
    with tempfile.NamedTemporaryFile("w", suffix=".signers") as signers:
        signers.write(f'maintainer namespaces="git" {key[0]} {key[1]}\n')
        signers.flush()
        settings = ("gpg.format=ssh", "gpg.ssh.program=ssh-keygen", f"gpg.ssh.allowedSignersFile={signers.name}", "gpg.minTrustLevel=fully")
        checked = git("-C", str(directory), *(part for setting in settings for part in ("-c", setting)), "verify-tag", tag)
    if checked.returncode:
        raise BundleError(f"the tag {tag} is not signed with {tag_key}: {checked.stderr.strip()}")
    if git("-C", str(directory), "checkout", "--quiet", "--detach", f"refs/tags/{tag}^{{commit}}").returncode:
        raise BundleError(f"git cannot check out {tag}")


def gradle_problem(arguments: list):
    """What in [arguments], the environment or Gradle's home could put other code into the build of a release."""
    taken = ("-D", "-P", "--max-workers=", "--console=")
    refused = [argument for argument in arguments if not argument.startswith(taken) or argument in taken]
    if refused:
        return f"a release gives Gradle only {', '.join(taken)}, not {' '.join(refused)}"
    options = [os.environ.get(name, "") for name in ("GRADLE_OPTS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS")]
    if any("gradle.user.home" in text for text in (*arguments, *options)):
        return "a release names Gradle's home by GRADLE_USER_HOME alone"
    home = Path(os.environ.get("GRADLE_USER_HOME") or Path.home() / ".gradle")
    scripts = [*home.glob("init.gradle*"), *home.glob("init.d/*.gradle*")]
    return f"an init script would change the build of a release: {scripts[0]}" if scripts else None


def baseline_problems(clone: Path, version: str) -> list:
    """The baselines in [clone] of releases before [version] that are not what their tags have."""
    problems = []
    for folder in sorted((clone / "compatibility/api-baseline").glob("[0-9]*")):
        path = f"compatibility/api-baseline/{folder.name}"
        trees = [git("-C", str(clone), "rev-parse", "--verify", f"{commit}:{path}") for commit in (f"refs/tags/v{folder.name}", "HEAD")]
        if folder.name != version and (trees[0].returncode or trees[0].stdout != trees[1].stdout):
            problems.append(f"{path} is not what the tag v{folder.name} has")
    return problems


def publish(root: Path, gpg: Gpg, gradle_arguments: list) -> Path:
    """Builds and checks the publication of the sources in [root]; the folder with the repository."""
    directory = root / "build/publication"
    shutil.rmtree(directory, ignore_errors=True)
    command = ["./gradlew", "-Ptaloskmp.publication", f"-Psigning.gnupg.keyName={gpg.fingerprint}"]
    if gpg.home:
        command.append(f"-Psigning.gnupg.homeDir={gpg.home}")
    if subprocess.run([*command, *gradle_arguments, "publishAllPublicationsToBundleRepository"], cwd=root).returncode:
        raise BundleError("the build failed")
    problems = repository_problems(directory / "repository", version_of_build(root), gpg.signed)
    if problems:
        raise BundleError("the publication is not what it should be:\n" + "\n".join(f"  {p}" for p in problems))
    consume(root, version_of_build(root), gradle_arguments)
    return directory / "repository"


def rehearse(gpg: Gpg, gradle_arguments: list) -> Path:
    gpg.unlock()
    version = version_of_build(ROOT)
    repository = publish(ROOT, gpg, gradle_arguments)
    archive = repository.parent / f"talos-kmp-{version}-rehearsal.zip"
    write_archive(repository, version, archive)
    return archive


def release(gpg: Gpg, version: str, tag_key: Path, gradle_arguments: list) -> Path:
    if not re.fullmatch(r"[1-9]\d*\.\d+\.\d+", version):
        raise BundleError(f"{version} is no release: the first is 1.0.0")
    problem = gradle_problem(gradle_arguments)
    if problem:
        raise BundleError(problem)
    # To fail now and not after the build.
    gpg.unlock()
    (ROOT / "build").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="release-", dir=ROOT / "build") as directory:
        clone = Path(directory) / "talos-kmp"
        checkout_of_tag(ROOT, version, tag_key, clone)
        if version_of_build(clone) != version:
            raise BundleError(f"the tag v{version} has the version {version_of_build(clone)}")
        if (clone / "publication/bundle.py").read_bytes() != Path(__file__).read_bytes():
            raise BundleError(f"this script is not the one of the tag v{version}")
        problems = baseline_problems(clone, version)
        if problems:
            raise BundleError("\n  ".join(problems))
        # The first ties the dumps to the code, the second to the baseline.
        for command in (
            ["./gradlew", *gradle_arguments, "build"],
            [sys.executable, "-B", "compatibility/api_baseline.py", "check", "--release"],
        ):
            if subprocess.run(command, cwd=clone).returncode:
                raise BundleError(f"in the checkout of v{version} this failed: {' '.join(command)}")
        archive = ROOT / f"build/publication/talos-kmp-{version}.zip"
        archive.unlink(missing_ok=True)
        # The agent may have forgotten the passphrase during the build.
        gpg.unlock()
        repository = publish(clone, gpg, gradle_arguments)
        archive.parent.mkdir(exist_ok=True)
        write_archive(repository, version, archive)
    return archive


def main(arguments: list) -> int:
    own, gradle_arguments = arguments, []
    if "--" in arguments:
        own, gradle_arguments = arguments[:arguments.index("--")], arguments[arguments.index("--") + 1:]
    parser = argparse.ArgumentParser(description="Makes the archive for a manual upload to Maven Central.")
    parser.add_argument("--key", metavar="FINGERPRINT")
    parser.add_argument("--throwaway-key", action="store_true")
    parser.add_argument("--release", metavar="VERSION")
    parser.add_argument("--tag-key", metavar="FILE", type=Path)
    options = parser.parse_args(own)
    try:
        if bool(options.key) == options.throwaway_key:
            raise BundleError("a bundle is signed: name the key with --key FINGERPRINT, or rehearse with --throwaway-key")
        if bool(options.release) != bool(options.tag_key) or options.release and options.throwaway_key:
            raise BundleError("a release needs all of --key FINGERPRINT --release VERSION --tag-key FILE")
        if options.key:
            gpg = Gpg(options.key, os.environ.get("GNUPGHOME"))
            if options.release:
                archive = release(gpg, options.release, options.tag_key.resolve(), gradle_arguments)
            else:
                archive = rehearse(gpg, gradle_arguments)
        else:
            with tempfile.TemporaryDirectory(prefix="talos-kmp-key-") as home:
                try:
                    subprocess.run(
                        ["gpg", "--homedir", home, "--batch", "--quiet", "--passphrase", "", "--quick-generate-key",
                         "talos-kmp rehearsal <rehearsal@example.org>", "rsa3072", "sign", "1d"],
                        check=True, capture_output=True,
                    )
                    archive = rehearse(Gpg("rehearsal@example.org", home), gradle_arguments)
                finally:
                    subprocess.run(["gpgconf", "--homedir", home, "--kill", "all"])
    except BundleError as error:
        print(f"bundle.py: {error}", file=sys.stderr)
        return 1
    print(f"{archive.relative_to(ROOT)}: {len(expected_files('x'))} files with their signatures and checksums.")
    if not options.release:
        print("A rehearsal, not for upload: see --release.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
