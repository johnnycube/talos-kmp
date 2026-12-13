<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# talos-kmp, unreleased

A fix in the JVM transport and a limit in the build. The public API is unchanged.

## Changes

- **A TLS version alert after a request was written is no longer reported as `TlsVersionUnsupported`.** That type
  says that nothing was sent, so a write moves on to the next endpoint after it. The JVM transport gave it for a
  `protocol_version` alert whenever one came, also after the request had gone out, where the write may have reached
  the node. Now the type stays for a handshake refused before the request, as before; a version alert after it is a
  failure like any other after sending: `TalosException.UnknownOutcome` for a write, with no other endpoint tried, and
  a plain `TalosException.Unavailable` for a read. A handshake failure always comes before the request, and apid
  sends no such alert later, so this was not seen against Talos; only a peer that holds a certificate of the CA could
  send one after the handshake, since TLS 1.3 encrypts every alert after it.

## Build

- `ktlintCheck` and `ktlintFormat` run ktlint in a forked JVM with a heap of at most 1 GB. Without a limit that JVM
  could take a quarter of the machine's memory.

## Tests

- `TalosTlsVersionTest`: a version alert after the request went out is neither `TlsVersionUnsupported` for a read nor
  a reason for a write to move on (an unknown outcome, the second endpoint gets nothing); a write moves on from an
  endpoint that speaks only TLS 1.2, which got nothing.
