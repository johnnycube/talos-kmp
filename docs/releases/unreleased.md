<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# talos-kmp, unreleased

## Build

- `detektCheck` looks for faults. `build` also holds the line coverage of each module, and checks the licences of what the
  library brings and that the code uses it. `writeSbom` lists it for each module, as CycloneDX. Once the
  artifacts are published, the list is beside each JVM artifact, with the classifier `cyclonedx`.
- `mise.toml` names the JDK and the tools of a developer and of CI. `.pre-commit-config.yaml` has the checks of a commit.

## Documentation

- The README and `SECURITY.md` say that the library is provided as is: developed with the best intentions and with security in
  mind, but without guarantees.
- `docs/ARCHITECTURE.md` shows on one page how the library is put together, and `docs/decisions/` why.
