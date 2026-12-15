<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# talos-kmp, unreleased (0.5.0)

The API that is to be frozen for 1.0. Nothing is published, so nothing is kept for old callers: every row is a change to
make when moving from 0.4.

## Migration

| Before | 0.5.0 | Why |
| --- | --- | --- |
| `GrpcTalosClient(transports, ...)`, `TalosTransport(endpoint, calls, streams)` | gone from the API; `TalosClients.create` or `TalosClients.fromContext` builds every client | They put Wire's types into the API, and a transport of one's own had no guard of the paths it sends, could send a write twice and could not say whether a request left |
| `GrpcTalosClient.DEFAULT_CALL_TIMEOUT`, `DEFAULT_UPGRADE_TIMEOUT`, `DEFAULT_MAX_LOG_STREAMS` | gone; the defaults are 15 seconds and 64; the upgrade and its 5 minutes went with the writer's `upgrade`, see below | They belonged to the hidden class |
| `TalosClients.create(endpoints, ca, identity, callTimeout, connectTimeout, maxLogStreams)` | `TalosClients.create(endpoints, ca, identity) { callTimeout = 10.seconds }`, the settings in a block (`TalosClientConfig`) | A new setting is then a new property; a parameter more would break every caller |
| `TalosClients.fromContext(context, callTimeout)` | `TalosClients.fromContext(context) { callTimeout = 10.seconds }`, with all three settings | The same block; before, only the call timeout could be set |
| a `connectTimeout` that was not given: 5 seconds | a third of `callTimeout`, 5 seconds at most: the same from a `callTimeout` of 15 seconds on, shorter below. Set `connectTimeout = 5.seconds` to keep it | With a short `callTimeout` an endpoint that stays silent used up the call, and the next one was never asked |
| a `connectTimeout` equal to `callTimeout` or above it | `IllegalArgumentException`, whichever is set first | It never took effect: the call ended before it |
| a timeout of zero, below a millisecond or beyond a day | `IllegalArgumentException` that names the setting | Zero meant "none" to the transport in one place and "at once" in another |
| `copy()` and destructuring of `TalosVersion`, `UnmetCondition`, `MachineStatus`, `ServiceStatus`, `MemoryUsage`, `LoadAverage`, `EtcdMember`, `EtcdMemberStatus`, `ClusterMember`, `Disk`, `NetworkLink`, `NetworkAddress`, `Mount`, `ResourceMetadata`, `LogLine`, `WriteAccepted` | gone: read the properties, or call the constructor. `equals`, `hashCode` and `toString` are as before | They were data classes, whose `copy` and `componentN` make every new property a break. Talos adds fields often |
| compiled code that calls the constructor of `ResourceMetadata` with its 8 arguments | compile it again; the source stays as it is. The constructor has 10, `labels` and `annotations` last and empty unless given | They are read now, see below. The old constructor is not kept for compiled code, which begins with 1.0 |
| a list of resources of up to 32 MiB of specs | labels and annotations count towards the 32 MiB | They are read now, and may be as large |
| `TalosWriter.upgrade`, `WriteAction.UPGRADE`, `OutgoingWrite.image` and `stage`, `WriteAccepted.ack`, `UpgradeRequest` and `UpgradeResponse` of the protocol artifact | gone; `OutgoingWrite(action, node, endpoint, trust, rebootMode, force, attempt)`, `WriteAccepted(actorId)`. The transports refuse Talos's upgrade call | Talos 1.18 removes the call. An upgrade comes back after 1.0, the way 1.18 wants it |
| `taloskmp.client.RebootMode`, `taloskmp.client.WriteAccepted` | `taloskmp.writes.RebootMode`, `taloskmp.writes.WriteAccepted` | Types of the writes artifact belong to its package |
| a class of one's own that implements `TalosClient`, `TalosWriter` or `TalosWriterProvider`, with `by` too | `FakeTalosClient` of the new artifact `talos-kmp-testing`, for tests. Anything else needs the opt-in `TalosClientImplementation` or `TalosWriterImplementation` and may break in a minor release | These interfaces get members in 1.x |
| `client.writer()` | `client.writer(SendCheck.Always)`, or a check | A write without a check is written out, not what a forgotten argument does |
| the artifact `talos-kmp-api` | `talos-kmp-protocol`, the packages unchanged. It has the generated protocol types and is outside the promise: do not declare it, but for a fake server in tests, at the same version | It was never the API, as its name said |
| `cosi.resource.Metadata(...)` of the protocol artifact, by position or in compiled code | two parameters more before `unknownFields`, `labels` and `annotations`; name the arguments and compile again | Generated types follow the protocol and are outside the promise |
| `LogLimits.DEFAULT_MAX_LINE_BYTES`, `LogLimits.DEFAULT_MAX_BUFFERED_BYTES`, `Talosconfig.MAX_SIZE` in an annotation or another `const` | `val`, no longer `const` | A `const` is copied into the code that uses it, which would keep the old value after a change |
| the constructor of `TalosContext` of 0.3, hidden and only for compiled code | gone; compile against 0.5.0 | Nothing published needs it |
| `TalosException.Unavailable` for a call of a closed client, or one that `close` cut short | `TalosException.ClientClosed`, a subtype: a `catch` of `Unavailable` still gets it. A write under way stays `UnknownOutcome`, now with `ClientClosed` as its cause | "You closed it" and "the network is down" looked alike |
| a call that `close` cancelled may end with a `CancellationException`, or with `DeadlineExceeded` | `ClientClosed` | A cancellation that is not the caller's must not look like one |
| `dmesg(node, tail = true)` | `dmesg(node, onlyNew = true)` | `tail` is a number of lines in `logs` and was a switch here |
| `valueOf(name)` of a library enum, or a `when` without `else` | a `when` with an `else` | An enum may get a constant in a minor release |
| `TalosEndpoint.baseUrl` | gone; `toString()` is the address dialled | Only the transport needs it |
| a client on iOS over a `GrpcClient` of one's own | none | It never ran there; an iOS factory can come later without a break. 1.0 publishes no iOS artifact |

## Added

- `talos-kmp-testing`, a new artifact for test classpaths, with `FakeTalosClient`: no network, reads to override, and a
  writer that treats its check as the client's own does.
- `ResourceMetadata.labels` and `annotations`, for any resource.
- `TalosException.ClientClosed`. The direct kinds of `TalosException` are fixed from here on: a new failure is a subtype
  of one of the nine.
- `TalosIdentity.Pem(certificatePem, privateKeyPem: ByteArray)`: the library keeps neither the array nor a text copy of
  it, and the caller may overwrite the array once `TalosClients.create` has returned.

## Changed

- Answers are decoded, sorted and converted on `Dispatchers.Default`, no longer on the caller's dispatcher. An
  answer that arrived in time is decoded, however long that takes.
- The threads that run a call, connect, or read and write a connection do not keep the host in their name
  (`talos-kmp call`, `talos-kmp connect`, `talos-kmp connection`). One idle OkHttp thread may show the host of one
  endpoint for minutes, until OkHttp's next task: OkHttp names its threads itself and has no switch for it.

## Corrected

- The documentation said that `os:operator` reads sensitive resources. Only `os:admin` does.
