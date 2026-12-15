<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# talos-kmp, unreleased

The public API is unchanged.

## Changes

- **The mount filesystems `nfs` and `tmpfs` of Talos 1.15 have their names** in `Mount.filesystem`; before, they were
  their numbers, "8" and "9". The vendored protocol files stay at v1.14.7.

## Compatibility

- **Talos 1.15, a preview.** 1.15 is not released; the supported range stays 1.12 to 1.14. The live test, 22 tests,
  passed on the prerelease v1.15.0-rc.0 with an `os:reader`, an `os:operator` and an `os:admin` talosconfig, on the
  development machine. The final 1.15.0 may still differ and gets its own run.
- **New clusters of Talos 1.15 have other keys.** `talosctl` 1.15 makes the CA, the server certificates and the client
  key of a talosconfig with ECDSA on P-384 instead of Ed25519; a cluster that is upgraded keeps its CA until `talosctl
  rotate-ca`, which in 1.15 makes a P-384 one. The library needed no change for it. A cluster made with the new option
  `--with-pqc` has ML-DSA keys, which the library refuses ("unsupported client key algorithm").
- **1.14 is now v1.14.8** in the test matrix; the same three runs passed on it.
- **A Talos minor can leave the test matrix without taking its results along.** `compatibility/versions.json` has closed
  minors, which stay columns, and previews, which are shown apart and never as tested. Runs of commits after the last
  release have a table of their own in `docs/COMPATIBILITY.md`, which also has the steps of moving the window to 1.13 to
  1.15.
