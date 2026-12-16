#!/usr/bin/env python3
"""Holds the public API to the dumps of a release, so that `updateKotlinAbi` alone cannot hide a break.

Standard library only, like matrix.py.

  api_baseline.py check           compares api/*.api of the modules with the baselines; exits with 1 on a break
  api_baseline.py take VERSION    writes today's dumps as the baseline of VERSION

compatibility/api-baseline/<version>/ has the JVM dumps of one release. Every baseline with the major version of the
build is held, so 1.1.0 adds one beside 1.0.0's. From 1.0.0 on each x.y.0 needs its own, and `take` never writes one a
second time. Before 1.0 there is one, and `take` replaces it: a 0.x release may still change the API.

What is held: the JVM dumps of MODULES. Not talos-kmp-protocol and not iOS (no .klib.api is read), as the README's "What
1.x will keep" says, and not what api-baseline/experimental.txt lists when a baseline is taken. checkKotlinAbi ties the
dumps in api/ to the compiled code.

What counts as a break, beside a class or a member that is gone, by the rules of the README:

  1  A constructor may turn `synthetic` (hidden) only when a public one takes its parameters, further ones after them, and
     has defaults. (PublicModelsTest refuses data classes.)
  2  An interface gets a new abstract member, or a new supertype, only when it is in LIBRARY_ONLY.
  3  An enum may get a constant, none may go.
  4  TalosException gets no new direct kind.
  5  A function with a further parameter is another function: the old one must stay, and stay visible.

A class may get supertypes, lose `final` or `abstract` and move a member up to a supertype; it may not go the other way.
What a dump does not show is not checked here: the value of a constant, a default, a parameter's name, nullability, the
order of an enum. For source code there are PublicApi.kt and PositionalCallsTest.kt.
"""

import argparse
import re
import shutil
import subprocess
import sys
from pathlib import Path

MODULES = ("talos-kmp-config", "talos-kmp-writes", "talos-kmp-client", "talos-kmp-testing")
PACKAGE = "io/github/johnnycube/taloskmp/"
# Rule 2. check_markers holds them to the opt-in on the interface.
LIBRARY_ONLY = {PACKAGE + name for name in ("client/TalosClient", "client/TalosWriterProvider", "writes/TalosWriter")}
# Rule 4.
FIXED_KINDS = PACKAGE + "client/TalosException"
# The public opt-in markers, none of which says "experimental".
MARKERS = {"TalosClientImplementation", "TalosWriterImplementation", "TalosWriteApi"}

HEADER = re.compile(r"^((?:\w+ )+)class (\S+)(?: : (.+))? \{$")
MEMBER = re.compile(r"^\t((?:\w+ )+)(fun|field) (\S+) (\S+)$")
PARAMETER = re.compile(r"\[*(?:[ZBCSIJFD]|L[^;]+;)")
MARKER = "Lkotlin/jvm/internal/DefaultConstructorMarker;"
VERSION = re.compile(r"(\d+)\.(\d+)\.(\d+)")


class BaselineError(Exception):
    pass


class Member:
    def __init__(self, modifiers, kind, name, descriptor):
        self.modifiers, self.name, self.descriptor = set(modifiers.split()), name, descriptor
        self.key = (kind, name, descriptor)
        self.text = f"{modifiers}{kind} {name} {descriptor}"

    @property
    def parameters(self):
        return PARAMETER.findall(self.descriptor[1:self.descriptor.index(")")])


class Type:
    def __init__(self, modifiers, name, supertypes):
        self.modifiers, self.name = set(modifiers.split()), name
        self.supertypes = supertypes.split(", ") if supertypes else []
        self.members = {}

    def constructors(self):
        return [m for m in self.members.values() if m.name == "<init>"]

    def callers_extend(self):
        """Whether code outside the library may implement it and so has to have every abstract member."""
        if "annotation" in self.modifiers:
            return False
        if "interface" in self.modifiers:
            return self.name not in LIBRARY_ONLY
        return "abstract" in self.modifiers and any("synthetic" not in c.modifiers for c in self.constructors())


def parse(text: str, source: str) -> dict:
    """The types of a JVM dump by name. A line it cannot read is an error: it would otherwise be held by nothing."""
    types, current = {}, None
    for number, line in enumerate(text.splitlines(), 1):
        header, member = HEADER.match(line), MEMBER.match(line)
        if header and current is None:
            current = types[header[2]] = Type(*header.groups())
        elif member and current is not None:
            found = Member(*member.groups())
            current.members[found.key] = found
        elif line == "}" and current is not None:
            current = None
        elif line:
            raise BaselineError(f"{source}:{number}: not a line of a JVM dump: {line}")
    if not types:
        raise BaselineError(f"{source}: no class in it")
    return types


def all_supertypes(name: str, world: dict) -> list:
    """Every supertype, nearest first, as far as the dumps know them."""
    found, queue = [], list(world[name].supertypes) if name in world else []
    while queue:
        supertype = queue.pop(0)
        if supertype not in found:
            found.append(supertype)
            queue += world[supertype].supertypes if supertype in world else []
    return found


def hidden_rightly(old: Member, now: Type) -> bool:
    """Rule 1: a public constructor takes what the hidden one took and more, and has defaults."""
    for new in now.constructors():
        count = len(new.parameters)
        if "synthetic" in new.modifiers or count <= len(old.parameters) or new.parameters[:len(old.parameters)] != old.parameters:
            continue
        twin = "(" + "".join(new.parameters) + "I" * ((count + 31) // 32) + MARKER + ")V"
        if ("fun", "<init>", twin) in now.members:
            return True
    return False


def member_problem(old: Member, owner: Type, now: Type, world: dict):
    new = now.members.get(old.key)
    if new is None and old.name != "<init>" and "static" not in old.modifiers:
        above = [world[s] for s in all_supertypes(now.name, world) if s in world]
        new = next((t.members[old.key] for t in above if old.key in t.members), None)
    if new is None:
        return "gone"
    lost, gained = old.modifiers - new.modifiers, new.modifiers - old.modifiers
    if "public" in lost:
        return "no longer public"
    if "static" in lost | gained:
        return "static or not has changed"
    if "abstract" in gained:
        return "now abstract"
    if "final" in gained and (old.key[0] == "field" or "final" not in owner.modifiers):
        return "now final"
    if "synthetic" in gained:
        if old.name != "<init>":
            return "now hidden"
        if not hidden_rightly(old, now):
            return "now hidden, and no public constructor takes its parameters and further ones, with defaults, after them"
    return None


def compare_type(old: Type, now: Type, world: dict) -> list:
    problems = []
    lost, gained = old.modifiers - now.modifiers, now.modifiers - old.modifiers
    if "public" in lost:
        problems.append("no longer public")
    for word in ("interface", "annotation"):
        if word in lost | gained:
            problems.append(f"{word} or not has changed")
    problems += [f"now {word}" for word in ("final", "abstract", "synthetic") if word in gained]
    supertypes = all_supertypes(now.name, world)
    problems += [f"no longer a {s}" for s in old.supertypes if s not in supertypes]
    for member in old.members.values():
        problem = member_problem(member, old, now, world)
        if problem:
            problems.append(f"{problem}: {member.text}")
    if old.callers_extend():
        problems += [f"a new supertype, and callers implement it: {s}" for s in now.supertypes if s not in old.supertypes]
        problems += [
            f"a new abstract member, and callers implement it: {m.text}"
            for key, m in now.members.items() if key not in old.members and "abstract" in m.modifiers
        ]
    return problems


def compare(old_dumps: dict, new_dumps: dict) -> list:
    """What code compiled against [old_dumps] (module to types) loses with [new_dumps]."""
    world = {name: t for types in new_dumps.values() for name, t in types.items()}
    problems = []
    for module, types in old_dumps.items():
        for name, old in types.items():
            now = new_dumps[module].get(name)
            found = ["the class is gone"] if now is None else compare_type(old, now, world)
            problems += [f"{module}: {name}: {p}" for p in found]
    before = {name for types in old_dumps.values() for name in types}
    if FIXED_KINDS in before:
        problems += [
            f"a new direct kind of TalosException, make it a subtype of one there is: {name}"
            for name, t in world.items() if FIXED_KINDS in t.supertypes and name not in before
        ]
    return problems


def check_markers(root: Path) -> list:
    """The dumps show no annotation, so the sources have to agree with LIBRARY_ONLY and MARKERS."""
    markers, library_only = set(), set()
    for module in MODULES:
        for file in sorted((root / module / "src").glob("*Main/**/*.kt")):
            text = file.read_text()
            markers |= set(re.findall(r"^@(?:kotlin\.)?RequiresOptIn\b[\s\S]*?^(public|internal) annotation class (\w+)", text, re.M))
            package = re.search(r"^package (\S+)", text, re.M)
            for name in re.findall(r"^@SubclassOptInRequired\(.*\)\s+(?:@.*\s+)*public (?:\w+ )*interface (\w+)", text, re.M):
                library_only.add(f"{package[1].replace('.', '/')}/{name}")
    public = {name for visibility, name in markers if visibility == "public"}
    problems = []
    if public != MARKERS:
        problems.append(
            f"the public opt-in markers are {sorted(public)}, MARKERS has {sorted(MARKERS)}: list what an experimental one "
            "marks in experimental.txt, then add it to MARKERS"
        )
    if library_only != LIBRARY_ONLY:
        problems.append(f"@SubclassOptInRequired is on {sorted(library_only)}, LIBRARY_ONLY has {sorted(LIBRARY_ONLY)}")
    return problems


def number(version: str) -> tuple:
    found = VERSION.match(version)
    if not found:
        raise BaselineError(f"not a version: {version}")
    return tuple(int(part) for part in found.groups())


class Repository:
    def __init__(self, root: Path):
        self.root = root
        self.baselines = root / "compatibility/api-baseline"

    def version(self) -> str:
        found = re.search(r'^    version = "([^"]+)"$', (self.root / "build.gradle.kts").read_text(), re.M)
        if not found:
            raise BaselineError("build.gradle.kts: no version")
        return found[1]

    def dump(self, module: str) -> Path:
        return self.root / module / "api" / f"{module}.api"

    def taken(self) -> list:
        return sorted((p.name for p in self.baselines.iterdir() if p.is_dir()), key=number)

    def read(self, path) -> dict:
        types = {}
        for module in MODULES:
            file = path(module)
            if not file.is_file():
                raise BaselineError(f"{file.relative_to(self.root)} is missing")
            types[module] = parse(file.read_text(), str(file.relative_to(self.root)))
        return types

    def check(self) -> list:
        version = self.version()
        major, minor, _ = number(version)
        held = [v for v in self.taken() if number(v)[0] == major]
        needed = f"{major}.{minor}.0"
        if not held or (major >= 1 and needed not in held):
            return [f"version {version} has no baseline: python3 compatibility/api_baseline.py take {needed if major else version}"]
        today = self.read(self.dump)
        problems = check_markers(self.root)
        for baseline in held:
            old = self.read(lambda module: self.baselines / baseline / f"{module}.api")
            problems += [f"{baseline}: {p}" for p in compare(old, today)]
        return problems

    def experimental(self) -> list:
        lines = (self.baselines / "experimental.txt").read_text().splitlines()
        return [line.strip() for line in lines if line.strip() and not line.startswith("#")]

    def released(self, version: str) -> bool:
        tag = ["git", "-C", str(self.root), "rev-parse", "--verify", "--quiet", f"refs/tags/v{version}"]
        return subprocess.run(tag, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0

    def take(self, version: str) -> None:
        if not VERSION.fullmatch(version):
            raise BaselineError(f"not a release's version: {version}")
        major, _, patch = number(version)
        directory = self.baselines / version
        if major >= 1:
            if patch:
                raise BaselineError(f"{version} is a patch release, which adds nothing to the API")
            if self.released(version):
                raise BaselineError(f"{version} is released: its baseline stays what it is in the tag v{version}")
            if directory.exists():
                raise BaselineError(
                    f"{version} has its baseline, which is never overwritten. If {version} was never released, delete "
                    f"{directory.relative_to(self.root)} first"
                )
        elif any(number(v)[0] >= 1 for v in self.taken()):
            raise BaselineError("there is a baseline of 1.x already")
        left_out = self.experimental()
        unused = set(left_out)
        written = {}
        for module in MODULES:
            text = self.dump(module).read_text()
            parse(text, module)
            written[module] = without(text, left_out, unused)
            parse(written[module], module)
        if unused:
            raise BaselineError(f"experimental.txt names what no dump has: {sorted(unused)}")
        for old in self.taken():
            if number(old)[0] == 0:
                shutil.rmtree(self.baselines / old)
        directory.mkdir()
        for module, text in written.items():
            (directory / f"{module}.api").write_text(text)


def without(text: str, entries: list, unused: set) -> str:
    """The dump without the classes and members that [entries] name."""
    kept, owner, dropping = [], "", False
    for line in text.splitlines(keepends=True):
        header, member = HEADER.match(line.rstrip("\n")), MEMBER.match(line.rstrip("\n"))
        names = []
        if header:
            owner = header[2]
            names = [e for e in entries if owner == e or owner.startswith(e + "$")]
            dropping = bool(names)
        elif member:
            names = [e for e in entries if e == f"{owner}.{member[3]} {member[4]}"]
        unused.difference_update(names)
        if not dropping and not names:
            kept.append(line)
        elif line == "}\n":
            dropping = False
    return "".join(kept)


def main(arguments: list, root: Path) -> int:
    parser = argparse.ArgumentParser(description="Holds the public API to the dumps of a release.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("check")
    commands.add_parser("take").add_argument("version")
    options = parser.parse_args(arguments)
    repository = Repository(root)
    try:
        if options.command == "take":
            repository.take(options.version)
            print(f"compatibility/api-baseline/{options.version} has today's dumps. Commit it.")
            return 0
        problems = repository.check()
    except BaselineError as error:
        print(f"api_baseline.py: {error}", file=sys.stderr)
        return 1
    if problems:
        print("The public API breaks what a release promised (README, \"What 1.x will keep\"):", file=sys.stderr)
        print("\n".join(f"  {p}" for p in problems), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:], Path(__file__).resolve().parent.parent))
