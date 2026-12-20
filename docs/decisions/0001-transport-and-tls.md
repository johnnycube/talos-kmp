# 0001: Wire and OkHttp for gRPC, Bouncy Castle for TLS

Date: 6 December 2026 (0.1.0); TLS 1.3 alone since 0.2.0. Status: accepted.

## Question

apid speaks gRPC over HTTP/2 with mutual TLS. Talos up to 1.14 signs its certificates with Ed25519, which Android's own TLS does not
offer: the handshake fails there.

## Decision

Wire generates the protocol types and speaks gRPC, over OkHttp. TLS is Bouncy Castle's JSSE on every JVM, not only on Android. The
client offers TLS 1.3 alone. A key that the platform holds signs in its own provider.

## What follows

- The TLS setup that the tests run on the desktop is the one an Android app uses. The README has the R8 rules for it.
- The client's API has no generated type. Only what the client calls is generated.
- Security fixes of Bouncy Castle, OkHttp and Okio concern every user: CI looks for known vulnerabilities in them each week.
- iOS needs a transport of its own, see [0004](0004-jvm-artifacts-only.md).
