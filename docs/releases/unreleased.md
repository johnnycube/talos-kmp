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
| `GrpcTalosClient.DEFAULT_CALL_TIMEOUT`, `DEFAULT_UPGRADE_TIMEOUT`, `DEFAULT_MAX_LOG_STREAMS` | gone; the defaults are 15 seconds, 5 minutes and 64 | They belonged to the hidden class |
| `TalosClients.create(endpoints, ca, identity, callTimeout, connectTimeout, maxLogStreams)` | `TalosClients.create(endpoints, ca, identity) { callTimeout = 10.seconds }`, the settings in a block (`TalosClientConfig`) | A new setting is then a new property; a parameter more would break every caller |
| `TalosClients.fromContext(context, callTimeout)` | `TalosClients.fromContext(context) { callTimeout = 10.seconds }`, with all three settings | The same block; before, only the call timeout could be set |
| a timeout of zero, below a millisecond or beyond a day | `IllegalArgumentException` that names the setting | Zero meant "none" to the transport in one place and "at once" in another |
| `TalosEndpoint.baseUrl` | gone; `toString()` is the address dialled | Only the transport needs it |
| a client on iOS over a `GrpcClient` of one's own | none | It never ran there; an iOS factory can come later without a break |
