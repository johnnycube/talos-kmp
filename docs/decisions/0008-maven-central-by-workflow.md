# 0008: From 1.0.1 a workflow uploads to Maven Central, and the maintainer publishes

Date: 21 December 2026 (after 1.0.0). Status: accepted. Replaces the upload by hand of [0007](0007-maven-central-after-the-tag.md)
from 1.0.1 on.

## Question

For 1.0.0 a script of our own, `publication/bundle.py`, made an archive on the maintainer's machine, and the archive was
uploaded by hand in the portal. Should every release stay a manual upload with that script?

## Decision

No. The Gradle plugin `com.vanniktech.maven.publish`, the usual way to publish a Kotlin Multiplatform library to the Central
Portal, makes and uploads the publications. `.github/workflows/release.yml` runs it on a signed release tag:

- The gates are two settings on GitHub: a ruleset lets only the maintainer create, move or delete tags `v*`, and the job runs
  in the environment `release`, which takes only tags `v*`, waits for the maintainer's approval and holds the secrets (user
  token and signing key). No other job sees them, and in the job only the step that uploads.
- It checks the tag's signature against `.github/allowed_signers`, its version and that it is on `main`, builds and checks as
  CI does, rehearses the publication with a throwaway key, and only then uploads. The signature check is one of
  consistency, no gate: the file comes from the tag it checks.
- The deployment is not published by itself (`automaticRelease = false`): the maintainer looks at it in the portal and presses
  Publish, the one step that cannot be undone.

What `bundle.py` checked is now Gradle's: `checkPublication` and `publication/consumer`, which CI runs on every commit with a
throwaway key. `bundle.py` is gone.

## What follows

- A plugin by another author runs in the build of a release, with the signing key and the token. That is an exception to
  [0006](0006-tools-without-plugins.md): it is pinned in the version catalog and its sums are in
  `gradle/verification-metadata.xml`, and the root build applies it only with `-Ptaloskmp.publication`.
- The signing key is in a GitHub secret as well as in its backup.
- The upload follows the tag within minutes; what the tag says of Maven Central still has to be true before the maintainer
  publishes.
- 1.0.0 went to Maven Central by hand, from its tag, as 0007 says; it is there since 21 December 2026.
