# 0005: The three newest Talos minors are supported

Date: 7 December 2026 (0.2.0). Status: accepted.

## Question

Which Talos versions does a version of the library work with, and how does anybody know?

## Decision

The three newest minors, each tested against a cluster in docker for a release. A minor is dropped only in a minor release of the
library. "Tested" means that there is a result file in `docs/compatibility/`; the matrix is generated from them.

## What follows

- `compatibility/versions.json` is the one place that names the minors, with the checksum of each `talosctl` and the digest of each
  image.
- A prerelease is a preview and never "supported". The policy is in [COMPATIBILITY.md](../COMPATIBILITY.md).
