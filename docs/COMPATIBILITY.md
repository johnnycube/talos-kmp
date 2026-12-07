# Compatibility

Which talos-kmp version can talk to which Talos version. As of 7 December 2026.

A cell has one of three states:

| State | Meaning |
| --- | --- |
| **tested** | A live test of that library version ran against a cluster of that Talos minor. "Evidence" names the test and the cluster |
| **expected** | No test ran. The API calls and resource types that library version uses exist in that Talos minor, see "What decides compatibility" |
| **not supported** | Outside the range the library stands for. It may work; nobody checks it and no fix is promised |

## Matrix

| talos-kmp | 1.11 and older | 1.12 | 1.13 | 1.14 |
| --- | --- | --- | --- | --- |
| 0.1.0 | not supported | expected | expected | **tested**, one call fails (1) |
| 0.1.1 | not supported | expected | expected | **tested** (2) |
| next (`main`) | not supported | expected | expected | expected |

The columns are the three newest Talos minors of the proposed policy below; the policy is not decided, and with it
the first column is open too. 1.14 is the newest minor this repository has met: the vendored protocol files and
`talosctl` on the development machine are v1.14.7. Whether a newer minor exists was not checked; the test matrix of
the plan below settles the columns.

### Evidence

All live runs were made by hand on the development machine. CI does not set `TALOS_KMP_IT_TALOSCONFIG`, so it skips
the live test (`.github/workflows/ci.yml`). No log of a run is kept.

1. 0.1.0 on 1.14: `LiveTalosTest` (`talos-kmp-client`, `jvmTest`) against a throwaway docker cluster. It runs every
   call of the client against every node that discovery lists. Commit 6dca216 records the result: `machineStatus`
   was answered `NotFound` on every node, because 0.1.0 asked for the resource under the wrong id. The other calls
   are not named there. Use 0.1.1.
2. 0.1.1 on 1.14: the same test against a throwaway docker cluster, passing (commit 6dca216, before the tag).
   poctos records its own gateway test on talos-kmp 0.1.1 against a throwaway docker cluster with one control
   plane and one worker and an `os:reader` talosconfig (the maintainer's task list, P1-3).

What is not recorded: the Talos version of those clusters. 1.14 is taken from three facts. `talosctl cluster create`
starts the image of its own version unless told otherwise, and `talosctl` on that machine is v1.14.7. The README
records a check by hand on the Android emulator against "a Talos v1.14.7 node". The protocol files are vendored
from v1.14.7. The test matrix replaces this with a recorded version per run.

## What decides compatibility

What the library asks of a Talos machine. Since when Talos has each call or resource type was not looked up; every
"since" is to be confirmed by the test matrix. The protocol types are generated from the Talos v1.14.7 files in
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

1. **A version test matrix, as its own implementation step,** right after the library step in work (followed
   streams). The live test runs against one throwaway cluster per Talos minor: `talosctl cluster create` with the
   image of that minor, in docker. It runs in CI on a schedule and before every release. Today the live test runs
   by hand against one cluster.
2. **The matrix above is generated from those results,** not written by hand, with the Talos version of every run
   recorded. The notes of every release state the tested range.
3. **Support policy. PROPOSED, the owner still decides:**
   - talos-kmp tests the three newest Talos minors. The roadmap's gate for 1.0 says "the two newest"; the owner
     settles which it is.
   - A Talos version is dropped only in a minor release of the library, with a note, never in a patch release.
   - From 1.0 on the tested range is part of the compatibility promise.

Until step 1 is done, read "expected" as "not yet tested".
