# Compatibility

Which talos-kmp version can talk to which Talos version. As of 15 December 2026.

A cell has one of three states:

| State | Meaning |
| --- | --- |
| **tested** | A live test of that library version ran against a cluster of that Talos minor and passed, and the run is recorded: library commit, server version, result per test |
| **expected** | No recorded test. The API calls and resource types that library version uses exist in that Talos minor, see "What decides compatibility" |
| **not supported** | Older than the tested range. It may work; nobody checks it and nothing is promised |

(?) marks a statement that is not confirmed. The test matrix of the plan settles it.

## Matrix

<!-- compatibility matrix: begin -->
| talos-kmp | older | 1.12 | 1.13 | 1.14 |
| --- | --- | --- | --- | --- |
| 0.1.0 | not supported | expected (?) | expected (?) | expected (1) |
| 0.1.1 | not supported | expected (?) | expected (?) | expected (2) |
| 0.2.0 | not supported | tested (3) | tested (3) | tested (3) |
| 0.3.0 | not supported | expected (8) | expected (8) | expected (8) |
| 0.3.1 | not supported | expected (8) | expected (8) | expected (8) |
| 0.4.0 | not supported | expected (8) | expected (8) | expected (8) |
| 0.4.1 | not supported | tested (7) | tested (7) | tested (7) |
| next (`main`) | not supported | expected (9) | expected (9) | expected (9) |
<!-- compatibility matrix: end -->

The table is generated: `python3 compatibility/matrix.py` rewrites it from the result files in
`docs/compatibility/<version>/` and `compatibility/rows.json`, and `./gradlew check` runs it with `--check`, so a
cell cannot say "tested" without a committed file that says so. The rows of 0.2.0 and 0.4.1 have "tested" cells: 0.2.0
from a run of the test matrix on GitHub (3), 0.4.1 from a run on the development machine (7), each with its result
files committed. The other released versions have no recorded run: the cells of 0.1.0 and 0.1.1 keep the wording they
had, and the rows of 0.3.0, 0.3.1 and 0.4.0, which the table did not have before, say "expected (8)".

The three numbered columns are the three newest Talos minors: the window talos-kmp tests, decided by the owner on 7
December 2026. Older versions are outside the tested range; nothing is promised for them. 1.14 is the newest minor
this repository has met: the vendored protocol files and `talosctl` on the development machine are v1.14.7. On 7
December 2026 it is also the newest Talos minor released (release tags of the upstream repository); the workflow
warns when a newer one appears.

In the rows of 0.1.0 and 0.1.1, 1.12 and 1.13 are "expected (?)" because since when Talos has each call and resource
type below was not looked up, except for the resource types of the resource calls (4).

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

3. 0.2.0 on 1.12, 1.13 and 1.14: run 47893352104 of `compatibility.yml` on GitHub, attempt 1, on 7 December 2026,
   for commit 12194ea, the parent of the release commit of 0.2.0. The release commit changes the version number and
   the documentation and adds the result files; it changes no code. All 13 tests of `LiveTalosTest` passed on each
   minor, with an `os:reader` talosconfig; the nodes reported v1.12.12, v1.13.13 and v1.14.7 through `Version`. The
   result files of that run, unchanged, are `docs/compatibility/0.2.0/1.12.json`, `1.13.json` and `1.14.json`: the
   library commit, the `talosctl` version, the image, the role, the server version and the result per test.
   `python3 compatibility/results.py summary --results docs/compatibility/0.2.0 --commit
   12194ea6d95e07041b31c1526b1360e1012f1ee5 1.12 1.13 1.14` prints the summary from them. The push of the release
   commit to `main` starts the matrix again, on that commit: its green run is the gate for the tag (see "Plan").

4. a commit between 0.2.0 and 0.3.0 (the "next" of its day) on 1.12, 1.13 and 1.14, the resource calls: their resource
   types and the fields the client decodes were looked up in the Talos sources of v1.12.12, v1.13.13 and v1.14.7 (see
   "What decides compatibility"), and `LiveTalosTest` with its tests of the resource calls passed by hand, all 19
   tests, against a throwaway docker cluster of each (one control plane, one worker, `os:reader`, the `talosctl` and
   image of the table below; the nodes reported v1.12.12, v1.13.13 and v1.14.7), on 8 December 2026. Not "tested": no
   result files are committed. A node in docker has no disks, so `disks` returned an empty list on each: a disk is
   decoded in the unit tests only.

5. a commit between 0.2.0 and 0.3.0 (the "next" of its day) on 1.12, 1.13 and 1.14, the writes `reboot`, `shutdown`
   and `upgrade`: the calls, their messages and the roles Talos requires were looked up in the Talos sources of
   v1.12.12, v1.13.13 and v1.14.7 (see "What decides compatibility"). On 8 December 2026 the three tests of the writes
   in `LiveTalosTest` passed by hand against a throwaway docker cluster of each minor (one control plane, one worker,
   the images of the table below; the `talosctl` of the table for 1.12 and 1.13, a Homebrew build of `talosctl`
   v1.14.7 for 1.14), each with an `os:reader`, an `os:operator` and an `os:admin` talosconfig, and the whole
   `LiveTalosTest`, 22 tests, with `os:reader`. Every node answered as Talos's rules say: `PERMISSION_DENIED` for
   `os:reader` on all three and for `os:operator` on `upgrade`; otherwise `FAILED_PRECONDITION` "method is not
   supported in container mode". So the requests reach the node and pass or fail its role check as expected; **a
   reboot, shutdown or upgrade that a node carries out has never run against this library**, because Talos does none
   of them in docker. The answer of an accepted write (`actor_id`, `ack`) is decoded in the unit tests only. Not
   "tested": no result files are committed. After these runs the test's guard was tightened (writes only to nodes in
   docker on 1.12 or newer, for every role, where before `os:reader` alone was enough); in docker that sends the same
   writes. It ran live with the tightened guard on 9 December 2026, with the same answers, see (6).

6. commits of 8 and 9 December 2026, in 0.3.0, on 1.12, 1.13 and 1.14, the whole `LiveTalosTest` with the tightened
   guard: on 9 December 2026 all 22 tests passed by hand against a throwaway docker cluster of each minor (one control
   plane, one worker, the images of the table below; the `talosctl` of the table for 1.12 and 1.13, checked against
   its sum, a Homebrew build of `talosctl` v1.14.7 for 1.14), each with an `os:reader`, an `os:operator` and an
   `os:admin` talosconfig. The nodes reported v1.12.12, v1.13.13 and v1.14.7 and the platform `container`. Library
   commit 8a10f54 on 1.14, 82c037c on 1.12 and 1.13; 82c037c changes only the hostname test and the documentation. The
   writes were sent on each minor and answered as in (5): `os:reader` `PERMISSION_DENIED` for `reboot`, `shutdown` and
   `upgrade`; `os:operator` `FAILED_PRECONDITION` "method is not supported in container mode" for `reboot` and
   `shutdown` and `PERMISSION_DENIED` for `upgrade`; `os:admin` `FAILED_PRECONDITION` for all three. The nodes of 1.13
   had a hostname with a domain from their start (a `HostnameConfig` with `hostname: <container
   name>.poctos-live.test`, so the kernel's name, which Talos does not set in docker, is the hostname without the
   domain, as on a machine). On 1.14 a hostname with a domain was applied to the running nodes for more runs with
   `os:reader`: `hostnameOfEveryNode` failed on 8a10f54, because it compared the name discovery lists, which has the
   domain, with the answer of `Hostname`, the kernel's name, which has not (see "What decides compatibility"). With
   the test of 2707eb6 and `<container name>.poctos-live.test` all 22 tests passed on 1.14, as on 1.13. Not "tested":
   no result files are committed. `compatibility/results.py record` judged each of these runs "tested", the runs on
   8a10f54 with a domain aside.

7. 0.4.1 on 1.12, 1.13 and 1.14: **a run on the development machine, not on GitHub.** GitHub Actions does not run
   for this repository at the moment (no minutes left, every run fails within seconds), so the steps of
   `compatibility.yml` were followed by hand on 15 December 2026, one cluster at a time: the `talosctl` of each minor's
   release (checked against the SHA-256 of `compatibility/versions.json`), the Talos image by its digest, `talosctl
   cluster create docker` with one control plane and one worker on 10.5.0.0/24, an `os:reader` talosconfig made with
   `talosctl config new`, then `LiveTalosTest` with the build cache off, and `results.py record`. The cluster was
   destroyed after each run. The library commit is 203b8de. Its library code is that of 81d3dab, the last commit that
   changed it; 203b8de only caps the heap of the ktlint JVM. The commits after 203b8de (the matrix script, its
   self-test, the new build tasks, the results, the version and the documents) change no code of the library: the
   sources of the modules are the same in 203b8de and in the tag. The runs used the sources of 203b8de in a worktree
   that also held uncommitted changes to `compatibility/results.py` (the `runner` fact, so all three runs) and, for the
   runs on 1.13 and 1.14, to `build.gradle.kts` (the two new tasks); those changes were committed afterwards, and the
   run on 1.12 may have started its Gradle build before the second one was written. All 22 tests passed on each minor
   at the first attempt, none skipped, none repeated; the nodes reported v1.12.12, v1.13.13 and v1.14.7 through
   `Version`. The result files are `docs/compatibility/0.4.1/1.12.json`, `1.13.json` and `1.14.json`; each says
   `"runner": "local"`, as `results.py record` writes it outside GitHub Actions. `python3 compatibility/results.py
   summary --results docs/compatibility/0.4.1 --commit 203b8de2b5612af0a20aa897a347f18f69224a1a 1.12 1.13 1.14` prints
   the summary from them. The earlier runs by hand of (4), (5) and (6) were of older commits. The run on a development
   machine is weaker evidence than the workflow's: nobody else can reproduce its environment from a log, and the
   result files are the only record. The first run on GitHub after minutes are available again replaces it as the gate
   for the next release.
8. 0.3.0, 0.3.1 and 0.4.0 on 1.12, 1.13 and 1.14: no recorded run of these tags. The runs by hand of (4), (5) and
   (6) were made on commits between 0.2.0 and 0.3.0 (82c037c, 8a10f54 and 2707eb6 are all in v0.3.0), and are not
   committed. 0.4.1 changes the code of
   0.4.0 only in how a TLS version alert after a written request is reported (see its notes), which `LiveTalosTest`
   does not provoke; so the run of 0.4.1 says much, but not "tested", of 0.4.0.
9. next (`main`) is 0.4.1 plus whatever has been committed since. No run is recorded for those commits.

`ci.yml` does not set `TALOS_KMP_IT_TALOSCONFIG`, so the build skips the live test. The workflow
`compatibility.yml` runs it against every supported minor, see "The test matrix".

## The test matrix

`.github/workflows/compatibility.yml` creates one throwaway Talos cluster per minor of the table below, in docker on
a GitHub-hosted runner, with one control plane and one worker node, and runs `LiveTalosTest` (`talos-kmp-client`,
`jvmTest`) against it with an `os:reader` talosconfig. The test has one test per call of the client, each against
every node discovery lists (the etcd calls against every control plane node), so a result says which call works on
which minor. One more test closes a client while it follows a log and fails on a warning in the log, and one asks
for resources that are not there or not allowed (an unknown type, a missing resource, a secret, an unknown namespace)
and checks the failure of each. The writes are sent only when every node runs in docker (platform `container`) and
reports Talos 1.12 or newer: Talos refuses them there in container mode, after the role check, whatever the role.
Against any other cluster the three tests are skipped, also with `os:reader`: Talos 1.6 to 1.11 run apid without
RBAC unless it is turned on, so a reader certificate there may reboot.

It runs every Monday on `main`, on every push to `main` that changes the library, its build or the test setup, and by
hand ("Run workflow", with an optional branch, tag or commit). Not on pull requests: one run takes about 10 minutes
on three runners at once, an estimate from the steps run by hand until the first run on GitHub. GitHub disables a
scheduled workflow of a public repository after 60 days without activity in it; a push or "Enable workflow" turns
it back on.

Talos documents docker clusters on GitHub-hosted `ubuntu-24.04` runners ("GitHub Actions" under local platforms, for
v1.14): the runner has docker, and the workflow loads the `br_netfilter` module the pod network needs. The community
action that page uses accepts only `talosctl` and Talos v1.14 or later, so the workflow calls `talosctl cluster
create docker` itself. Talos registers each cluster with its default discovery service (`discovery.talos.dev`), which
`clusterMembers` reads.

Only the Talos image is pinned by digest. The images the nodes start inside (kubelet, kube-apiserver,
kube-controller-manager, kube-scheduler, kube-proxy, etcd, CoreDNS, flannel, pause) are pulled by tag from
`registry.k8s.io` and `ghcr.io/siderolabs`, as `talosctl images default` of each release lists them. A retagged
component image would reach the matrix unnoticed; the recorded Talos tag still names the release.

### Supported versions

`compatibility/versions.json` is the single source: the workflow builds its matrix from it, and the table below
shows it. `./gradlew build` fails when the two disagree (the task `checkCompatibilityDoc` compares this table and
the minors of the matrix header above with the file). To move the window, change the file, then this table, the
matrix header and the columns of `compatibility/rows.json`, as the failing checks print them. The generated matrix
then refuses the older results of released rows (`matrix.py` errors on a result file of a minor that left the window
and on a static row that lacks a new minor, and shows "no result" for a generated row without a file of a new minor):
before the window first moves, the script must learn closed columns, so that a
released row keeps the minors it was tested on. That is not built yet.

<!-- compatibility/versions.json: begin -->
| Talos | talosctl | SHA-256 of `talosctl-linux-amd64` | Talos image |
| --- | --- | --- | --- |
| 1.12 | `v1.12.12` | `3a3ad9fe02df94f8bcfe85a9d982991fbf510a2167fb0e5d1b2c149d6541090e` | `ghcr.io/siderolabs/talos:v1.12.12@sha256:0481b3ceed8a1096a8339f8132eef447b048ee154cd93c041d1e8d7d6889e439` |
| 1.13 | `v1.13.13` | `05221b13cfa84eb6da3c5438cdb50910ab7dd578250fc0e22f6fef20fdf462b2` | `ghcr.io/siderolabs/talos:v1.13.13@sha256:a05153bc124aaafe086b7e8ef41d5dfaa0e70067ac75d824c456dcb417a2b9ff` |
| 1.14 | `v1.14.7` | `823deb86e20d79f08d000b266e63e4bffc772ee80364ce405bad5659bcacfb18` | `ghcr.io/siderolabs/talos:v1.14.7@sha256:cf23135c4dc42f4031f6e68af92e312f2a1540c4071005d47ed82dbd58201cc3` |
<!-- compatibility/versions.json: end -->

Each minor uses the `talosctl` of its own release: it writes the machine configuration for that Talos version and
picks the Kubernetes version that release supports, and `talosctl cluster create docker` has no flag for an older
configuration contract. The sums are the ones in the release's `sha256sum.txt`; the image digest is that of the
release's multi-platform image index on `ghcr.io`.

### Reading a result

The latest results are on the Actions tab of the repository, workflow "Compatibility": open a run, and its job
"Summary" shows one row per minor; each job "Talos 1.x" shows every test. The artifact
`compatibility-<minor>-attempt-<n>` of a run holds the result file `build/compatibility/<minor>.json` of the run
attempt `n` and the test reports; GitHub keeps it 90 days. Nothing is committed by the workflow.

| Result | Meaning |
| --- | --- |
| **tested** | Every test of `LiveTalosTest` ran against that minor and passed |
| **incomplete** | No test failed, but at least one was skipped. Not "tested", and the job fails |
| **failed** | A test failed, or the test class did not run at all |
| **no result** | The job stopped before its tests ran: `talosctl`, the image or the cluster. It still records a result file without tests, and the row says "stopped before the tests"; "no result file" means the job did not get that far. The job's log says which |

A result file names the library commit, the `talosctl` version, the image, the role of the talosconfig and the
Talos tag every node reports through `Version`; the job fails when that minor is not the column's. A green run is
"tested" for that commit only. The matrix above changes only when results are committed at a release, as for
0.2.0 and 0.4.1, see "Plan", part 2.

**A rerun.** "Re-run failed jobs" runs the failed minors and the job "Summary" again, as attempt 2 (3, ...) of the
same run, for the same commit. Each attempt uploads its own artifact, and the summary takes the newest attempt of
each minor that recorded a result: a minor that passed before keeps its attempt 1, a rerun minor shows its rerun.
So a minor that fails once and passes on the rerun is shown as **tested**, and its row says in the column "Attempt"
which attempt passed; below the table the summary lists every earlier attempt that was not tested, with its failed
tests. A pass that needed a rerun points to a flaky test or runner, and stays visible as such. The artifact of the
failed attempt is kept, with its test reports. A job records its result file and uploads it unless the run is
cancelled, also when it stopped before its tests; so after "Re-run all jobs" every minor's row is that of the new
attempt, and a job that stopped early shows "no result" there instead of an older attempt's result. A result file
that names no attempt, or two files of the same attempt, count as failed, as a file of another minor or commit
does.

To run the same by hand (needs docker; nothing goes to `~/.talos` or `~/.kube`):

```
D=$(mktemp -d)
HOME=$D KUBECONFIG=$D/kubeconfig talosctl cluster create docker --name matrix-talos-1-14 --state $D/state \
  --talosconfig-destination $D/talosconfig --subnet 10.5.0.0/24 --workers 1 --image <image of the table>
HOME=$D talosctl --talosconfig $D/talosconfig -e 10.5.0.2 -n 10.5.0.2 config new $D/reader --roles os:reader
TALOS_KMP_IT_TALOSCONFIG=$D/reader ./gradlew --no-build-cache :talos-kmp-client:jvmTest --rerun --tests '*.LiveTalosTest'
HOME=$D talosctl cluster destroy --name matrix-talos-1-14 --state $D/state; rm -rf $D
```

Use the `talosctl` of the minor's release, as the table names it.

## What decides compatibility

What the library asks of a Talos machine. Since when Talos has each call or resource type was not looked up; every
"since" is to be confirmed by the test matrix (?). The protocol types are generated from the Talos v1.14.7 files in
`talos-kmp-api/src/commonMain/proto/`.

| What | Used by | Notes |
| --- | --- | --- |
| apid on port 50000: gRPC over HTTP/2, mutual TLS 1.3, server certificates signed with Ed25519, the `node` metadata | Every call | The transport runs on Bouncy Castle's JSSE. Since 0.2.0 the client offers TLS 1.3 alone, with `TLS_AES_128_GCM_SHA256`, `TLS_AES_256_GCM_SHA384` and `TLS_CHACHA20_POLY1305_SHA256` (the TLS 1.3 suites of Go's TLS); 0.1.0 and 0.1.1 also offered TLS 1.2. A server without TLS 1.3 fails with `TalosException.TlsVersionUnsupported`; since 0.4.0 a certificate that does not name the endpoint's host fails with `TalosException.ServerNameMismatch`. Since 0.4.0 an endpoint written as a URL without a port, `https://host`, is dialled at 443, as `talosctl` dials it (below); before, at 50000. apid of Talos v1.14.7 speaks TLS 1.3 and refuses TLS 1.2 with a `protocol_version` alert (`openssl s_client` against a throwaway docker cluster, 7 December 2026); 1.12 and 1.13 were not checked (?). A Talos version that changed the port, the TLS version or the routing by `node` would break every call |
| `machine.MachineService/Version` | `version` | |
| `machine.MachineService/Hostname` | `hostname` | Answers the kernel's hostname. Talos sets it to the `hostname` of `HostnameStatus`, without the domain (`internal/app/machined/pkg/controllers/network/hostname_spec.go` of v1.14.7), so with a domain it is not the name `clusterMembers` lists. In container mode Talos leaves the kernel's hostname alone: a node in docker answers its container's name (6) |
| `machine.MachineService/ServiceList` | `services` | |
| `machine.MachineService/Memory` | `memory` | |
| `machine.MachineService/LoadAvg` | `loadAverage` | |
| `machine.MachineService/EtcdMemberList` | `etcdMembers` | Control plane nodes only. A member's `hostname` is the name its etcd was started with: the `hostname` of `HostnameStatus`, without the domain (`internal/app/machined/pkg/controllers/etcd/spec.go`, the same in v1.12.12, v1.13.13 and v1.14.7). So with a domain it is not the name `clusterMembers` lists (seen on v1.13.13, (6)), and after the hostname of a running node changed, the member kept its old name until etcd restarts (seen on v1.14.7). The peer and client URLs carry the node's address (`https://10.61.0.2:2380`, `https://10.61.0.2:2379`) |
| `machine.MachineService/EtcdStatus` | `etcdStatus` | Control plane nodes only. Talos starts etcd without `--heartbeat-interval` and `--election-timeout`, so etcd's defaults apply, a heartbeat every 100 ms and an election timeout of 1 s, unless `cluster.etcd.extraArgs` sets them: the flags of the etcd process and its start log on v1.12.12, v1.13.13 and v1.14.7 in docker, 9 December 2026 (6) |
| `cosi.resource.State/Get` through apid | `machineStatus`, `resource`; the check of an unknown type | The `Get` and `List` subset of the COSI `State` service, written against `cosi-project/runtime` v1.16.3 |
| `cosi.resource.State/List` through apid | `clusterMembers`, `disks`, `networkLinks`, `networkAddresses`, `mounts`, `resources` | A server stream, read to its end |
| apid's answers for resources | `resource`, `resources` and the typed resource calls | Seen on v1.12.12, v1.13.13 and v1.14.7 with `os:reader` (8 December 2026): a type apid does not know is `PERMISSION_DENIED` "resource type ... is not supported" for `Get` and `List`, a namespace it does not have `PERMISSION_DENIED` "namespace ... is not supported", a secret `PERMISSION_DENIED` "not authorized", a missing resource `NOT_FOUND`. apid's access policy (`internal/app/resources/access.go`, the same in the three versions) looks up the type's definition first, so an unknown type is never `NOT_FOUND`. The client tells an unknown type from the other refusals by its resource definition and throws `UnknownResourceType` |
| Resource type `ResourceDefinitions.meta.cosi.dev`, namespace `meta`, id the type in lower case | The check of an unknown type | Read only after a `PERMISSION_DENIED` for a resource, from the same node; a failure of the check leaves the first answer as it was |
| `machine.MachineService/Logs` | `logs` | A server stream of chunks; with `follow` it stays open. Asked with namespace `system` and the containerd driver. The library relies on `tail_lines`: negative for everything, 0 for no old line |
| `machine.MachineService/Dmesg` | `dmesg` | A server stream, with `follow` and `tail` |
| `machine.MachineService/LogsContainers` | `logIds` | |
| Resource type `MachineStatuses.runtime.talos.dev`, namespace `runtime`, id `machine` | `machineStatus` | Decoded as `MachineStatusSpec`: stage, ready, unmet conditions |
| Resource type `Members.cluster.talos.dev`, namespace `cluster` | `clusterMembers` | Decoded as `MemberSpec`. Needs cluster discovery to be on |
| Resource type `Disks.block.talos.dev`, namespace `runtime` | `disks` | Decoded as `DiskSpec`. `firmware_version` is new in v1.14 (`Disk.firmwareVersion` null before). A node in docker has no disks |
| Resource type `LinkStatuses.net.talos.dev`, namespace `network` | `networkLinks` | Decoded as `LinkStatusSpec`, without the settings of bond, bridge, VLAN, VRF, veth and WireGuard links |
| Resource type `AddressStatuses.net.talos.dev`, namespace `network` | `networkAddresses` | Decoded as `AddressStatusSpec` |
| Resource type `MountStatuses.block.talos.dev`, namespace `runtime` | `mounts` | Decoded as the block `MountStatusSpec` (`talosctl get mountstatus`). The filesystem types `virtiofs` (v1.13) and `btrfs` (v1.14) are new. `MountStatuses.runtime.talos.dev` (`talosctl get mounts`) is a copy of some of them that Talos keeps for older consumers; the library does not read it |
| `machine.MachineService/Reboot` | `reboot` | Modes `DEFAULT` and `POWERCYCLE`; Talos also has `FORCE`, which the library does not send. Talos answers at once with an actor id and reboots afterwards. Refused in container mode (docker) with `FAILED_PRECONDITION` |
| `machine.MachineService/Shutdown` | `shutdown` | With `force`. Answers at once with an actor id. Refused in container mode |
| `machine.MachineService/Upgrade` | `upgrade` | `image`, `stage`, `force`, `reboot_mode`; `preserve` is never set. Answers after it pulled and checked the image and, on a control plane node, etcd; then drains, installs and reboots. Refused in container mode. Deprecated since v1.13, removal announced for v1.18, see below |
| Roles in the client certificate | Every call | Talos decides per call which role may make it, in `internal/app/machined/pkg/system/services/machined.go`, the same for these calls in v1.12.12, v1.13.13 and v1.14.7: every read call of the library is allowed to `os:reader` (sensitive resource types aside, see above); `Reboot` and `Shutdown` need `os:operator` or `os:admin`; `Upgrade` needs `os:admin`. A call the role may not make is `PERMISSION_DENIED`, before the handler runs. Confirmed live for the three writes on each minor (5, 6) |

**The upgrade call.** `machine.MachineService/Upgrade` is the only upgrade call of v1.12. v1.13 added the
`LifecycleService` (`api/machine/lifecycle.proto`, the same in v1.13.13 and v1.14.7) and marked
`MachineService/Upgrade` deprecated, with its removal announced for v1.18. Both are in v1.13 and v1.14, and the old
one works there: its handler is unchanged. The two are not the same operation. `MachineService/Upgrade` does the
whole upgrade on the node: it pulls and checks the image, checks etcd's health and members on a control plane node
and takes the upgrade lock in etcd, then cordons and drains the Kubernetes node, installs and reboots.
`LifecycleService/Upgrade` (a server stream of progress messages, `os:admin`) only installs an image that is already
pulled; `talosctl upgrade` of v1.13 and v1.14 pulls it first (`ImageService/Pull`), drains the node through the
Kubernetes API itself, and calls `MachineService/Reboot` afterwards, and nothing on that path checks etcd. The
library uses `MachineService/Upgrade` on every supported minor. Before the window reaches v1.18 it needs the
`LifecycleService` path, with the client doing those steps; see `docs/ROADMAP.md`. `ImageList` and `ImagePull` carry
the same deprecation; the library does not use them.

Protobuf lets a server add fields and enum values without breaking an older client, so a newer Talos minor is
"expected" as long as it keeps these calls and resource types. An unknown machine stage or machine type from a newer
server is a case the test matrix has to show.

### What `talosctl` does

Confirmed on 11 December 2026 for talos-kmp 0.4.0 (poctos 0.5, P2-8 and P2-11), without network access. The sources
at hand were `internal/app/machined/pkg/system/services/machined.go` and
`internal/app/machined/internal/server/v1alpha1/v1alpha1_server.go` of v1.12.12, v1.13.13 and v1.14.7, copied from
those tags on 8 December 2026 for the roles of the writes. The binaries were the `talosctl` of 1.12 and 1.13 from the
table below (their SHA-256 checked) and a Homebrew build of `talosctl` v1.14.7, run with throwaway talosconfigs in a
throwaway `HOME`, against nothing but local servers. (?) marks what the sources at hand could not settle.

| What | Found | Where |
| --- | --- | --- |
| `machine.MachineService/Kubeconfig` | Needs `os:admin`, in each version. Answers only on a control plane node and calls `kubeconfig.GenerateAdmin` on every call; v1.14.7 also answers `FAILED_PRECONDITION` when the Kubernetes CA or the cluster endpoint is not configured. That `GenerateAdmin` signs a new admin client certificate on each call, and for how long (`cluster.adminKubeconfig.certLifetime`), is not confirmed: its source was not at hand (?). The library does not make this call | `machined.go`: `"/machine.MachineService/Kubeconfig": role.MakeSet(role.Admin)` on line 69 (v1.12.12), 87 (v1.13.13), 86 (v1.14.7). `v1alpha1_server.go`: `func (s *Server) Kubeconfig` on line 1241, 1260, 1262 |
| The `auth` of a talosconfig context | Two methods, in each version: `basic` with `username` and `password`, and `siderov1` with `identity`. `talosctl config context` saved a context with `siderov1` (and an extra key), `basic` and an unknown method `other` again with `basic` and `siderov1` and their fields, and dropped the rest; `cluster` stayed. talos-kmp reads the keys only (`TalosContext.signIn`) and `cluster` | Each binary has the struct tags `yaml:"auth,omitempty"`, `yaml:"siderov1,omitempty"`, `yaml:"basic,omitempty"`, `yaml:"identity"`, `yaml:"username"`, `yaml:"password"` and `yaml:"cluster,omitempty"`. The Go file and its lines were not at hand (?) |
| An endpoint written as a URL | `talosctl` dials `https://host` at **443**, `https://host:port` at that port, a plain `host` at 50000: with nothing listening, `talosctl -e <endpoint> version` failed with `dial tcp 127.0.0.1:443`, `127.0.0.1:50999` and `127.0.0.1:50000`, in each version. With a context that has a CA, a certificate and a key, a URL endpoint still speaks mutual TLS with the context's CA alone (v1.14.7, against `openssl s_server` at `https://127.0.0.1:50999`): the client presented its certificate and accepted a server certificate of that CA; it refused one of another CA ("certificate signed by unknown authority") and one that does not name 127.0.0.1 ("doesn't contain any IP SANs"). Since 0.4.0 talos-kmp dials the same ports (owner, Q145), with the same mutual TLS (`UrlEndpointTest`); 0.3.1 and older dialled a URL without a port at 50000. `TalosEndpoint.writtenAsUrl` tells a URL endpoint. What `talosctl` trusts for a URL endpoint of a context without a CA (an Omni context) was not tried: it would start a browser login (?) | Behaviour of the binaries. The Go source was not at hand (?) |

## Plan

The support policy in part 3 is decided. Parts 1 and 2 are built.

### 1. A version test matrix

Built, see "The test matrix" above: `compatibility.yml` with `talosctl cluster create docker`, one job per minor,
`fail-fast` off, triggered weekly, by pushes to `main` that touch the library, by hand with a `ref`, and by
`workflow_call`. What the step found and decided:

- **One `talosctl` per minor.** `talosctl cluster create docker` of v1.14 has no flag for the configuration contract
  of an older Talos, so each minor gets the `talosctl` of its own release, pinned by version and SHA-256. Whether
  v1.14's `talosctl` could start a v1.12 cluster anyway was not tried.
- **Docker on GitHub's runners** is documented by Talos for `ubuntu-24.04` (see above); the workflow loads
  `br_netfilter` as that page says.
- **The first runs,** by hand on the development machine on 7 December 2026, with the steps of the workflow and
  the images of the table: all twelve tests passed on 1.12, 1.13 and 1.14 with `os:reader`. Those runs are not
  recorded as "tested". One cluster start hung on the machine's DNS (docker's resolver failed to resolve
  `registry.k8s.io` for the kube-scheduler image) and passed when repeated.
- **The test changed first.** `LiveTalosTest` has one test per call. It still skips when `TALOS_KMP_IT_TALOSCONFIG`
  is not set, so `./gradlew build` stays hermetic; in the matrix a skipped test fails the job.
- **Role:** the matrix runs with an `os:reader` talosconfig, made from the cluster's admin talosconfig with
  `talosctl config new --roles os:reader`. The writes (reboot, shutdown, upgrade) are refused to it for its role,
which the test checks. The same tests with `os:operator` and `os:admin` ran by hand (5); the matrix does not run them
yet.
- **Fixtures:** none. The cluster is the fixture; the etcd calls run on the control plane node.
- **The gate before a tag:** talos-kmp has no release workflow; its tags are made by hand, and poctos builds
  against the tag named in its `.github/talos-kmp-ref`. Until the library has a release workflow that calls
  `compatibility.yml`, the gate is a rule: a green run of the workflow for the commit that gets the tag. Nothing
  enforces it until then. For 0.4.1 the rule could not be kept as written: GitHub Actions did not run, so the three
  minors ran locally, by hand, on 203b8de, whose library code the tag has (note 7).

### 2. The matrix is generated

Built (0.4.1): `compatibility/matrix.py` reads the result files that `compatibility/results.py record` writes and
rewrites the table between the markers `<!-- compatibility matrix: begin -->` and `end` of this file. With `--check` it
fails when the committed table differs; `./gradlew check` (so `build`) runs that as `checkCompatibilityMatrix`, and
the self-test of both scripts as `testCompatibilityScripts`. Both need `python3`, standard library only.

- The rows are listed in `compatibility/rows.json`, oldest first. A row with a `version` is generated from
  `docs/compatibility/<version>/<minor>.json`; a cell is "tested" only for a file with the verdict tested, the column's
  minor, a server version of that minor and a commit that is the same in every file of the row. A row with `cells` is
  a version without committed results, and its wording stays as written. A directory of results that no row names, or
  a row whose directory is missing, fails the check.
- At a release the result files of the run for the release candidate are committed under
  `docs/compatibility/<version>/`, in the release commit, with the new row in `rows.json` and the regenerated table.
  The files name the commit they tested and, since 0.4.1, where the run happened (`runner`: `github-actions` or
  `local`). 0.2.0 was done by hand, and its files have no `runner`; 0.4.1 is the first release made with the script.
- Rows of released versions are frozen at the release and never rewritten. The row "next" is not generated; it says
  "expected" until a release has results of its own.
- The notes of every release state the tested range, for example "tested against Talos 1.12 to 1.14", and, while
  GitHub Actions does not run, that the run was made on a development machine.

### 3. Support policy

Decided by the owner on 7 December 2026:

- talos-kmp tests the three newest Talos minors.
- A Talos version is dropped only in a minor release of the library.
- The supported range is part of the 1.0 promise.

A cell says "tested" only with results committed at a release (part 2), as for 0.2.0 and 0.4.1; otherwise it says
"expected", and the latest run of `compatibility.yml` says what is tested for the commit it ran on.
