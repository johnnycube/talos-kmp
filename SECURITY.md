# Security policy

talos-kmp handles Talos client certificates, private keys and TLS trust decisions, so security reports are welcome
and taken seriously.

## Reporting a vulnerability

Please report vulnerabilities privately through GitHub's private vulnerability reporting:
open the repository's **Security** tab and choose **Report a vulnerability**
(<https://github.com/johnnycube/talos-kmp/security/advisories/new>).

Do not open a public issue, pull request or discussion for a vulnerability.

A useful report contains:

- the affected module and version or commit,
- what an attacker controls (for example a talosconfig, a Talos API response or a server certificate),
- the impact, and steps or a test that reproduce it.

I answer as soon as I can. Fixes are developed in a private fork of the advisory and
published together with the advisory once a fixed version is available. Reporters are credited unless they
prefer otherwise.

## Supported versions

Only the latest release receives security fixes. There are no long-term support branches.

## Releases

Every release is made by hand: a git tag signed with the maintainer's SSH key, and its notes. There are no binaries on
GitHub. From 1.0.0 on the JVM artifacts are on Maven Central. 1.0.0 was built on the maintainer's machine from its tag. From
1.0.1 on the workflow `release.yml` builds them from the tag and uploads them, and the maintainer publishes the upload in the
Central Portal. GitHub shows whether a tag's signature is valid.

What lets a tag reach Maven Central are two settings of the repository on GitHub: a ruleset lets nobody but the maintainer
create, move or delete a tag `v*`, and the job of `release.yml` runs in the environment `release`, which takes only tags `v*`
and waits for the maintainer's approval. The job also checks the tag's SSH signature against `.github/allowed_signers`, but
that file comes from the tag itself: the check finds a tag that is not what a release has to be, it is no gate of its own.

Every file on Maven Central is signed with the GnuPG key `F9C3E2329C2034ED0D2C4FFA398C902D77F63509` (RSA, the primary key signs). To check a file with its
`.asc` beside it:

```
gpg --keyserver keyserver.ubuntu.com --recv-keys F9C3E2329C2034ED0D2C4FFA398C902D77F63509
gpg --verify talos-kmp-client-jvm-1.0.0.jar.asc talos-kmp-client-jvm-1.0.0.jar
```

Gradle can do the same for every dependency with its
[dependency verification](https://docs.gradle.org/current/userguide/dependency_verification.html).

## Scope

In scope: everything in this repository, including the TLS trust and client identity handling in
`talos-kmp-client` (`TalosTls`, `TalosIdentity`), the talosconfig parsing and its limits in
`talos-kmp-config`, and the build's supply chain (Gradle wrapper, dependency verification, CI workflows).

Out of scope: vulnerabilities in Talos, in Bouncy Castle, OkHttp or Wire themselves. Report those upstream, but do
tell us if talos-kmp uses a dependency in a way that makes it exploitable.

## Warranty

talos-kmp is provided as is, without warranty. It is developed with the best intentions and with security in mind,
but no guarantees are given.
