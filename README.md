# talos-kmp

A Kotlin Multiplatform client for the [Talos](https://www.talos.dev) API: what `talosctl` reads, and reboot and
shutdown, in pure Kotlin, without the `talosctl` binary.

Its write calls reboot and shut down real machines, and the caller is responsible for what they do. talos-kmp is provided as
is, without warranty. It is developed with the best intentions and with security in mind, but no guarantees are given.

talos-kmp is an unofficial library. It is not affiliated with or endorsed by Sidero Labs or the Kubernetes project.

## Getting started

```kotlin
// build.gradle.kts
dependencies {
    implementation("io.github.johnnycube:talos-kmp-client:0.8.0")
}
```

From 1.0.0 on the artifacts go to Maven Central, some time after the tag. As long as a version is not there, the line needs the
included build that "Status" describes: a checkout of the tag beside your project, and one line in its `settings.gradle.kts`.
Your own Gradle, on your JDK, then compiles the library too. That was tried only with Gradle 9.9.4 and JDK 27 on Linux x86-64,
in a project with Kotlin 2.5.0; other versions and systems may work or not. A project on Kotlin 2.2 with an included build was
never tried: the minimum below is that of the published artifacts.

With the published artifacts, a project needs Kotlin 2.2.10 or newer and Java 17, an Android app a `minSdk` of 30 and what
"Android" below says. Every call is a suspend function, so the example stands in a coroutine, off the UI thread because
`fromContext` blocks for a moment:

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

A client has three settings, each with a default:

```kotlin
val client = TalosClients.create(endpoints, caPem, identity) {
    callTimeout = 10.seconds       // of each endpoint attempt, not of the whole call; 15 seconds unless set
    connectTimeout = 2.seconds     // to connect, and again for the TLS handshake; see below for the default
    maxLogStreams = 8              // further log streams wait for a place; 64 unless set
}
```

`TalosClients.fromContext(context) { ... }` takes the same block. A `connectTimeout` that is not set is a third of
`callTimeout`, 5 seconds at most (and 5 seconds with the default `callTimeout`). One that is set must be below
`callTimeout`, whichever of the two lines comes first; otherwise no client is built (`IllegalArgumentException`). Better
keep it well under half of `callTimeout`: connecting and the TLS handshake may each take that long, and when they use up
the call's time, as with a first endpoint that takes the connection and stays silent, the call fails and the next endpoint
is never asked. Looking up a host name is bounded by `callTimeout` only. Both functions block for a moment, see "Threads
and cancellation".

Targets: JVM (also used by Android), iOS (`iosArm64`, `iosSimulatorArm64`): compiled in the build, not
published in 1.0.

## What it does

| Call | `talosctl` equivalent |
| --- | --- |
| `version(node)` | `talosctl version` |
| `hostname(node)` | `talosctl read /proc/sys/kernel/hostname`: the kernel's name, without the domain |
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
| `dmesg(node, follow, onlyNew)` | `talosctl dmesg`, with `-f` and `--tail` |
| `logIds(node)` | the logs a node keeps (what `talosctl logs` completes) |
| `reboot(node, mode)` | `talosctl reboot`, with `--mode` |
| `shutdown(node, force)` | `talosctl shutdown`, with `--force` |

Two writes and nothing else, see "Writes". Every call targets one node (the `node` gRPC metadata, like
`talosctl -n`); null asks the endpoint itself, except for a write, which needs a node. A node that is empty, not printable
ASCII or has a comma is an `IllegalArgumentException`.

Endpoints are tried in order and the one that answered is remembered; only an unreachable endpoint (connection or TLS
failure) moves on to the next, a gRPC error is the answer. So `TalosException.Unavailable` has two meanings: no endpoint could
be reached, or one answered with the status `UNAVAILABLE`, for example because it cannot reach the node. A complete
message the client cannot decode or does not take is `TalosException.Protocol`, for a write `UnknownOutcome`; no other endpoint
is asked. An answer that breaks off, has no `grpc-status` or is an HTTP error counts as a broken connection: the next endpoint
is asked, and a write is `UnknownOutcome`.

An answer is read into memory whole. One message may have 32 MiB, Talos's own limit, which `talosctl` has too; a larger one is
refused before it is read. The client asks for no compressed answer and refuses one, so that a small answer cannot unpack to a
large one.

A client runs up to 64 reads at a time, for all endpoints and nodes together. A further one waits for a place, and the wait
counts towards its `callTimeout`. The calls share one HTTP/2 connection, but those that start before there is one each open
their own. So an app that starts many reads at once on a new client does well to make one call first: 64 parallel first calls
open 64 TLS connections, and 63 of them are closed again.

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

With `os:admin`, and with no other role, `resource` and `resources` return the sensitive types too, the secret verbatim in
`yamlSpec` and `protoSpec`: private keys of the cluster's certificate authorities, tokens. Do not log, cache or show
such a spec unawares.

A list, `clusterMembers` included, holds at most 10,000 resources and 32 MiB as the node sent them; beyond either it fails
with `Protocol`. A single resource is one message, with the 32 MiB of any other.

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
- A client runs up to 64 log streams at a time (`maxLogStreams`); a further one waits for a
  place. Streams share the connection of the other calls and never hold them up.

The KDoc of `TalosClient` has the details.

## Writes

`TalosClient` only reads. The writes, `reboot` and `shutdown`, are on its writer, in the artifact
`talos-kmp-writes`, which only the module that writes declares and opts in to:

```kotlin
// build.gradle.kts of the one module that writes
dependencies {
    implementation("io.github.johnnycube:talos-kmp-writes:0.8.0")
}
kotlin { compilerOptions { optIn.add("io.github.johnnycube.taloskmp.writes.TalosWriteApi") } }
```

```kotlin
try {
    // Asked right before each endpoint attempt leaves; false sends nothing.
    // It allows only what it names: without the action, a check made for a reboot would allow a shutdown.
    val accepted = talos.writer { write ->
        write.action == WriteAction.REBOOT && write.node == confirmed.node && stillAllowed()
    }.reboot(node)
    // started on the node (accepted.actorId): poll machineStatus(node)
} catch (e: TalosException.NotSent) {
    // the check said no (or threw): certainly nothing was sent
} catch (e: TalosException.UnknownOutcome) {
    // may or may not have happened: look at the node first, never repeat it blindly
} catch (e: TalosException) {
    // refused, nothing happened: PermissionDenied for the role, Failed with the node's reason, Unavailable
} catch (e: TalosFenceRefusedException) {
    // a bug of talos-kmp: its transport refused the request, nothing was sent; report it, do not retry
}
```

`talos-kmp-client` depends on `talos-kmp-writes` with `implementation`, and that fences JVM and Android compilations
only: there a module that does not declare it cannot name the writer, so it cannot write. Kotlin/Native compilations
and the shared metadata compilations (`commonMain`, `iosMain` and other intermediate source sets) see
`talos-kmp-writes` transitively through the client's `commonMain` `implementation` dependency, so there a module can
name `TalosWriter` without declaring the artifact, and only the opt-in marker stands. Keep a module that must stay
read-only a JVM or Android module, and look for writes with a check of the JVM
bytecode: any public entry of the client that returns a writer is named `writer`, today and in later versions
(`api/public-api.txt` classifies each as `GATED`), so such a check finds it by that name.

`reboot` and `shutdown` change a machine; nothing else does. Each needs exactly one node, an address or a
name in printable ASCII without a comma; anything else is refused before any call (for a read too) and before the
check is asked.

- **One session.** The writer is the client itself: its transports, endpoints and mutual-TLS identity. It takes no
  endpoint, credential or setting, needs no further authentication, and has no `close`; once the client is closed,
  every write fails with `ClientClosed` before the check is asked, also between two endpoint attempts. Closing the
  client while a write is under way may end that write with `UnknownOutcome` although its request had not left yet:
  the client cannot always tell, and does not guess.
- **The check.** `SendCheck.allows` gets the `OutgoingWrite` of each endpoint attempt (action, node, endpoint, TLS
  trust, reboot mode, force, attempt) right before the attempt is handed to the transport, and again for
  every further endpoint. False, or a check that throws an `Exception`, ends the write with `TalosException.NotSent`
  (`REFUSED`, `CHECK_FAILED`, the attempt); no further endpoint is tried, and the failures of endpoints tried before
  are its suppressed exceptions. An `Error` from the check (an `AssertionError`, a `TODO()`) is not caught: it leaves
  the write unchanged, and nothing is sent either. The writes run on a dispatcher without a limit per endpoint, so a
  write never waits behind other calls after its check said yes. What is left, when the attempt needs a new
  connection: the DNS lookup of a host name (bounded only by the call timeout), a connect per resolved address and
  the TLS handshake. There is no default: `writer(SendCheck.Always)` allows every attempt, and says so. A check may be
  asked more than once per attempt and from any thread (the client asks once today, and a fake may differ),
  so it must be idempotent, free of side effects and thread-safe; a write is sent only if every asking said yes.
- **The trust.** `OutgoingWrite.trust`, a `ConnectionTrust`, says which certificates the connection of the attempt
  accepts from the node, from the client's own TLS setup and never from the caller: a check can bind a write to the
  CA the user confirmed for the cluster. For a client of `TalosClients` its `kind` is `TrustKind.CUSTOM_CA` and
  `caCertificatesSha256` holds the SHA-256 of the DER encoding of each certificate of the CA PEM, in the PEM's order,
  as 64 lowercase hex digits (what `openssl x509 -noout -fingerprint -sha256` prints per certificate, without the
  colons). `TrustKind.UNKNOWN` is for a
  client that has no TLS setup to describe, a fake for example. Every certificate of the CA PEM is a trust anchor, so for a PEM with more than one
  certificate the first fingerprint alone does not say what the client trusts: a check compares the whole list with
  what was confirmed, and an app that stores only the first fingerprint either stores them all or refuses such a PEM.
  There is no kind for system roots, for no verification, for plain HTTP or for CA pins: the library uses none of them.

  ```kotlin
  val writer = talos.writer { write ->
      write.trust.kind == TrustKind.CUSTOM_CA && write.trust.caCertificatesSha256 == confirmed.caSha256 &&
          write.action == WriteAction.REBOOT && write.node == confirmed.node
  }
  ```

| Call | Role Talos 1.12 to 1.14 and v1.15.0-rc.0 require | What Talos does |
| --- | --- | --- |
| `reboot` | `os:operator` or `os:admin` | Stops pods and services and restarts (`RebootMode.DEFAULT`: kexec when the machine allows it; `POWERCYCLE`: through the firmware). No drain, no check of etcd |
| `shutdown` | `os:operator` or `os:admin` | Cordons and drains the Kubernetes node (not with `force`), stops everything and powers off |

Another role is `PermissionDenied`, before the node does anything. A node in docker refuses both with
`Failed`, status `FAILED_PRECONDITION`: Talos does not reboot or shut down in container mode.
What a virtual machine did after each call, with times: `docs/COMPATIBILITY.md`, "A real reboot and shutdown".

- **Accepted is not done.** Talos answers when it has started the action: `WriteAccepted` has its actor id. The
  action runs afterwards.
- **At most once.** The library never repeats a write, and the JVM transport never sends a request twice: no
  redirects, no retries of OkHttp's own (a 503 with `Retry-After: 0`, a 421, a connection failure), for every call.
  A write moves on to the next endpoint only when the request certainly did not leave (connection or TLS handshake
  failed); `Unavailable` when no endpoint could be reached.
- **Refused.** Only a status Talos gives before it acts is a refusal, and nothing happened: `PERMISSION_DENIED`,
  `UNAUTHENTICATED`, `FAILED_PRECONDITION`, `INVALID_ARGUMENT`, `UNIMPLEMENTED`, `NOT_FOUND`, and `UNKNOWN` (a plain
  error of a Talos handler).
- **Unknown outcome.** Everything else is `TalosException.UnknownOutcome`, neither success nor failure: a timeout, a
  call that broke after the request was on its way, any other status (`UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INTERNAL`,
  `RESOURCE_EXHAUSTED`, ...), an answer that cannot be read. Show it as such and look
  at the node before doing anything else. A coroutine cancelled during a write leaves the same uncertainty.
- **Only through the writer.** `talos-kmp-protocol` has the messages of the writes but no generated method that sends
  one: `GrpcMachineServiceClient` has none of them, so nothing there goes around these rules. The build holds the
  client to it. `talos-kmp-client/api/public-api.txt` classifies every public entry as one that hands out the writer,
  one that cannot reach the network, or a read. Every read is called against a fake apid that allows only read
  methods, and source rules keep the write methods and every raw call of a transport in the writer. `consumer-check`
  compiles a write in a module without `talos-kmp-writes` and one without the opt-in, and both must fail. At run
  time, the transports `TalosClients` builds send only the read methods the client uses, and the two writes only
  with a gate that the writer alone attaches (and that never leaves the device); anything else is refused before it
  leaves, and the call fails with a `TalosFenceRefusedException` (an `IllegalStateException`, not a
  `TalosException`), a fault of the library, with nothing sent, no further endpoint tried and nothing retried. No
  client is without this guard: `TalosClients` is the only way to one.
- **Not sent, or not known.** Three ends of a write each have a type of their own: the guard refused it,
  `TalosFenceRefusedException`, nothing sent, a bug of the library; the client was closed before an endpoint attempt,
  `TalosException.ClientClosed`, nothing sent; the client was closed while the write was under way,
  `TalosException.UnknownOutcome` with a `ClientClosed` as its cause, it may have been sent.
- **Following it.** Poll `machineStatus(node)`: `RUNNING`, then `REBOOTING` or `SHUTTING_DOWN`, then
  unreachable, then `BOOTING` and `RUNNING` and ready again. A poll that never saw the node leave `RUNNING` proves nothing: a reboot by kexec can fall between two polls.
  The event stream is not offered.
- **No upgrade.** It comes after 1.0, in the way Talos 1.18 wants it (`docs/ROADMAP.md`). Until then the transports
  refuse Talos's upgrade calls like every other call the client does not make.

## Threads and cancellation

- A client and its writer may be used from several threads at once.
- The suspend functions block no thread of the caller. Answers are decoded, sorted and converted on
  `Dispatchers.Default`, and the call resumes on the caller's dispatcher.
- `TalosClients.create` and `fromContext` do block: they parse the certificates and the key and set up TLS. Call them off
  the UI thread. They open no connection.
- The flows of `logs` and `dmesg` are cold. A wrong argument is thrown at the call, every other failure in the flow. A
  followed flow that completes means that the node ended the call.
- The threads that run a call, connect, or read and write a connection do not keep the host in their name. One idle OkHttp
  thread may show the host of one endpoint for minutes, until OkHttp's next task.
- Cancelling a coroutine cancels its call. A cancelled write has an unknown outcome, and no exception says so.
- Java callers are not supported. Every call is a suspend function, and Java does not see the opt-in markers.

## Testing your code

`talos-kmp-testing`, on a test classpath only (`testImplementation("io.github.johnnycube:talos-kmp-testing:0.8.0")`), has
`FakeTalosClient`: a `TalosClient` without a network. Override the reads
a test needs; every other one throws with its name. No opt-in is needed, and a fake written today still compiles when
`TalosClient` gets a member, unless it has a member of that name and those parameters already: Kotlin then asks for an
`override`.

```kotlin
val talos = object : FakeTalosClient() {
    override suspend fun hostname(node: String?) = "cp-1"
}
```

Its writer asks the check as the client's own does: before every endpoint attempt, with what is about to leave; one set
of tests holds both to it. `sent` has what left, `unreachable` the endpoints that do not answer, `onSent` says how a write
ends, and `rewrite` plays a client that sends something else than it was asked for, which a good check refuses. A read
gets the node name as the caller gave it, also one that the client refuses (anything but printable ASCII, or with a comma).

A test that wants a server instead, to run the real client against, may declare `talos-kmp-protocol` as well, for the
messages such a server answers with. That is its one use: in tests, at the version of `talos-kmp-client`, and without a
promise (rule 6).

## What 1.x will keep

The rules the API follows from 1.0 on. Until then any 0.x release may still change it. Two things hold it. For compiled
code, the ABI dumps of every x.y.0 release stay in `compatibility/api-baseline/`, and the build fails when today's API lacks
something of them. For source code, `consumer-check`'s `PublicApi.kt` uses every public declaration with named arguments, and
`PositionalCallsTest.kt` holds the order of the parameters. All of them are only added to after 1.0.

1. No public class is a data class. A new property comes last in the constructor and has a default; the old constructor
   stays for compiled code, hidden and with the defaults it had. Do not rely on the text of `toString`. The default of a
   setting (`TalosClientConfig`) may change, with a note.
2. `TalosClient`, `TalosWriter` and `TalosWriterProvider` are implemented by this library only, and may get members in a
   minor release. Call them; do not implement them, `by` included. The compiler asks for an opt-in, and who gives it
   accepts that a minor release may break that class. Java, `java.lang.reflect.Proxy` and the mocking libraries are not
   stopped, and no promise holds for them. For tests there is `FakeTalosClient`.
3. An enum may get a constant in a minor release, because Talos does, and `TalosIdentity` another kind. Write an `else`.
4. The direct kinds of `TalosException` are fixed. A new failure is a subtype of one of them, as `ClientClosed` is one
   of `Unavailable`. A `when` over the kinds needs no `else`.
5. A function never gets a further parameter, not even one with a default. It gets an overload.
6. Experimental declarations and the protocol types of `talos-kmp-protocol` are outside the promise. That artifact is
   published because the client needs it at run time. Do not declare it, but for one use: a fake server in tests, at the
   same version as `talos-kmp-client` and ready to change with it.
7. The promise covers the JVM artifacts, which Android uses. The iOS targets are compiled in the build and are not
   published in 1.0; they come after it.
8. The JVM artifacts need Java 17 and, on Android, API level 30 (Android 11), the lowest level they are tested on, by an app
   that uses them. The build compiles against the class library of Java 17. Either level rises only in a minor release, with a
   note, never in a patch. The Talos versions are the three newest minors, by the
   [support policy](docs/COMPATIBILITY.md#3-support-policy): a Talos version is dropped only in a minor release too.
9. Use all talos-kmp artifacts at one version. An interface in one of them is implemented in another, so a mix may lack a
   method that a caller compiled against. Gradle sees to it: each artifact has constraints on the others, so the highest
   version asked for is the version of all. Maven does not read the constraints of a dependency: a Maven build names every
   talos-kmp artifact it uses, with one version property.

A consumer needs Kotlin 2.2.10 or newer, which the Android Gradle plugin 9.5.3 brings. Before Kotlin 2.3 the three
properties of the type `kotlin.time.Instant` (`ServiceStatus.lastHealthChange`, `ResourceMetadata.created` and `updated`)
ask for `@OptIn(ExperimentalTime::class)`.

## Android

Bouncy Castle does the TLS with a node, and each of its jars has the same licence file. So every Android app needs
`packaging { resources { pickFirsts += "META-INF/LICENSE.md" } }`.

An app that shrinks with R8 also needs rules for the classes Bouncy Castle's providers load by name. They are not in the jar
of the library: copy these. They are for Bouncy Castle 1.87, the version of this release, and come from an app that runs this
client shrunk, with a test that fails without each of them; look here again when you raise talos-kmp. A rule that is missing
may not crash: TLS then offers less, or another provider takes its place. So connect to a node with the shrunk app.

```proguard
-dontwarn org.bouncycastle.**

# Ed25519, the keys and certificates of Talos up to 1.14, and X25519; X448 decides what the ClientHello offers.
-keep class org.bouncycastle.jcajce.provider.asymmetric.EdEC$Mappings,
            org.bouncycastle.jcajce.provider.asymmetric.edec.KeyFactorySpi$Ed25519,
            org.bouncycastle.jcajce.provider.asymmetric.edec.KeyFactorySpi$X25519,
            org.bouncycastle.jcajce.provider.asymmetric.edec.KeyPairGeneratorSpi$X25519,
            org.bouncycastle.jcajce.provider.asymmetric.edec.KeyAgreementSpi$X25519,
            org.bouncycastle.jcajce.provider.asymmetric.edec.KeyAgreementSpi$X448,
            org.bouncycastle.jcajce.provider.asymmetric.edec.SignatureSpi$Ed25519 { public <init>(); }

# ML-KEM, the post-quantum half of the key exchange. Without it TLS falls back to X25519 alone, and says nothing.
-keep class org.bouncycastle.jcajce.provider.asymmetric.MLKEM$Mappings,
            org.bouncycastle.jcajce.provider.asymmetric.mlkem.MLKEMKeyPairGeneratorSpi,
            org.bouncycastle.jcajce.provider.asymmetric.mlkem.MLKEMKeyFactorySpi$MLKEM768,
            org.bouncycastle.jcajce.provider.asymmetric.mlkem.MLKEMKeyFactorySpi$MLKEM1024,
            org.bouncycastle.jcajce.provider.asymmetric.mlkem.MLKEMKeyGeneratorSpi$MLKEM768,
            org.bouncycastle.jcajce.provider.asymmetric.mlkem.MLKEMKeyGeneratorSpi$MLKEM1024 { public <init>(); }

# ECDSA: the certificates of Talos 1.15, and the NIST curves.
-keep class org.bouncycastle.jcajce.provider.asymmetric.EC$Mappings,
            org.bouncycastle.jcajce.provider.asymmetric.ec.KeyFactorySpi$EC,
            org.bouncycastle.jcajce.provider.asymmetric.ec.KeyPairGeneratorSpi$EC,
            org.bouncycastle.jcajce.provider.asymmetric.ec.KeyAgreementSpi$DH,
            org.bouncycastle.jcajce.provider.asymmetric.ec.SignatureSpi$ecDSAnone,
            org.bouncycastle.jcajce.provider.asymmetric.ec.SignatureSpi$ecDSA256,
            org.bouncycastle.jcajce.provider.asymmetric.ec.SignatureSpi$ecDSA384,
            org.bouncycastle.jcajce.provider.asymmetric.ec.SignatureSpi$ecDSA512,
            org.bouncycastle.jcajce.provider.asymmetric.ec.AlgorithmParametersSpi { public <init>(); }

# RSA: client keys and CAs of your own.
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA$Mappings,
            org.bouncycastle.jcajce.provider.asymmetric.rsa.KeyFactorySpi,
            org.bouncycastle.jcajce.provider.asymmetric.rsa.DigestSignatureSpi$SHA256,
            org.bouncycastle.jcajce.provider.asymmetric.rsa.DigestSignatureSpi$SHA384,
            org.bouncycastle.jcajce.provider.asymmetric.rsa.DigestSignatureSpi$SHA512,
            org.bouncycastle.jcajce.provider.asymmetric.rsa.PSSSignatureSpi$SHA256withRSA,
            org.bouncycastle.jcajce.provider.asymmetric.rsa.PSSSignatureSpi$SHA384withRSA,
            org.bouncycastle.jcajce.provider.asymmetric.rsa.PSSSignatureSpi$SHA512withRSA,
            org.bouncycastle.jcajce.provider.asymmetric.rsa.AlgorithmParametersSpi$PSS { public <init>(); }

# The parser of certificates.
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509$Mappings,
            org.bouncycastle.jcajce.provider.asymmetric.x509.CertificateFactory { public <init>(); }

# SHA-2, with the HMAC of TLS 1.3. The outer classes too: the names are built from theirs.
-keep class org.bouncycastle.jcajce.provider.digest.SHA256,
            org.bouncycastle.jcajce.provider.digest.SHA256$Mappings,
            org.bouncycastle.jcajce.provider.digest.SHA256$Digest,
            org.bouncycastle.jcajce.provider.digest.SHA256$HashMac,
            org.bouncycastle.jcajce.provider.digest.SHA384,
            org.bouncycastle.jcajce.provider.digest.SHA384$Mappings,
            org.bouncycastle.jcajce.provider.digest.SHA384$Digest,
            org.bouncycastle.jcajce.provider.digest.SHA384$HashMac,
            org.bouncycastle.jcajce.provider.digest.SHA512,
            org.bouncycastle.jcajce.provider.digest.SHA512$Mappings,
            org.bouncycastle.jcajce.provider.digest.SHA512$Digest { public <init>(); }

# The ciphers of TLS 1.3.
-keep class org.bouncycastle.jcajce.provider.symmetric.AES,
            org.bouncycastle.jcajce.provider.symmetric.AES$Mappings,
            org.bouncycastle.jcajce.provider.symmetric.AES$ECB,
            org.bouncycastle.jcajce.provider.symmetric.AES$AlgParamsGCM,
            org.bouncycastle.jcajce.provider.symmetric.ChaCha,
            org.bouncycastle.jcajce.provider.symmetric.ChaCha$Mappings,
            org.bouncycastle.jcajce.provider.symmetric.ChaCha$Base7539,
            org.bouncycastle.jcajce.provider.symmetric.Poly1305,
            org.bouncycastle.jcajce.provider.symmetric.Poly1305$Mappings,
            org.bouncycastle.jcajce.provider.symmetric.Poly1305$Mac { public <init>(); }

# The path from the node's certificate to the CA. Without it the platform's own path builder decides, and says nothing.
-keep class org.bouncycastle.jce.provider.PKIXCertPathBuilderSpi_8,
            org.bouncycastle.jce.provider.CertStoreCollectionSpi { public <init>(...); }

# The trust manager and the session of the JSSE provider. Without them it has ones that know no endpoint.
-keep class org.bouncycastle.jsse.provider.ExportX509TrustManager_7,
            org.bouncycastle.jsse.provider.ExportSSLSession_8 { <init>(...); }
```

## Modules

| Module | Content |
| --- | --- |
| `talos-kmp-config` | `Talosconfig.parse`: contexts, endpoints, nodes, CA, certificate and key (decoded to PEM), how a context signs in (`signIn`) and its `cluster`. Size and alias limits, parser messages never quote the input, `toString` never shows the key; of `auth` only the keys are kept, never an identity, user name or password |
| `talos-kmp-protocol` | Not for use in your code, see rule 6. Protocol types generated by Wire from the vendored Talos protos (v1.14.7), pruned to the calls the client makes and the resource specs it decodes. See its `src/commonMain/proto/README.md` |
| `talos-kmp-writes` | The writes: `TalosWriter`, the `SendCheck` it asks before every endpoint attempt with the `OutgoingWrite` about to leave, the opt-in marker `TalosWriteApi`; and what a write takes and gives back (`RebootMode`, `WriteAccepted`), all in the package `io.github.johnnycube.taloskmp.writes`. Depends on the Kotlin standard library only. `talos-kmp-client` implements it and does not export it |
| `talos-kmp-client` | `TalosClient` (reads), its models and `TalosException`; `writer(check)` and `TalosWriterProvider`; the protocol logic over Wire, which is internal; on the JVM `TalosClients`, `TalosIdentity` and the TLS setup |
| `talos-kmp-testing` | `FakeTalosClient`, for the tests of code that uses a `TalosClient`. Belongs on test classpaths only |

## Identity and TLS

Talos authorizes by the role in the client certificate (`os:reader`, `os:operator`, `os:admin`, ...). Two ways to
present one:

- `TalosIdentity.Pem`: key and certificate as a talosconfig carries them (Ed25519 from `talosctl` up to 1.14,
  ECDSA on P-384 since 1.15, or any other ECDSA or RSA key). The key is text, or a `ByteArray` of it: the library keeps
  neither that array nor a text copy, so the caller may overwrite it once `TalosClients.create` has returned. That is
  all it promises: the parsed key stays in the client's TLS setup until the closed client is garbage collected, and
  `Talosconfig.parse` returns the key as a `String`.
- `TalosIdentity.KeyManager` / `TalosIdentity.of(key, chain)`: a key the platform holds, for example in the Android
  Keystore or on a PKCS#11 token, with a certificate the Talos OS CA signed. The key signs the handshake in its own
  provider and never leaves it.

The server must chain to the Talos CA of the context and to nothing else; hostname verification stays on. Talos
puts the node's addresses and `machine.certSANs` into apid's certificate. An endpoint at another name or address (a
load balancer, a port forward, a DNS name) that the certificate does not name fails with
`TalosException.ServerNameMismatch` (`endpoint`, and `certificateNames`, the names the certificate has), a kind of
`Unavailable`: add the name to `certSANs`. Nothing is
sent, and the call moves on to the next endpoint.

Only a client certificate signs in. A talosconfig context with `auth` (`TalosContext.signIn` other than `NONE`: the
SideroV1 keys of Omni, `basic` or a method `talosctl` does not know) has no CA, certificate or key this client could
use; check `signIn` to say why instead of "no certificate". `TalosEndpoint.parse` reads `host`, `host:port`, an IPv6
literal with or without brackets, and each of them as `https://` URL (`writtenAsUrl`). As in `talosctl`, a port that
is not given is 443 in a URL and 50000 otherwise; show the address dialled (`TalosEndpoint.toString`). What can be no host
(`a..b`, `::::`, `10.0.0.256`) is an `IllegalArgumentException`, and so is an IPv4 address in another notation than four decimal
numbers (`10.1`, `010.0.0.1`, `0x7f.1`), which the system would dial as another address than is written. So is an `xn--` label that does not decode or that OkHttp
would dial as another name (`xn--127-.0.0.1` as 127.0.0.1). A URL endpoint
speaks the same mutual TLS with the context's CA. See [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md), "What
`talosctl` does".

A client follows the system's proxy settings, as `talosctl` follows `HTTPS_PROXY`: Java's default `ProxySelector`
when the client is built, on Android the network's proxy (a Wi-Fi proxy, or the local proxy Android runs for a PAC
file). An HTTP proxy gets a CONNECT request with the endpoint's host and port and OkHttp's `Host`, `Proxy-Connection`
and `User-Agent` lines, resolves the host itself and carries the TLS connection, which ends at apid: it sees neither
a request nor the client certificate. A SOCKS proxy the selector names is followed too. A proxy that asks for
credentials or refuses the tunnel makes the endpoint `Unavailable`, with nothing sent.

Talos up to 1.14 makes its CA and every certificate with Ed25519, which Android's platform TLS (Conscrypt) does not
offer: the handshake fails there. The JVM transport therefore runs TLS 1.3 through Bouncy Castle's JSSE on every JVM,
desktop and Android. Talos 1.15 makes new CAs with ECDSA on P-384, and the certificates follow the CA; a cluster that
is upgraded keeps its Ed25519 CA until `talosctl rotate-ca` of 1.15 makes one on P-384. Both work. The ML-DSA keys of
a cluster made with `--with-pqc` (new in 1.15, off by default) do not: such a client key is refused as an unsupported
algorithm. With a PEM identity Bouncy Castle's provider does the crypto too; with a platform key the platform
providers do it (they have Ed25519 and X25519 on desktop JDKs and Android 13 and later), so the key's own provider
signs. Certificates are always parsed by Bouncy Castle: its JSSE matches certificates by the key's algorithm name, and
the JDK calls Ed25519 keys "EdDSA".

TLS 1.3 is the only version the client offers and accepts, with the three TLS 1.3 cipher suites of Go's TLS, which
apid uses. A server that does not speak TLS 1.3 (something in front of apid that speaks only TLS 1.2, for example)
fails the call with `TalosException.TlsVersionUnsupported`, a kind of `Unavailable`: the call moves on to the next
endpoint, and when none answers, that is the failure.

Closing a client returns at once, may be done twice, and ends every call: each fails with
`TalosException.ClientClosed`, a kind of `Unavailable`, so "you closed it" and "the network is down" are told apart.
The connections close within moments, each with a TLS close_notify. Bouncy
Castle's JSSE logs through `java.util.logging` (on Android to logcat); on the JVM a client that is closed leaves
nothing there, and neither does a connection the keepalive gives up. Two cases may still log a warning: a handshake
that is still running when the client is closed, and a connection that has not closed itself two seconds after the
close and is then closed outright. On Android this is not checked here: check it in your app, on a device.

## Status

Version 0.8.0 (tag `v0.8.0`), not in a Maven repository: consume it as an included build. Its API is the one
meant for 1.0, but until then any 0.x release may still change it; `api/` in each module records it. Tested
against Talos 1.12 to 1.14, see [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md); the run of 0.8.0 was made on a development
machine, not on GitHub. To use it, check out the tag next to your project and add `includeBuild("../talos-kmp")` to your
`settings.gradle.kts`.

0.8.0, notes in [docs/releases/v0.8.0.md](docs/releases/v0.8.0.md) with a table of what a user changes, the API unchanged:

- `TalosEndpoint` refuses a text that can be no host, and one that would be dialled as another host than it names: `a..b`, `10.1`,
  `xn--127-.0.0.1`.

0.7.0 has what the reviews before 1.0 found: [docs/releases/v0.7.0.md](docs/releases/v0.7.0.md) has a table of what a user
changes.

- `TlsVersionUnsupported` names its endpoint, and an endpoint's host and port are checked strictly.
- What a node may send has a bound, an answer that cannot be decoded is `Protocol`, and 64 reads run at a time.
- All artifacts are raised together, and the README has the rules for R8.

0.6.0, notes in [docs/releases/v0.6.0.md](docs/releases/v0.6.0.md), the API unchanged:

- The modules are compiled for Kotlin 2.3, so that a project with Kotlin 2.2 can use them.
- The build holds the API to the dumps of the last release, and can make the archive for Maven Central. Nothing is
  published there yet.

0.5.0 breaks callers of 0.4: [docs/releases/v0.5.0.md](docs/releases/v0.5.0.md) has a migration table with every change.

- The settings of a client stand in a block, Wire's types are gone from the API, the models are plain classes, and
  `writer` has no default check. `upgrade` is gone until after 1.0.
- `TalosException.ClientClosed`, labels and annotations of a resource, and a key as bytes the caller may overwrite.
- Two artifacts are new by name: `talos-kmp-testing` with `FakeTalosClient`, and `talos-kmp-protocol`, which was
  `talos-kmp-api` and is not for use in your code.

0.4.2, notes in [docs/releases/v0.4.2.md](docs/releases/v0.4.2.md), the API unchanged:

- The mount filesystems `nfs` and `tmpfs` of Talos 1.15 have their names in `Mount.filesystem`; before, "8" and "9".
- The P-384 keys of clusters made with Talos 1.15 are covered by tests; the library needed no change for them. 1.15 has
  prereleases only and is not supported yet.

0.4.1, notes in [docs/releases/v0.4.1.md](docs/releases/v0.4.1.md), the API unchanged:

- A TLS version alert after the request was written is no longer reported as `TlsVersionUnsupported` (which says that
  nothing was sent): a write ends with `UnknownOutcome` and moves on to no other endpoint, a read with `Unavailable`.
- The compatibility matrix is generated from committed result files and checked by `./gradlew check`.

0.4.0 (Omni contexts and proxy endpoints), notes in [docs/releases/v0.4.0.md](docs/releases/v0.4.0.md):

- `TalosContext.signIn` (`TalosSignIn`: `NONE`, `SIDERO_V1`, `BASIC`, `OTHER`) and `TalosContext.cluster`, read from
  a context's `auth` keys and `cluster`; no identity, user name or password is kept or shown.
- An endpoint written as `https://host` is dialled at 443, as `talosctl` dials it; before, at 50000.
  `https://host:port` and every endpoint without the scheme are dialled as before. `TalosEndpoint.writtenAsUrl` says
  that an endpoint was written as a URL.
- `TalosException.ServerNameMismatch` (`endpoint`, `certificateNames`), a kind of `Unavailable`, for a certificate
  that does not name the endpoint. Its message is the library's and names the certificate's names; before, it was
  OkHttp's text in a plain `Unavailable`.
- The system proxy (HTTP or SOCKS), followed before as OkHttp's default, is said in the KDoc of
  `TalosClients.create` and tested.
- `docs/COMPATIBILITY.md` records what `talosctl` does: the role of `MachineService/Kubeconfig` (`os:admin`), the
  `auth` fields, and how a URL endpoint is dialled.

The notes of the releases before: [0.3.1](docs/releases/v0.3.1.md), [0.3.0](docs/releases/v0.3.0.md) (the writes and the
resources) and [0.2.0](docs/releases/v0.2.0.md) (the log streams).

Tested:

- JVM: config parsing; the client against a local HTTP/2 gRPC server with an Ed25519 CA and required client
  certificates, and once with the ECDSA P-384 CA of Talos 1.15 (unary and streaming calls, the `node` metadata,
  failover, deadlines, gRPC errors, a server outside the CA, a client from another CA, a platform-held ECDSA key, an
  endpoint that is silent in TLS, the connections closed with the client, each with a TLS close_notify and without a
  warning in the log; TLS 1.3 alone in the ClientHello, a server that speaks only TLS 1.2 refused, Bouncy Castle's and
  the JDK's; a certificate that does not name the endpoint, for calls, streams and writes; a call through a CONNECT
  proxy and a refused tunnel); log streams against the same server (chunks cut inside a line and inside a character,
  an ending, a failing and a breaking stream, cancellation, a stalled collector, a quiet stream beyond the call
  timeout, the limit of streams, more than that many streams given up one after the other); the resource calls against
  the same server answering COSI as apid does (each typed resource in the shapes of Talos 1.12 to 1.14, enum values
  newer than the protocol files, an unknown type, a missing resource, a refused type); the writes against the same
  server answering them as Talos does by role and in container mode (the request of each, the roles, a timeout, a call
  that breaks after the request, statuses that leave the outcome unknown, an unreachable endpoint).
- Android emulator (API 37), by hand: Bouncy Castle's JSSE completes TLS 1.3 with h2 against a Talos v1.14.7 node, where
  the platform TLS fails.
- Live, on a virtual machine of its own: `LiveVmWriteTest` really reboots and shuts down one throwaway Talos machine in
  QEMU, made by `compatibility/talos_vm.py`, when `TALOS_KMP_IT_VM` names its directory; skipped otherwise.
  `VmWriteGuard` refuses every other machine, and `VmWriteGuardTest` plants each way to be another one. Both live tests
  get a writer from `LiveWriters` alone, behind its guard, and `LiveWriteSourceTest` holds every test source to that.
- Live: `LiveTalosTest` runs every call against every node of a real cluster, one test per call (a write only
  where Talos refuses it whatever the role: every node in docker and on Talos 1.12 or newer), follows the
  kubelet and the kernel log of a control plane node, and closes a client while it follows a log, which must leave
  nothing in the log, when `TALOS_KMP_IT_TALOSCONFIG` names a talosconfig; reported as skipped otherwise, so the
  build skips it. The workflow `compatibility.yml` runs it against a docker cluster of each of the three newest Talos
  minors, weekly and on changes to `main`; `docs/COMPATIBILITY.md` says where to see the latest result. For 0.2.0
  (on GitHub) and for 0.4.1, 0.4.2, 0.5.0, 0.6.0, 0.7.0 and 0.8.0 (on a development machine) every test passed on
  Talos 1.12, 1.13 and 1.14; the result files are in `docs/compatibility/<version>/`. With the code of 0.5.0 it also
  passed on v1.15.0-rc.0, a prerelease: a preview of 1.15, which is not supported yet (`docs/COMPATIBILITY.md`, note 11).
- iOS: compiled only, and not published in 1.0. There is no iOS transport yet (Wire's gRPC client has no HTTP/2 engine
  there), so nothing can build a client there.

Not there yet: signing in other than with a client certificate (Omni's SideroV1 keys, `basic`; Omni after 1.0 or
never), other writes (reset, apply-config, etcd operations; not planned), upgrades (after 1.0), the
event stream, watching resources (`talosctl get
--watch`), resource aliases and default namespaces, the logs of Kubernetes containers and listing them, `nodes`
fan-out in one call.

What 1.0 needs is in [docs/ROADMAP.md](docs/ROADMAP.md). Which Talos versions each release was tested against is in
[docs/COMPATIBILITY.md](docs/COMPATIBILITY.md).

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) says how to build and test the library, how to send a change and which rules it follows.
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) shows on one page how it is put together.

talos-kmp was developed with the help of AI: Anthropic's Claude Fable and Claude Opus.

## Security

Report vulnerabilities privately, see [SECURITY.md](SECURITY.md).

## License

Copyright 2026 Johannes Küber. Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). The vendored Talos protocol definitions are MPL-2.0, see
`talos-kmp-protocol/src/commonMain/proto/`.

talos-kmp is provided as is, without warranty. It is developed with the best intentions and with security in mind, but no
guarantees are given.

## Trademarks

Talos, Talos Linux and Sidero are trademarks of Sidero Labs, Inc. Kubernetes® is a registered trademark
of The Linux Foundation in the United States and/or other countries. They are used here only to say what the library works
with.
