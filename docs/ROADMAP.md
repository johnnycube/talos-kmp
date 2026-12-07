# Roadmap to 1.0

What talos-kmp needs for 1.0, and which poctos version consumes what. talos-kmp reaches 1.0 before poctos does: the
app's 1.0 is built on a library with a frozen API. The versions are a sequence, not dates. The app's roadmap is
`../poctos/docs/ROADMAP.md`, its tasks are in the maintainer's task list.

## What 1.0 needs

| Item | State today | Open |
| --- | --- | --- |
| Followed streams: logs and dmesg | The client reads a server stream to its end, capped; there is no logs and no dmesg call | Calls that follow a stream until the caller cancels |
| Resource get and list | Two fixed resources: the machine status and the cluster members | Get and list of a resource type the caller names, as `talosctl get` does |
| Write calls: reboot, shutdown, upgrade | None; the rule is read calls only until a consumer needs writes | One method per call, never a generic "call anything" (`CONTRIBUTING.md`). `machine.MachineService/Upgrade` is deprecated in the vendored v1.14.7 files, with removal announced for v1.18 and the `LifecycleService` as replacement; the upgrade call has to account for that |
| Keystore-held Ed25519 signing | A platform-held key signs the handshake for ECDSA and RSA; an Ed25519 key has to be a `TalosIdentity.Pem` | Signing the TLS handshake with an Ed25519 key that stays in the Android Keystore. May slip past 1.0 |
| Tested against the two newest Talos minors | `LiveTalosTest`, by hand, against one docker cluster | The version test matrix of `docs/COMPATIBILITY.md`, in CI |
| Frozen API | Explicit API mode, `api/` dumps and `checkKotlinAbi`; the API may change in any 0.x release | The freeze: from 1.0 a breaking change needs a new major version |

## Which poctos version consumes what

| poctos | Needs from talos-kmp |
| --- | --- |
| 0.2 Proven on a phone | Nothing new. The release build's TLS path, minified, is checked on a real device (P2-1) |
| 0.3 Logs | Followed streams: logs and dmesg (P2-2) |
| 0.4 More to read | Resource get and list (P3-1 to P3-3). Cluster health (P3-4) may need the health check call; not decided |
| 0.5 Bridges | Nothing new known. Omni and proxy endpoints (P2-11) may touch the endpoint handling |
| 0.6 Writes behind a window | Reboot, shutdown and upgrade (P2-3) |
| 1.0 Release | talos-kmp 1.0 |
| After 1.0 | Keystore-held Ed25519 signing (P2-6), if it slipped |

## Talos versions

`docs/COMPATIBILITY.md` has the matrix of library versions and Talos minors, the calls and resource types that
decide it, and the plan:

- A version test matrix is the next implementation step after followed streams: the live test against one
  throwaway cluster per Talos minor, in CI on a schedule and before every release.
- The matrix in `docs/COMPATIBILITY.md` is generated from those results, and every release's notes state the tested
  range.
- Proposed, the owner still decides: the three newest Talos minors are tested, a version is dropped only in a minor
  release, and from 1.0 on the range is part of the compatibility promise. The gate below says "two newest"; one of
  the two numbers has to give.

## The gate for 1.0

The owner's rule. It holds for pock8s, poctos, kube-kmp and talos-kmp.

- Every implementation step gets an independent review.
- Before `v1.0.0`: a dedicated security review, a dedicated review of the API's ergonomics and the developer
  experience (what the UX/UI review is for the apps), and a dedicated architecture review. The results are shown to
  the owner. There is no `v1.0.0` until all three are in and the owner has decided on them.
- The reports go to `docs/reviews/`.

Exit criteria: every item of "What 1.0 needs" has its acceptance test green in CI, except the Keystore-held Ed25519
signing if the owner lets it slip; the live test passes on the two newest Talos minors; the findings of the security
review are closed; the API is frozen.
