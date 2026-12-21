# Decisions

Why some things are as they are. A record is short: what the question was, what was decided, and what follows from it. A decision
that changes gets a new record, and the old one says which. The rules that follow stand in
[CONTRIBUTING.md](../../CONTRIBUTING.md), what is planned in the [roadmap](../ROADMAP.md).

The records were written on 20 December 2026. Those of older decisions come from the release notes and the history.

| | Decision | Since |
| --- | --- | --- |
| [0001](0001-transport-and-tls.md) | Wire and OkHttp for gRPC, Bouncy Castle for TLS | 0.1.0 |
| [0002](0002-writes-apart.md) | The writes are an artifact of their own, behind a check | 0.3.0 |
| [0003](0003-api-that-can-grow.md) | An API that can grow: no data classes, no foreign implementations | 0.5.0 |
| [0004](0004-jvm-artifacts-only.md) | 1.0 publishes the JVM artifacts only | 0.5.0 |
| [0005](0005-three-talos-minors.md) | The three newest Talos minors are supported | 0.2.0 |
| [0006](0006-tools-without-plugins.md) | Checks run from pinned artifacts, not from Gradle plugins | after 0.8.0 |
| [0007](0007-maven-central-after-the-tag.md) | The upload to Maven Central can come after the tag | after 0.8.0 |
| [0008](0008-maven-central-by-workflow.md) | From 1.0.1 a workflow uploads to Maven Central, and the maintainer publishes | after 1.0.0 |
