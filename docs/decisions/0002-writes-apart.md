# 0002: The writes are an artifact of their own, behind a check

Date: 9 December 2026 (0.3.0). The upgrade call left with 0.5.0. Status: accepted.

## Question

A module that only shows a cluster must not be able to reboot it by mistake. And one that writes has to be sure, at the last
moment, that the write is still wanted and goes where it should.

## Decision

`TalosClient` only reads. The writes are in `talos-kmp-writes`, with an opt-in marker, and the client does not export it: on the
JVM a module that does not declare it cannot name the writer. A writer exists only with a `SendCheck`, which is asked right before
every attempt with what is about to leave. There is no default check and no generic "call anything".

A write is sent at most once. When nobody can know whether it arrived, the caller is told exactly that.

Reset, the machine configuration and the etcd operations are left out on purpose.

## What follows

- On Kotlin/Native and in shared metadata compilations only the marker stands, because the artifact is visible there.
- Tests hold the fence from four sides: the compiler (`consumer-check`), the ABI, the source and the paths at run time. They are
  listed in CONTRIBUTING.md, "Writes and trust".
