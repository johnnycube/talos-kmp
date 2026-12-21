# 0004: 1.0 publishes the JVM artifacts only

Date: 15 December 2026 (0.5.0). Status: accepted. When they are published: [0007](0007-maven-central-after-the-tag.md).

## Question

The common code compiles for iOS, but Wire's gRPC client has no HTTP/2 engine there, so no client can connect. Should 1.0 publish
iOS artifacts?

## Decision

No. The targets stay in the build, so that the common code keeps compiling for them. A publication leaves them out, and
`checkPublication` (`publication/bundle.py` up to 1.0.0) fails when anything in it names iOS. Nothing at all is published
before 1.0.

## What follows

- iOS can come later beside the JVM artifacts without a change for anybody.
- The promise of 1.x covers the JVM artifacts, which Android uses.
