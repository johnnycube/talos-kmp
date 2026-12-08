# talos-kmp

A Kotlin Multiplatform client for the [Talos](https://www.talos.dev) API: what `talosctl` reads, in pure Kotlin,
without the `talosctl` binary.

```kotlin
val context = Talosconfig.parse(File("talosconfig").readText()).context()
TalosClients.fromContext(context).use { talos ->
    for (member in talos.clusterMembers()) {
        val node = member.addresses.first()
        val status = talos.machineStatus(node)          // stage, ready, unmet conditions
        val unhealthy = talos.services(node).filter { it.health == ServiceHealth.UNHEALTHY }
        println("${member.hostname} ${talos.version(node).tag} ${status.stage} ready=${status.ready} $unhealthy")
    }
}
```

Targets: JVM (also used by Android), iOS (`iosArm64`, `iosSimulatorArm64`, compiled only).

## What it does

| Call | `talosctl` equivalent |
| --- | --- |
| `version(node)` | `talosctl version` |
| `hostname(node)` | `talosctl get hostname` |
| `machineStatus(node)` | `talosctl get machinestatus` |
| `services(node)` | `talosctl services` |
| `memory(node)`, `loadAverage(node)` | `talosctl memory`, `talosctl stats` |
| `etcdMembers(node)`, `etcdStatus(node)` | `talosctl etcd members`, `talosctl etcd status` |
| `clusterMembers(node)` | `talosctl get members` |
| `disks(node)` | `talosctl get disks` |
| `networkLinks(node)`, `networkAddresses(node)` | `talosctl get links`, `talosctl get addresses` |
| `mounts(node)` | `talosctl get mountstatus` |
| `resource(namespace, type, id, node)`, `resources(namespace, type, node)` | `talosctl get <type> [<id>] --namespace <namespace>`, any resource type |
| `logs(id, node, follow, tailLines)` | `talosctl logs`, with `-f` and `--tail` |
| `dmesg(node, follow, tail)` | `talosctl dmesg`, with `-f` and `--tail` |
| `logIds(node)` | the logs a node keeps (what `talosctl logs` completes) |

Read calls only, for now. Every call targets one node (the `node` gRPC metadata, like `talosctl -n`); null asks
the endpoint itself. Endpoints are tried in order and the one that answered is remembered; only an unreachable
endpoint (connection or TLS failure) moves on to the next, a gRPC error is the answer. Wire sets no maximum size for a
gRPC message: an answer is read into memory whole, for every call.

Every text in an answer is what the node sent, unchecked (any length, control characters, right-to-left marks): show
it as untrusted text.

## Resources

```kotlin
val disks = talos.disks(node)                       // id, size, model, serial, transport, ...
val down = talos.networkLinks(node).filter { it.operationalState == LinkOperationalState.DOWN }
val any = talos.resources("runtime", "Volumes.block.talos.dev", node)   // metadata, YAML and protobuf spec
```

`disks`, `networkLinks`, `networkAddresses` and `mounts` read one resource type each and decode its spec into a model;
`resource` and `resources` read any type, named in full and in exact case (`Disks.block.talos.dev`, not the alias
`disks`) with its namespace, and return the metadata with the spec undecoded, as YAML and as protobuf. A type in the
wrong case, or in a namespace that has none of it, finds nothing: an empty list, or `NotFound`. A list is read whole and sorted
by id. Fields that only newer Talos versions send are null from older ones (`Disk.firmwareVersion`, since 1.14).

Failures: a type the node does not have is `TalosException.UnknownResourceType`, a kind of `NotFound` (apid answers
it with `PERMISSION_DENIED`; the client asks the node's resource definitions to tell it from a refusal); a missing
resource `NotFound`; a type the role may not read, such as a secret with `os:reader`, and a namespace the node does not
have `PermissionDenied`. `os:reader` reads every other type.

With `os:operator` or `os:admin`, `resource` and `resources` return the sensitive types too, the secret verbatim in
`yamlSpec` and `protoSpec`: private keys of the cluster's certificate authorities, tokens. Do not log, cache or show
such a spec unawares.

A list holds at most 10,000 resources and 32 MiB of specs (protobuf bytes plus YAML characters); beyond either it
fails with `Protocol`. A single resource has no bound: Wire sets no maximum size for a gRPC message.

## Log streams

```kotlin
talos.logs("kubelet", node, follow = true, tailLines = 100).collect { line ->
    if (line.skippedBefore > 0) println("... ${line.skippedBefore} lines skipped ...")
    println(line.text)
}
```

`logs` and `dmesg` return cold flows of lines. With `follow` the flow stays open until its collector is cancelled,
which closes the call; without it the flow completes at the end of what the node has. The `os:reader` role is enough.

- Talos sends a log in chunks that end anywhere. The flow delivers whole lines, decoded as UTF-8; a line longer than
  16 KiB is cut and marked `truncated`.
- The stream is read at the node's pace, whatever the collector does. At most 4 MiB of text (UTF-8 bytes as sent; on
  the heap up to about double for text that is not Latin-1) wait for a slow collector; beyond that the oldest waiting
  lines are dropped and the next line says how many (`skippedBefore`). `LogLimits` changes both bounds.
- That also holds without `follow`: a node sends its megabyte of a log within a fraction of a second, and a collector
  that works on every line loses lines. To read a log without a gap, collect off the UI thread, hand the lines on in
  batches, and size `LogLimits.maxBufferedBytes` to the tail asked for.
- The library does not reconnect. A stream that breaks ends the flow with a `TalosException`, a node may also just end
  it; the consumer collects again and chooses `tailLines` for the overlap. Talos has no "since" and lines carry no
  id. Only a stream that has delivered nothing yet moves on to the next endpoint by itself.
- A followed stream has no deadline, because a log may be quiet for hours.
- A connection can die without a word: a phone changes networks, a NAT or firewall forgets an idle connection, a
  node loses power. The client pings its connections every six minutes (Talos resets a connection that pings more
  often than every five), so a dead connection fails its streams within about 12 minutes. To know sooner, watch your
  own calls: when a regular call (`version`, `machineStatus`) fails, or succeeds again after a gap, cancel the
  stream and collect again.
- A client runs up to 64 log streams at a time (`maxLogStreams` of `TalosClients.create`); a further one waits for a
  place. Streams share the connection of the other calls and never hold them up.

The KDoc of `TalosClient` has the details.

## Modules

| Module | Content |
| --- | --- |
| `talos-kmp-config` | `Talosconfig.parse`: contexts, endpoints, nodes, CA, certificate and key (decoded to PEM). Size and alias limits, parser messages never quote the input, `toString` never shows the key |
| `talos-kmp-api` | Protocol types generated by Wire from the vendored Talos protos (v1.14.7), pruned to the calls the client makes and the resource specs it decodes. See its `src/commonMain/proto/README.md` |
| `talos-kmp-client` | `TalosClient`, its models and `TalosException`; `GrpcTalosClient` (common protocol logic over a Wire `GrpcClient`); on the JVM `TalosClients`, `TalosIdentity` and the TLS setup |

## Identity and TLS

Talos authorizes by the role in the client certificate (`os:reader`, `os:operator`, `os:admin`, ...). Two ways to
present one:

- `TalosIdentity.Pem`: key and certificate as a talosconfig carries them (Ed25519 from `talosctl`, ECDSA or RSA).
- `TalosIdentity.KeyManager` / `TalosIdentity.of(key, chain)`: a key the platform holds, for example in the Android
  Keystore or on a PKCS#11 token, with a certificate the Talos OS CA signed. The key signs the handshake in its own
  provider and never leaves it.

The server must chain to the Talos CA of the context and to nothing else; hostname verification stays on.

Talos servers sign with Ed25519, which Android's platform TLS (Conscrypt) does not offer: the handshake fails
there. The JVM transport therefore runs TLS 1.3 through Bouncy Castle's JSSE on every JVM, desktop and Android.
With a PEM identity Bouncy Castle's provider does the crypto too; with a platform key the platform providers do it
(they have Ed25519 and X25519 on desktop JDKs and Android 13 and later), so the key's own provider signs.
Certificates are always parsed by Bouncy Castle: its JSSE matches certificates by the key's algorithm name, and the
JDK calls Ed25519 keys "EdDSA".

TLS 1.3 is the only version the client offers and accepts, with the three TLS 1.3 cipher suites of Go's TLS, which
apid uses. A server that does not speak TLS 1.3 (something in front of apid that speaks only TLS 1.2, for example)
fails the call with `TalosException.TlsVersionUnsupported`, a kind of `Unavailable`: the call moves on to the next
endpoint, and when none answers, that is the failure.

Closing a client returns at once and closes its connections within moments, each with a TLS close_notify. Bouncy
Castle's JSSE logs through `java.util.logging` (on Android to logcat); on the JVM a client that is closed leaves
nothing there, and neither does a connection the keepalive gives up. Two cases may still log a warning: a handshake
that is still running when the client is closed, and a connection that has not closed itself two seconds after the
close and is then closed outright. On Android this is not checked here; the check on a device belongs to poctos
(the maintainer's task list, P2-1).

## Status

Version 0.2.0, not published to a Maven repository: consume it as an included build. The API may change in any 0.x
release; `api/` in each module records it. Tested against Talos 1.12 to 1.14, see
[docs/COMPATIBILITY.md](docs/COMPATIBILITY.md).

Unreleased (on `main`, not tagged):

- Resources: `disks`, `networkLinks`, `networkAddresses` and `mounts` with their models (`Disk`, `NetworkLink`,
  `NetworkAddress`, `Mount`), and `resource` and `resources` for any type (`TalosResource`, `ResourceMetadata`), see
  "Resources".
- `TalosException.UnknownResourceType`, a kind of `NotFound`. `NotFound` is open for it; only this library may
  subclass it.
- API: `TalosClient` has six new methods, so a class that implements it has to add them; one that delegates with
  `by` gets them. `talos-kmp-api` has the generated specs of disks, block mounts, links and addresses, for fakes in tests.
- Protocol files: `resource/definitions/block` and `network` of Talos v1.14.7, and the two `google/api/expr` files
  `block.proto` imports.

0.2.0:

- Log streams: `logs`, `dmesg` and `logIds`, see "Log streams". A client runs up to 64 log streams at a time
  (`maxLogStreams`); `LogLimits` bounds a line and the text waiting for a slow collector.
- TLS 1.3 alone, with the three TLS 1.3 suites of Go's TLS. 0.1.1 also offered TLS 1.2 and its suites. A server
  that does not speak TLS 1.3 fails with the new `TalosException.TlsVersionUnsupported`, a kind of `Unavailable`.
- When no endpoint answers, the failure reported carries those of the other endpoints as suppressed exceptions,
  for calls and for streams. Before, they were dropped.
- Closing a client closes its connections within moments, each with a TLS close_notify, and on the JVM without a
  warning in the log. Before, a connection in use at that moment stayed open for up to five minutes.
- The client pings its connections every six minutes; a connection that died silently fails its calls within about
  12 minutes, and its socket is closed.
- An endpoint that accepts the connection and then says nothing in TLS is skipped after the connect timeout. Before,
  the call ended with `DeadlineExceeded` and the next endpoint was never tried.
- A timeout the caller puts around a call (`withTimeout`) is the caller's again. Before, the call threw
  `DeadlineExceeded` for it.
- A list call that is given up closes its HTTP/2 stream.
- API: `TalosClient` has `logs`, `dmesg` and `logIds`; `TalosClients.create` has a new last parameter,
  `maxLogStreams`; `GrpcTalosClient` has a second constructor that takes a `TalosTransport` per endpoint (the
  client for calls and the client for streams), and the constructor of 0.1.1 is unchanged. `Unavailable` is open for
  `TlsVersionUnsupported`; only this library may subclass it.

0.1.1 reads the machine status under its real resource id (`machine`), which 0.1.0 got wrong.

Tested:

- JVM: config parsing; the client against a local HTTP/2 gRPC server with an Ed25519 CA and required client
  certificates (unary and streaming calls, the `node` metadata, failover, deadlines, gRPC errors, a server outside
  the CA, a client from another CA, a platform-held ECDSA key, an endpoint that is silent in TLS, the connections
  closed with the client, each with a TLS close_notify and without a warning in the log; TLS 1.3 alone in the
  ClientHello, a server that speaks only TLS 1.2 refused, Bouncy Castle's and the JDK's); log streams against the same server (chunks cut inside a line and inside a character, an
  ending, a failing and a breaking stream, cancellation, a stalled collector, a quiet stream beyond the call
  timeout, the limit of streams, more than that many streams given up one after the other); the resource calls
  against the same server answering COSI as apid does (each typed resource in the shapes of Talos 1.12 to 1.14, enum
  values newer than the protocol files, an unknown type, a missing resource, a refused type).
- Android emulator (API 37), by hand: Bouncy Castle's JSSE completes TLS 1.3 with h2 against a Talos v1.14.7 node, where
  the platform TLS fails.
- Live: `LiveTalosTest` runs every call against every node of a real cluster, one test per call, follows the
  kubelet and the kernel log of a control plane node, and closes a client while it follows a log, which must leave
  nothing in the log, when `TALOS_KMP_IT_TALOSCONFIG` names a talosconfig; reported as skipped otherwise, so the
  build skips it. The workflow `compatibility.yml` runs it against a docker cluster of each of the three newest Talos
  minors, weekly and on changes to `main`; `docs/COMPATIBILITY.md` says where to see the latest result. For 0.2.0
  every test passed on Talos 1.12, 1.13 and 1.14; the result files are in `docs/compatibility/0.2.0/`.
- iOS: compiled. There is no iOS transport yet (Wire's gRPC client has no HTTP/2 engine there): `GrpcTalosClient`
  works with a `GrpcClient` the consumer provides.

Not there yet: write calls (reboot, upgrade, apply-config), the event stream, watching resources (`talosctl get
--watch`), resource aliases and default namespaces, the logs of Kubernetes containers and listing them, `nodes`
fan-out in one call.

What 1.0 needs is in [docs/ROADMAP.md](docs/ROADMAP.md). Which Talos versions each release was tested against is in
[docs/COMPATIBILITY.md](docs/COMPATIBILITY.md).

## Security

Report vulnerabilities privately, see [SECURITY.md](SECURITY.md).

## License

Copyright 2026 Johannes Küber. Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). The vendored Talos protocol definitions are MPL-2.0, see
`talos-kmp-api/src/commonMain/proto/`.
