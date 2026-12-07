# Compatibility

Which talos-kmp version can talk to which Talos version. As of 7 December 2026.

A cell has one of three states:

| State | Meaning |
| --- | --- |
| **tested** | A live test of that library version ran against a cluster of that Talos minor and passed, and the run is recorded: library commit, server version, result per test |
| **expected** | No recorded test. The API calls and resource types that library version uses exist in that Talos minor, see "What decides compatibility" |
| **not supported** | Older than the tested range. It may work; nobody checks it and nothing is promised |

(?) marks a statement that is not confirmed. The test matrix of the plan settles it.

## Matrix

| talos-kmp | older | 1.12 | 1.13 | 1.14 |
| --- | --- | --- | --- | --- |
| 0.1.0 | not supported | expected (?) | expected (?) | expected (1) |
| 0.1.1 | not supported | expected (?) | expected (?) | expected (2) |
| next (`main`) | not supported | expected (?) | expected (?) | expected |

No cell is "tested": no live run has been recorded with its server version so far.

The three numbered columns are the three newest Talos minors: the window talos-kmp tests, decided by the owner on
7 December 2026. Older versions are outside the tested range; nothing is promised for them. 1.14 is the newest
minor this repository has met: the vendored protocol files and `talosctl` on the development machine are v1.14.7.
Whether a newer minor exists was not checked.

1.12 and 1.13 are "expected (?)" because since when Talos has each call and resource type below was not looked up.

1. 0.1.0 on 1.14: `LiveTalosTest` (`talos-kmp-client`, `jvmTest`) ran by hand against a throwaway docker cluster,
   and one call failed: `machineStatus`, fixed in 0.1.1. The test runs every call of the client against every node
   that discovery lists. Commit 6dca216 records that `machineStatus` was answered `NotFound` on every node, because
   0.1.0 asked for the resource under the wrong id. Use 0.1.1.
2. 0.1.1 on 1.14: the same test passed by hand against a throwaway docker cluster (commit 6dca216, before the tag).
   poctos records its own gateway test on talos-kmp 0.1.1 against a throwaway docker cluster with one control plane
   and one worker and an `os:reader` talosconfig (the maintainer's task list, P1-3).

Neither cell is "tested": both runs were made by hand, no log is kept, and the Talos version of those clusters was
not recorded. That they ran on 1.14 is taken from three facts: `talosctl cluster create` starts the image of its
own version unless told otherwise, and `talosctl` on that machine is v1.14.7; the README records a check by hand on
the Android emulator against "a Talos v1.14.7 node"; the protocol files are vendored from v1.14.7. The test matrix
replaces this with a recorded version per run.

CI does not set `TALOS_KMP_IT_TALOSCONFIG`, so it does not run the live test (`.github/workflows/ci.yml`).

## What decides compatibility

What the library asks of a Talos machine. Since when Talos has each call or resource type was not looked up; every
"since" is to be confirmed by the test matrix (?). The protocol types are generated from the Talos v1.14.7 files in
`talos-kmp-api/src/commonMain/proto/`.

| What | Used by | Notes |
| --- | --- | --- |
| apid on port 50000: gRPC over HTTP/2, mutual TLS 1.3, server certificates signed with Ed25519, the `node` metadata | Every call | The transport runs on Bouncy Castle's JSSE. A Talos version that changed the port, the TLS version or the routing by `node` would break every call |
| `machine.MachineService/Version` | `version` | |
| `machine.MachineService/Hostname` | `hostname` | |
| `machine.MachineService/ServiceList` | `services` | |
| `machine.MachineService/Memory` | `memory` | |
| `machine.MachineService/LoadAvg` | `loadAverage` | |
| `machine.MachineService/EtcdMemberList` | `etcdMembers` | Control plane nodes only |
| `machine.MachineService/EtcdStatus` | `etcdStatus` | Control plane nodes only |
| `cosi.resource.State/Get` through apid | `machineStatus` | The `Get` and `List` subset of the COSI `State` service, written against `cosi-project/runtime` v1.16.3 |
| `cosi.resource.State/List` through apid | `clusterMembers` | A server stream, read to its end |
| `machine.MachineService/Logs` | `logs` | A server stream of chunks; with `follow` it stays open. Asked with namespace `system` and the containerd driver. The library relies on `tail_lines`: negative for everything, 0 for no old line |
| `machine.MachineService/Dmesg` | `dmesg` | A server stream, with `follow` and `tail` |
| `machine.MachineService/LogsContainers` | `logIds` | |
| Resource type `MachineStatuses.runtime.talos.dev`, namespace `runtime`, id `machine` | `machineStatus` | Decoded as `MachineStatusSpec`: stage, ready, unmet conditions |
| Resource type `Members.cluster.talos.dev`, namespace `cluster` | `clusterMembers` | Decoded as `MemberSpec`. Needs cluster discovery to be on |
| Roles in the client certificate | Every call | Talos decides per call which role may make it. poctos's live test ran with an `os:reader` talosconfig; which of the calls above a given Talos minor allows to `os:reader` is for the test matrix to record |

Known from the vendored files, for the write calls of the roadmap: `machine.MachineService/Upgrade` is marked
deprecated in v1.14.7, with its removal announced for v1.18 and the `LifecycleService` named as the replacement.
`ImageList` and `ImagePull` carry the same mark; the library does not use them.

Protobuf lets a server add fields and enum values without breaking an older client, so a newer Talos minor is
"expected" as long as it keeps these calls and resource types. An unknown machine stage or machine type from a newer
server is a case the test matrix has to show.

## Plan

The support policy in part 3 is decided. Parts 1 and 2 are PROPOSED: they are the plan for an implementation step
and change with what that step finds.

### 1. A version test matrix

Its own implementation step, planned as the one after the step in work (followed streams).

- **Scope:** one throwaway cluster per supported Talos minor, the whole live test against each.
- **Tool:** `talosctl cluster create` in docker with the Talos image of each minor, one control plane and one
  worker, with its own `HOME` and state directory so that nothing touches `~/.talos`, as
  `../poctos/CONTRIBUTING.md` shows it. Whether one `talosctl` creates clusters of every supported minor or each minor
  needs its own `talosctl` is for the step to find out.
- **Workflow:** `.github/workflows/compatibility.yml`, one job per minor, `fail-fast` off. Triggers: a weekly
  `schedule` on `main`, `workflow_dispatch` with a `ref` input, and `workflow_call`.
- **The gate before a tag:** talos-kmp has no release workflow; its tags are made by hand, and poctos builds
  against the tag named in its `.github/talos-kmp-ref`. Until the library has a release workflow that calls
  `compatibility.yml`, the gate is a rule: a green run of the workflow for the commit that gets the tag. Nothing
  enforces it until then.
- **Role:** the read calls run with an `os:reader` talosconfig, made from the cluster's admin talosconfig with
  `talosctl config new --roles os:reader`. The write calls of the roadmap (reboot, shutdown, upgrade) need more.
  They get their own test with an `os:operator` and an `os:admin` talosconfig, and the run records which role each
  call needs.
- **Fixtures:** none. The cluster is the fixture; the etcd calls run on the control plane node.
- **The test has to change first.** `LiveTalosTest` is two tests, one for the unary and list calls and one for the
  log streams. Since 0.2.0 both skip with an assumption when `TALOS_KMP_IT_TALOSCONFIG` is not set, so a run
  without a cluster is reported as skipped and not as passed. For the matrix it is split into one test per call
  and fails inside the matrix when the variable is missing.
- **What a run records,** one file per minor: the library commit, the `talosctl` version, the Talos tag every node
  reports through `Version` (not the image tag), and per test passed, failed or skipped. The files are kept as
  workflow artifacts.
- **A skipped test never yields "tested".** A minor is "tested" for a library version only if every test ran and
  passed there.

### 2. The matrix is generated

- A script in this repository (`scripts/compatibility-matrix`, name proposed) reads the result files and rewrites
  the table of this file between two markers. With `--check` it fails when the committed table differs; CI runs
  that.
- At a release the result files of the run for the release candidate are committed under
  `docs/compatibility/<version>/`, in the release commit, together with the regenerated table. The files name the
  commit they tested.
- Rows of released versions are frozen at the release: they are generated from the committed files of that version
  and never rewritten. The rows of 0.1.0 and 0.1.1 stay as written above. The row "next" comes from the latest
  scheduled run on `main`.
- The notes of every release state the tested range, for example "tested against Talos 1.12 to 1.14".

### 3. Support policy

Decided by the owner on 7 December 2026:

- talos-kmp tests the three newest Talos minors.
- A Talos version is dropped only in a minor release of the library.
- The supported range is part of the 1.0 promise.

Until step 1 is done, read "expected" as "not yet tested".
