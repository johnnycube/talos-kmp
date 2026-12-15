# Roadmap to 1.0

What talos-kmp needs for 1.0, and which poctos version consumes what. The versions are a sequence, not dates. The
app's roadmap is `../poctos/docs/ROADMAP.md`, its tasks are in the maintainer's task list.

## What 1.0 needs

| Item | State today | Open |
| --- | --- | --- |
| Followed streams: logs and dmesg | `logs`, `dmesg` and `logIds` since 0.2.0: flows of lines that follow until the collector is cancelled, for the logs a node keeps itself (services and the kernel) | Logs of Kubernetes containers, held back: the plumbing is there (`LogNamespace`, internal), but nothing lists the container ids and talosctl has a third namespace by now. It becomes public together with a `containers(node)` call when poctos needs container logs |
| Resource get and list | Since 0.3.0: `resource` and `resources` for any type the caller names in full with its namespace, the spec as YAML and protobuf; typed calls for disks, network links and addresses and the block mounts, besides the machine status and the cluster members; `UnknownResourceType` for a type the node does not have. The live test reads each on every node, and passed by hand on Talos 1.12, 1.13 and 1.14 | Watching a resource (`talosctl get --watch`), aliases (`disks`) and default namespaces; each when a consumer needs it |
| Write calls: reboot, shutdown | Since 0.3.0: `reboot` and `shutdown` on the client's writer in `talos-kmp-writes`, asking the caller's `SendCheck` before every endpoint attempt, one node each, sent at most once, `UnknownOutcome` when the outcome cannot be known; the roles Talos 1.12 to 1.14 require looked up in their sources. Reset, machine config and etcd operations are out by the owner's decision, `upgrade` left with 0.5.0 and comes after 1.0, see below. The live test sends each to every node of a docker cluster with `os:reader`, `os:operator` and `os:admin`; Talos refuses them there (container mode), so a real reboot or shutdown has not run against this library | A real reboot and shutdown on a machine that is not in docker (a throwaway cluster in QEMU or on hardware). Following a write through the event stream, if a consumer needs more than polling `machineStatus` |
| Tested against the three newest Talos minors | `LiveTalosTest`, one test per call, in CI against a docker cluster (one control plane, one worker, `os:reader`) of each of the three newest Talos minors (`compatibility.yml`: weekly, on pushes to `main` that change the library, by hand), with the `talosctl` of each release pinned by SHA-256 and the Talos images by digest from `compatibility/versions.json` (the Kubernetes component images inside the nodes come by tag); each run records its result per minor as an artifact and in its job summary. Green on GitHub for 0.2.0, whose results are committed in `docs/compatibility/0.2.0/`; for 0.4.1, 0.4.2 and 0.5.0 every test passed on every minor in a run on the development machine (GitHub Actions does not run at the moment), results in `docs/compatibility/<version>/`. The matrix of `docs/COMPATIBILITY.md` is generated from the committed results and checked by `./gradlew check` | A run on GitHub once minutes are available; a release workflow that calls the matrix as its gate |
| Frozen API | Explicit API mode, `api/` dumps and `checkKotlinAbi`; the API may change in any 0.x release | The freeze: from 1.0 a breaking change needs a new major version. 0.5.0 has the API that is to be frozen (`docs/releases/v0.5.0.md`). With the 1.0 release: a committed copy of its dumps as a baseline, and a build that fails when a line of that copy is gone from today's dumps; a constructor that turned `synthetic` (rule 1 of the README's "What 1.x will keep") counts as there. Without it a break passes as soon as `updateKotlinAbi` has run |
| Publication to Maven Central | Not published; consumers use a composite (included) build | Published with 1.0, not earlier: the JVM artifacts of `talos-kmp-config`, `talos-kmp-writes`, `talos-kmp-client`, `talos-kmp-testing` and `talos-kmp-protocol`. No iOS artifact, and no metadata that names one (owner, 15 December 2026) |

Decided by the owner on 7 December 2026:

- The library is published to Maven Central with its 1.0, not earlier. Until then consumers use a composite
  (included) build.
- The repository becomes public with poctos 0.2.0, after a history audit. Superseded (owner, Q84 and Q90): the
  repositories stay private until the owner decides otherwise.

Decided with 0.5.0: only this library implements `TalosClient`, `TalosWriter` and `TalosWriterProvider`, so that they can
get members in 1.x. Kotlin asks anybody else for an opt-in, and tests have `FakeTalosClient` of `talos-kmp-testing`.

**Left for 1.0 after 0.5.0.** The table's right column has the details:

- poctos moved to the API of 0.5.0 and used with it, so that what it shows to be wrong changes before the freeze.
- A real reboot and a real shutdown through the library. Every run so far was in docker, which refuses both.
- The baseline of the API dumps, and the build that holds the API to it.
- The security, the API and the architecture review, and the owner's decision on them ("The gate for 1.0").
- A run of the test matrix on GitHub once minutes are available.
- The publication of the JVM artifacts to Maven Central.

## After 1.0

- **Upgrade**, in the way Talos 1.18 wants it, first on a throwaway VM (owner, 15 December 2026). Talos 1.18 removes
  `machine.MachineService/Upgrade`; its `LifecycleService` only installs an image, so the client pulls it, drains through
  Kubernetes and reboots, and nothing on that path checks etcd (`docs/COMPATIBILITY.md`, "The upgrade call"). The old
  call was in the library up to 0.4.2; the last commit with its code and tests is f6f406b. It can come back in a
  1.x without a break: a new member of `TalosWriter`, which only this library implements; a new constant of
  `WriteAction`, for which every `when` has an `else` and which a check that names its action refuses; what only an
  upgrade fills in `OutgoingWrite` and `WriteAccepted` as new properties at the end, with a further constructor.
- **iOS** (owner, 15 December 2026). The targets stay in the build, so the common code keeps compiling for them; nothing of
  them is published in 1.0. What is missing is a transport: Wire's gRPC client has no HTTP/2 engine there.
- **Keystore-held Ed25519 signing** (poctos P2-6): signing the TLS handshake with an Ed25519 key that stays in the
  Android Keystore. Today a platform-held key signs the handshake for ECDSA and RSA only; an Ed25519 key has to be
  a `TalosIdentity.Pem`. After 1.0 by the owner's decision.

## Which poctos version consumes what

| poctos | Needs from talos-kmp |
| --- | --- |
| 0.2 Proven on a phone | Nothing new. The release build's TLS path, minified, is checked on a real device (P2-1) |
| 0.3 Logs | Followed streams: logs and dmesg (P2-2) |
| 0.4 More to read | Resource get and list (P3-1 to P3-3): in 0.3.0. Cluster health (P3-4) may need the health check call; not decided. Version skew (P3-6) reads `version` per member, which is there. Certificate expiry (P3-5) of the talosconfig needs nothing here; the certificates of the machines are secrets, which `os:reader` may not read |
| 0.5 Bridges | 0.4.0, for Omni and proxy endpoints (P2-11): how a talosconfig context signs in (`TalosContext.signIn`) and its `cluster`, so that poctos can refuse an Omni context with a reason; an endpoint written as `https://host` dialled at 443 as `talosctl` dials it (owner, Q145), and `TalosEndpoint.writtenAsUrl`, so that poctos can show the address dialled; `TalosException.ServerNameMismatch` for a certificate that does not name the endpoint; the system proxy said and tested. Opening the cluster in pock8s (P2-8) needs nothing here as designed: poctos reads the Kubernetes address from a resource with the generic `resources` call (which resource is poctos's spike S4), and the `Kubeconfig` call, which needs `os:admin`, is not made |
| 0.6 Writes behind a window | Reboot and shutdown (P2-3) on the writer, with the check a window binds to (0.3.0) |
| 1.0 Release | talos-kmp 1.0 |
| After 1.0 | Keystore-held Ed25519 signing (P2-6) |

## Talos versions

`docs/COMPATIBILITY.md` has the matrix of library versions and Talos minors, the calls and resource types that
decide it, the support policy and the plan.

Decided by the owner on 7 December 2026: talos-kmp tests the three newest Talos minors. A Talos version is dropped
only in a minor release of the library, and the supported range is part of the 1.0 promise.

Built: the version test matrix, `.github/workflows/compatibility.yml`, runs the live test against one throwaway
docker cluster per supported Talos minor, weekly, on pushes to `main` that change the library, and by hand.
`compatibility/versions.json` names the minors and the pins; `docs/COMPATIBILITY.md` says how to read a result.

Built (0.4.1): the matrix in `docs/COMPATIBILITY.md` is generated from the results committed at a release
(`compatibility/matrix.py`, checked by `./gradlew check`), rows of released versions are frozen, and every release's
notes state the tested range and where the run was made.

## The gate for 1.0

### The owner's rule

It holds for pock8s, poctos, kube-kmp and talos-kmp.

- Every implementation step gets an independent review.
- Before `v1.0.0` the library gets a security review, a review of the API (its ergonomics and the developer
  experience; the apps get a UX/UI review in its place) and an architecture review.
- The results are shown to the owner. There is no `v1.0.0` before all three are in and the owner has decided.

The reports go to `docs/reviews/`.

### Exit criteria (proposed with the roadmap)

- Every item of "What 1.0 needs" has its acceptance test green in CI.
- The live test passes on each of the three newest Talos minors.
- Every finding of the reviews is decided by the owner: fixed, or accepted with a reason.
- The API is frozen, and talos-kmp is at 1.0 before poctos is.

## Open

- **Reboot mode `FORCE`.** Talos 1.12 to 1.14 and v1.15.0-rc.0 have a third reboot mode that skips stopping pods and
  services. The library leaves it out; it would come as `RebootMode.FORCE` if a consumer asks for it.
- **A mode of the log streams that waits for the collector.** A stream drops its oldest lines when the collector is
  slow, also when it is not followed, because a stalled HTTP/2 stream stalls its connection. A read without gaps of
  a log that is not followed needs either a large buffer (today) or a mode with backpressure and a connection of
  its own.
- **A write cut short by `close`.** A client closed while a write is under way ends it with `UnknownOutcome`, also
  when OkHttp refused the call before its request headers left (its executor is shut down); a close during the
  connect or the TLS handshake is `ClientClosed` already. The precise answer: tell a cancellation by `close` before
  the headers were written from one after, and report the first as `ClientClosed` with nothing sent, as a close
  before the attempt is. That needs an OkHttp event listener on the write's call.
- **The test matrix:** built, with the results of 0.4.1, 0.4.2 and 0.5.0 committed and the table generated from them;
  open are a run on GitHub (Actions does not run at the moment) and whether the gate before a tag becomes a release
  workflow.
