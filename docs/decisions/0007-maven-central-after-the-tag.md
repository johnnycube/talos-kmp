# 0007: The upload to Maven Central can come after the tag

Date: 20 December 2026 (after 0.8.0). Status: accepted; from 1.0.1 on the upload is by workflow,
[0008](0008-maven-central-by-workflow.md). 1.0.0 is on Maven Central since 21 December 2026.

## Question

1.0.0 is the first version for Maven Central. The archive can be made and checked, but the upload needs an account, a signing key
and a backup of it, and what is published there can never be taken back. Should the release of 1.0.0 wait for them?

## Decision

No. The release is the signed tag and its notes. The upload is a step of its own: 1.0.0 follows on Maven Central from its tag, by
hand, with no date set. What is published stays as in [0004](0004-jvm-artifacts-only.md).

## What follows

- The promise of 1.x starts with the tag v1.0.0, not with the upload.
- `publication/bundle.py` builds from a clone of the tag, so the artifacts are the tag's, however late they come. The tag cannot move,
  so the archive is rehearsed on its commit before it is made.
- What the tag says of Maven Central has to be true before the upload and after it.
- The coordinates in the README are the published ones. With an included build Gradle puts the checkout in their place, so an app
  keeps its dependency line when the artifacts are there.
