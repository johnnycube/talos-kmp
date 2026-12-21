# Contributing to talos-kmp

talos-kmp is a pure Kotlin Multiplatform client for the Talos API (apid, gRPC over HTTP/2 with mutual TLS), under the
Apache License 2.0. This file says how to build and test it, how to send a change, and which rules the code follows. The
[README](README.md) says what the library does, [docs/ROADMAP.md](docs/ROADMAP.md) what is planned and what is not.

Never put a talosconfig, a key or a log with your own addresses into an issue, a pull request or a test. Report a
vulnerability privately, see [SECURITY.md](SECURITY.md).

## Sending a change

1. For anything larger than a small fix, open an issue first. Some things are left out on purpose (see "Writes and trust"
   and the roadmap), and it is better to know before the work is done.
2. Fork the repository and make a branch from `main`. One subject per pull request.
3. Write the test first. A bug fix starts with a test that fails without it.
4. Run `./gradlew build detektCheck`. It must pass; CI runs the same.
5. A change of the public API needs more, see "The public API". A change that a user of the library notices gets a line in
   `docs/releases/unreleased.md`, and the README and the KDoc say the same as the code.
6. Keep commits small and coherent, with a plain message in the imperative ("Refuse a connect timeout that is not below
   the call timeout") and the reason in its body when the change does not show it.
7. Open the pull request against `main` and say what you ran, and what you did not.

What you send is under the Apache License 2.0 like the rest, as section 5 of the [license](LICENSE) says. The
[code of conduct](CODE_OF_CONDUCT.md) holds for everybody here.

## Building and testing

You need Linux on x86-64, JDK 27 and `python3`. `mise.toml` names the JDK and the tools CI uses: with
[mise](https://mise.jdx.dev), `mise trust && mise install` gets them, and `mise exec -- prek install` lets the checks of
`.pre-commit-config.yaml` (whitespace, secrets, ktlint, the workflows, fleetlint) run on each commit, in a few seconds. The
Gradle wrapper fetches the rest, the Kotlin/Native compiler for the iOS targets included. Other systems are not set up: the
sums of the dependency verification have the Linux compiler only.

```
./gradlew build                      # JVM tests, iOS klib compilation, checkKotlinAbi, ktlintCheck and the checks below
./gradlew :talos-kmp-client:jvmTest  # the tests of the client alone
./gradlew ktlintFormat               # fixes what ktlint can fix
./gradlew detektCheck                # looks for faults, with the rules of config/detekt.yml; not part of build
./gradlew koverHtmlReport            # which lines the tests run, per module in build/reports/kover/; koverVerify holds the bounds
./gradlew updateKotlinAbi            # after a deliberate change of the public API, see "The public API"
./gradlew :consumer-check:test       # compiles a write without talos-kmp-writes and without the opt-in: both must fail;
                                     # the README's Kotlin examples and PublicApi.kt, which must compile
./gradlew checkApiBaseline           # the API still has what the release in compatibility/api-baseline/ has
./gradlew checkCompatibilityDoc      # docs/COMPATIBILITY.md shows compatibility/versions.json
./gradlew checkCompatibilityMatrix testCompatibilityScripts   # the generated matrix, and the scripts' own tests
./gradlew writeSbom checkLicenses checkUnusedDependencies     # what the modules bring to their users, see "Dependencies"
```

`build` runs all of these but detekt, the two that write files and the report for reading. Once the dependencies are there, no
test of `build` needs the internet, a cluster or a key of yours.

The client is tested against `FakeApid` (`talos-kmp-client/src/apidTestSupport`, shared with the tests of
`talos-kmp-testing`, not published): a real HTTP/2 TLS server with an Ed25519 CA, as Talos up to 1.14 makes it, or an ECDSA
P-384 one, as 1.15 does (`TestPki(p384 = true)`). `TestPki` makes every key and certificate when the test runs. No key is
ever committed, not even one for a test.

Addresses in tests and examples come from the documentation ranges (`192.0.2.0/24`, `example.org`), or from
`192.168.10.0/24` where a private address is what is tested. Never use those of a real network.

### Live tests

Two tests run against a real Talos. `build` and CI skip them, because the variable that turns each on is not set.

```
# Every call against every node of a cluster. Use a throwaway cluster in docker, see docs/COMPATIBILITY.md
TALOS_KMP_IT_TALOSCONFIG=/path/to/talosconfig ./gradlew --no-build-cache :talos-kmp-client:jvmTest --rerun --tests '*LiveTalosTest*'

# A real reboot and shutdown of one throwaway virtual machine that the script makes in QEMU
python3 compatibility/talos_vm.py create DIR
TALOS_KMP_IT_VM=DIR ./gradlew --no-build-cache :talos-kmp-client:jvmTest --rerun --tests '*LiveVmWriteTest'
python3 compatibility/talos_vm.py destroy DIR
```

A live test gets a writer from `LiveWriters` alone, behind a guard: `LiveWriteGuard` lets writes through only where every
node runs in docker, where Talos refuses them; `VmWriteGuard` only to the one virtual machine made for the run.
With `--worker` the script makes a second machine, a worker, for the live tests of an app; the guard here refuses such a
pair.
`LiveWriteSourceTest` lists the test sources that may name a client, a talosconfig or a writer: a new one joins a list
there, with a reason. Never loosen a guard to make a test pass.

### Dependencies

Every dependency is checked against the sums in `gradle/verification-metadata.xml`. After a change of a version in
`gradle/libs.versions.toml`, of a plugin or of Kotlin, write the sums again on Linux with empty caches, and review the
diff before you commit it. A warm Gradle home skips some files that a fresh CI runner downloads and verifies, and a task that
is up to date reads none: hence `clean`.

```
tmp=$(mktemp -d)
GRADLE_USER_HOME=$tmp/gradle KONAN_DATA_DIR=$tmp/konan ./gradlew --no-daemon \
  --write-verification-metadata sha256 help clean build detektCheck compileTestKotlinIosSimulatorArm64 compileTestKotlinIosArm64
rm -rf "$tmp"
```

The publication needs sums of its own: those of the plugin that uploads to Maven Central and of what it brings, and of the POMs
that `publication/consumer` reads and no other build does. Rehearse it as "The upload to Maven Central" shows, with an empty
Gradle home too and with `--write-verification-metadata sha256` on each of the three commands. Of the third run take over what it
adds to the copy in `build/publication/consumer/gradle/`, except the trust in our own group.

Take nothing over that no build needs: while it writes sums, Gradle also fetches what Kotlin's plugin has for publishing
tasks we do not use, such as Bouncy Castle 1.84, which has known vulnerabilities. Run the rehearsal once more with an empty
Gradle home and without writing sums: what then fails the verification is needed, the rest goes.

The command adds entries and keeps the old ones. To drop entries that are no longer used, empty `<components>` first (keep
`<configuration>`), then run it. When a build fails the verification, Gradle writes what it found to
`build/reports/dependency-verification/`. Never add an entry without knowing why the file changed.

Renovate proposes updates (`renovate.json`): a version that is a week old, a security fix at once, and nothing is merged by
itself. It may not write the sums; then its pull request fails until you have written them as above.

`gradle/shipped-dependencies.gradle.kts` reads what the published modules bring to their users. A library under a licence that
is not in its list fails the build, and so does one that the code does not use, or a jar that is added as a file. `writeSbom`
lists them in `<module>/build/sbom/`, in the versions Gradle resolves: with Maven a user may get the older `kotlin-stdlib` that a
POM names. The workflow "Vulnerabilities" looks them up, and what the build itself uses, on pull requests and each
week. The same by hand:

```
./gradlew writeSbom
mise exec -- osv-scanner scan source --offline-vulnerabilities --download-offline-databases --no-resolve \
  --lockfile talos-kmp-client/build/sbom/talos-kmp-client.cdx.json
```

A finding in what the library brings is fixed or decided before the next release. One in the build's own tools may be accepted for a
time in `gradle/osv-scanner.toml`, with a reason and a date.

After an update of OkHttp look at the names of its threads again, see "Network and TLS".

### Compatibility runs

`.github/workflows/compatibility.yml` runs `LiveTalosTest` against a docker cluster of each supported Talos minor: weekly,
on pushes to `main` that change the library, and by hand. Not on pull requests.

- `compatibility/versions.json` is the single source of the minors, of the `talosctl` of each release with its SHA-256 and
  of the digests of the Talos images (the Kubernetes component images inside the nodes come by tag).
  `checkCompatibilityDoc` fails when `docs/COMPATIBILITY.md` shows something else.
- The file also names `closed` minors (they left the window and stay a column of the matrix) and a `preview` (a minor with
  prereleases only: the workflow does not run it, and it is never "tested").
- The matrix in `docs/COMPATIBILITY.md` is generated from the result files in `docs/compatibility/<version>/`. After a
  release's results are committed, `python3 compatibility/matrix.py` rewrites it. Never edit the table or a result file by
  hand.
- Results of commits after the last release go to `docs/compatibility/next/`, one file per run; a release removes them.
- The steps to move the window to a new Talos minor are in `docs/COMPATIBILITY.md`, "Moving the window".

### Workflows

Actions are pinned by commit, with the version in a comment, the same pins in every workflow. A job gets `contents: read`
and no secret; only CodeQL may write its results. The exception is the job of `release.yml`, which reads the secrets of the
environment `release` to upload to Maven Central, see "Releasing". `actionlint` and `zizmor` check them, in the hook and in CI.

## Modules

The README lists the [modules](README.md#modules) and what is in each; [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) shows how
they fit together, and [docs/decisions/](docs/decisions/) says why. What a change has to respect:

- `talos-kmp-config`, `-writes`, `-client` and `-testing` are in explicit API mode. Every public declaration is deliberate
  and documented.
- `talos-kmp-protocol` is generated and has no explicit API mode, but its ABI is checked too. It is published because the
  client needs it, and it is outside the promise of 1.x.
- Protocol types come only from Wire's code generation of the vendored protos. For a new call add a root in
  `talos-kmp-protocol/build.gradle.kts`; never write a Talos message by hand. The COSI `State` subset is the one exception,
  because its upstream has no license: it is written against the field numbers of `cosi-project/runtime`.
- `talos-kmp-writes` depends on the standard library alone, and stays an `implementation` dependency of the client.
- `consumer-check` is not published. It proves with the compiler what a user of the library can and cannot do.
- iOS is compiled and not published in 1.0: no iOS artifact in any publication. The root build adds the iOS targets to every
  module, and leaves them out with `-Ptaloskmp.publication`, which only a publication sets.

## The public API

The rules a user can rely on are in the README, ["What 1.x will keep"](README.md#what-1x-will-keep). For a change they mean:

- Run `./gradlew updateKotlinAbi` and commit the dumps in `<module>/api/`. For the client update `api/public-api.txt` too:
  it classifies every public entry, and `ClientWritesApiTest` ties it to the dumps and writes what it expects to
  `build/public-api/`.
- `consumer-check`'s `PublicApi.kt` uses every public declaration with named arguments, and `PositionalCallsTest` calls by
  position what has neighbouring parameters of one type. Add new declarations there; `PublicApiTest` finds one that either
  misses. A line of them is never changed or removed. The opt-in to the writes stands on a class or a function
  there, never on the file.
- `checkApiBaseline` holds the dumps of the four modules the promise covers to those of the last releases, in
  `compatibility/api-baseline/<version>/`; `updateKotlinAbi` does not touch them. The header of
  `compatibility/api_baseline.py` says which change is a break under each rule. The iOS dumps are held too, as evidence for
  the common code and with no promise for iOS: only they show the result of a suspend function, type arguments, nullability
  and which parameter has a default. For what only the JVM has (`TalosClients`, `TalosIdentity`) nothing shows those but
  `PublicApi.kt`, and no dump shows the value of a default or a constant, or the name of a parameter.
- The baseline of a release is what it ships, and none is written again: a break needs a new major version. An x.y.0 without a
  baseline may still grow, and the baseline is the last step before the full build of the tag; with it the dumps have to equal
  it, in a patch too. So after a release the first growth sets the next minor version in `build.gradle.kts`.
- The main code compiles against the class library of Java 17 (`-Xjdk-release`, in the root `build.gradle.kts`), because the
  README promises Java 17 and Android API level 30. Nothing here runs on either: an app that uses the library does.
- The published modules are compiled for Kotlin 2.3 (language, API and standard library), by the build's newer compiler.
  `compileWithOlderKotlin` in `consumer-check` compiles `PublicApi.kt` with Kotlin 2.2.10. Kotlin 2.5 gives no warning about
  2.3, the oldest level it does not call deprecated. Nobody has announced when 2.3 goes; if Kotlin goes on as it did, 2.6
  warns about it and 2.7 drops it. Then raise the level, in a minor release and with a note.
- A new opt-in marker that means "experimental" goes into `MARKERS` of the script, and what it marks into
  `compatibility/api-baseline/experimental.txt`, before a baseline is taken: that leaves it out.
- Every change that breaks a caller gets a row in the migration table of `docs/releases/unreleased.md`.
- No public data class: a model is a plain class with `equals`, `hashCode` and `toString`. A new property goes last, with a
  default, and into all three (`PublicModelsTest`).
- A setting is a property of `TalosClientConfig`, never a parameter of `create`. What holds between two settings is checked
  in `complete()`, once the block has run.
- `TalosClient`, `TalosWriterProvider` and `TalosWriter` are implemented here only (`TalosClientImplementation`,
  `TalosWriterImplementation`). A new member of `TalosClient` goes into `FakeTalosClient` too, where it throws.
- The direct kinds of `TalosException` are fixed (`ClientClosedTest`). A new failure is a subtype of one of them.
- No public `const val` for a value that may change: callers compile it in.
- `GrpcTalosClient` and `TalosTransport` are internal and stay so. `TalosClients` is the only way to a client, and no type of
  Wire or OkHttp is in the API.

## Writes and trust

A write changes a machine, and trust decides which machine answers. A change to either needs an issue and a decision
before the code, a test for every rule it touches, and a description in the pull request of what can now be sent, to
whom, and what happens when it fails. Expect a slower review than for anything else.

What there is:

- The writes are reboot and shutdown. Reset, machine configuration and etcd operations are out. `upgrade` comes after 1.0,
  the way Talos 1.18 wants it; `docs/ROADMAP.md` names the last commit with the old one.
- A write gets its own method on `TalosWriter` in `talos-kmp-writes`, never a generic "call anything", and is reached only
  through `client.writer(check)`. `TalosClient` is read-only: nothing else in the client's public API writes. `writer` has
  no default check.

The fence around them:

- **At compile time.** A JVM or Android module that does not declare `talos-kmp-writes` cannot name the writer;
  `consumer-check` proves it. Kotlin/Native and shared metadata compilations see the artifact transitively through the
  client's `commonMain` `implementation` dependency, so there the opt-in is the fence. Say so wherever the fence is
  described.
- **In the ABI.** `ReadEntriesTest` calls every entry that `api/public-api.txt` lists as READ, overloads included, against
  `READ_PATHS`, the allow-list of apid's read methods. A new read method goes into `READ_PATHS`, which the test holds to
  what the reads use. An entry that returns a writer is classified GATED and is named `writer`: users of the library look
  for writes in their bytecode by that name.
- **In the source** (`ClientWritesApiTest`). In the main code only `GrpcTalosClient.newWriter` opts in to `TalosWriteApi`.
  Its inner class `Writer` carries the marker, so building one anywhere else does not compile without an opt-in, and
  nothing suppresses an opt-in error. The write methods, their messages, their paths and the write gate appear only in the
  `Writer`, in `write`, in the two method declarations and in the gate's own declarations. `GrpcMethod` in any form,
  `newCall`, `newStreamingCall` and `newWebSocket` stay at the sites the test lists. No `typealias` of a Wire type. Nothing
  calls `runBlocking`.
- **At run time** (`PathGuardTest`), because text rules miss what is built at run time. The transports of `TalosClients`
  refuse every path but `READ_PATHS`, any query or fragment, and the two writes without the write gate that only `write`
  attaches. A refusal is a `TalosFenceRefusedException` (an `IllegalStateException`, not a `TalosException`): a fault of the
  library, with nothing sent, never moved on to another endpoint and never retried.

How a write behaves:

- The `SendCheck` is asked right before every endpoint attempt. A refusal, or a check that throws an `Exception`, is
  `TalosException.NotSent`, with nothing sent and no further endpoint tried. An `Error` from it is not caught.
- A check may be asked more than once per attempt and from any thread, so it is idempotent, free of side effects and
  thread-safe. `TalosWriterContract` in `talos-kmp-testing` holds the client's writer and the one of `FakeTalosClient` to the
  same cases: a rule of the writer gets its case there.
- Every write runs on `TalosTransport.streams`, which must never queue a call: a write must not wait behind reads after its
  check said yes.
- A write is sent at most once. It moves on to another endpoint only when its request did not leave, and nothing retries
  it. An outcome the client cannot know is `TalosException.UnknownOutcome`, never a success or a failure.
- A closed client is `ClientClosed` before an attempt, and for a write under way `UnknownOutcome` with a `ClientClosed` as its
  cause.

Trust:

- `OutgoingWrite.trust` comes from the TLS setup `TalosClients` builds (`TalosTls.trust`), never from the caller: the
  SHA-256 of the DER of each certificate of the CA PEM, in order. Apps compare these values with stored ones, so neither
  what is hashed nor the names (`ConnectionTrust`, `TrustKind`, `kind`, `caCertificatesSha256`) change.
- No client of `TalosClients` reports `TrustKind.UNKNOWN`; `FakeTalosClient` does when told to. A new kind goes last, because
  compiled `when`s depend on the ordinals.
- Trust only the CA of the talosconfig's context. Never add a path that trusts everything or skips the host name.

## Network and TLS

- Every call targets one node by the `node` metadata. No `nodes` fan-out: it hides which node failed.
- Failover only on an unreachable endpoint. A gRPC status is the answer, and so is a complete message that the client
  cannot decode or does not take (`Answers.kt`): `Protocol`, for a write `UnknownOutcome`. A message has 32 MiB at most, and
  none is unpacked. An answer that breaks off, has no `grpc-status` or is an HTTP error is a broken connection, and what a proxy
  says to CONNECT is no answer of the endpoint.
- A client has 64 places for reads, for all its endpoints together. A read can wait for one, and the wait is part of its
  `callTimeout`.
- No internal class of another library (`ClientWritesApiTest`): an app may bring another version of it.
- Whatever `close` refuses or cuts short is `TalosException.ClientClosed`: check `closed` before a failure is reported as the
  network's.
- Log streams are read at the node's pace into a bounded buffer that drops its oldest lines: a collector must never stall
  an HTTP/2 stream, whose flow-control window is the connection's. No reconnecting in the library, and no deadline on a
  followed stream.
- HTTP/2 keepalive pings never more often than every five minutes (they are six apart): apid resets a connection that
  pings a quiet stream more often.
- TLS is Bouncy Castle's JSSE on every JVM. Bouncy Castle parses the certificates; private keys stay with their provider.
- The host name check is OkHttp's own (`TalosTls.HOSTNAME_VERIFIER`). It throws for a name the certificate lacks, so that the
  client reports `TalosException.ServerNameMismatch` by type, with the certificate's names. It is a mismatch only before the
  request was written, and only when no other TLS or certificate failure is in the same attempt (`TalosTls.hostNotNamed`): a
  trust failure is never hidden behind it. `HostnameCheckTest` holds DNS names, wildcards and addresses to OkHttp's rules.
- When no endpoint answers, `TlsVersionUnsupported` is reported first, then `ServerNameMismatch`, then the last failure.
- Clients follow the system proxy, HTTP or SOCKS (OkHttp's default `ProxySelector`), deliberately, as `talosctl` follows
  `HTTPS_PROXY`; `SystemProxyTest` holds it. Say so wherever the library's use of the network is described.
- `TalosEndpoint.parse` follows `talosctl`: a URL without a port, `https://host`, is dialled at 443, every other form as
  written or at 50000. `writtenAsUrl` tells a URL endpoint, and is not part of `equals`.
- talos-kmp signs in with a client certificate alone. Omni (SideroV1, web PKI) comes after 1.0 or never.

## Secrets

- No key material in `toString`, exception messages or logs. The parser errors of a talosconfig never quote the input.
- Of a context's `auth` only the keys are kept (`TalosContext.signIn`). The SideroV1 identity and a basic user name or
  password are never kept or shown.
- No thread keeps an endpoint's host in its name (`ThreadNames`, `ThreadNamesTest`). An OkHttp thread that runs none of our
  code cannot be renamed, and the README says which one that is.

## Releasing

The maintainer makes every release by hand. A release is a signed tag, its notes and a GitHub release with them. From 1.0.0
on the JVM artifacts also go to Maven Central. 1.0.0 went there by hand, with the `publication/bundle.py` of its tag, and is
there since 21 December 2026. From 1.0.1 on the tag starts the workflow `release.yml`, which uploads them, and the maintainer
publishes them in the portal.

### The tag

1. Set the version in `build.gradle.kts`.
2. Run the live test on each supported Talos minor and commit the results, see `docs/COMPATIBILITY.md`, "The matrix is
   generated". Finish the notes, and what `SECURITY.md`, the roadmap and the README say of the version. In the README that is
   "Status" and the three coordinates a reader copies: `grep -n 'io.github.johnnycube:talos-kmp-' README.md`.
3. For an x.y.0 from 1.0.0 on take the baseline, as the last change: `python3 compatibility/api_baseline.py take 1.0.0`.
   Run `./gradlew build detektCheck` and commit. Push, and wait until CI and the workflow "Compatibility" are green on that
   commit. CI rehearses the publication: what does not pass there can no longer be changed under the tag. "Compatibility"
   starts by itself only when the push changes the library, its build or the test setup; otherwise start it by hand.
4. Make the signed tag, look at its signature, and push it. The push starts the upload, see below.

   ```
   git tag -s v1.0.1 -m "talos-kmp 1.0.1"
   git tag -v v1.0.1
   git push origin v1.0.1
   ```

5. Publish the notes: `gh release create v1.0.1 --title "talos-kmp 1.0.1" --verify-tag --notes-file docs/releases/v1.0.1.md`.

A tag never moves. A mistake is corrected by the next version.

What the tag says of Maven Central must be true before the upload and after it, as the upload changes nothing in the tag.

### The upload to Maven Central

The Gradle plugin `com.vanniktech.maven.publish` makes the publications and uploads them to the
[Central Portal](https://central.sonatype.com) ([decision 0008](docs/decisions/0008-maven-central-by-workflow.md)). Central's
rules are [here](https://central.sonatype.org/publish/requirements/). Its setup is in `build.gradle.kts` and
`publication/publication.gradle.kts`, and only a build with `-Ptaloskmp.publication` has it.

`.github/workflows/release.yml` runs when a tag `v*` is pushed. Its job runs in the GitHub environment `release` and waits
until the maintainer approves it. Then it

1. checks the tag: a release tag, the one the run started from, signed with a key of `.github/allowed_signers`, on a commit
   of `main`, with the version of the build. The baseline of each earlier release has to be what its tag has, and
   `api_baseline.py check --release` has to pass;
2. runs `./gradlew build detektCheck`, as CI does;
3. rehearses the publication, as below, with a key made for the run;
4. uploads it with `./gradlew -Ptaloskmp.publication publishToMavenCentral`, the only step that sees the release key and the
   token. Nothing is published yet: the deployment waits, validated, in the portal.

The gates are the ruleset "release tags", which lets only the maintainer create, move or delete a tag `v*`, and the approval
of the environment. `.github/allowed_signers` comes from the tag itself, so its check finds a mistake, not an attacker.

The rehearsal makes the publication into `build/publication/` and uploads nothing. CI runs it on every commit, signed with a
key it makes for the run. The same by hand:

```
export GNUPGHOME=$(mktemp -d)
gpg --batch --passphrase '' --quick-generate-key 'talos-kmp rehearsal <rehearsal@example.org>' rsa3072 sign 1d
export ORG_GRADLE_PROJECT_signingInMemoryKey="$(gpg --armor --export-secret-keys rehearsal@example.org)"
./gradlew -Ptaloskmp.publication checkPublication rehearsalConsumer
./gradlew -Ptaloskmp.publication -Ptaloskmp.next publishAllPublicationsToRehearsalRepository
./gradlew -p build/publication/consumer check
```

`checkPublication` checks the list of the artifacts, their checksums, that each has a signature, the POMs, the constraints in
the Gradle metadata, the SBOM beside each JVM artifact, the licences in the jars, and that nothing names iOS. Before that,
`checkPublicationFindsFaults` plants faults in a copy and fails unless the check finds each. Whether the signatures are good,
CI checks with `gpg --verify`, and the portal when it validates an upload. The second command makes the
same files as the next minor version. Then `publication/consumer`, a build of its own, takes the artifacts by their coordinates,
with Gradle's metadata and with the POMs alone, compiles `PublicApi.kt`, makes a call, and asks for each artifact at that
higher version, which has to raise all of them.

A single missing constraint does not fail that last check, because the others still raise the module by another way. What finds it
is `checkPublication`, which wants every constraint in each library variant of the metadata.

Every artifact has the others as constraints (`publication.gradle.kts`). There is no BOM: Gradle needs none with the
constraints, and for Maven, which ignores the constraints of a dependency, one version property does the same as importing one.

**Once, before the first upload:**

1. Sign in to the portal with the GitHub account `johnnycube`. That verifies the namespace `io.github.johnnycube`; without
   it nothing can be uploaded.
2. Make a GnuPG key for the releases: RSA, and the primary key itself signs, because Central ignores a subkey
   (`gpg --quick-generate-key "NAME <ADDRESS>" rsa4096 sign 2y`). Name and address are public from then on.
3. Keep a backup of the secret key, its passphrase and the revocation certificate away from the machine, and try to restore
   it. A lost key can be replaced by a new one; one that somebody else has must be revoked.
4. Send the public key to a key server Central reads: `gpg --keyserver keyserver.ubuntu.com --send-keys FINGERPRINT`.
   Before the key expires, extend it and send it again, and replace the secret `SIGNING_KEY` below.
5. Make a user token in the portal: View Account, Generate User Token. Its user name and password are not those you sign in
   with. Generate a new one when it expires or may be known.
6. In the repository on GitHub, Settings, Rules, a ruleset "release tags" for tags `v*`: only the admin may create, update or
   delete them. Settings, Environments: the environment `release`, with yourself as required reviewer and the tag rule `v*`
   as its only deployment ref. Add four environment secrets, and none to the repository:

   | Secret | Value |
   | --- | --- |
   | `MAVEN_CENTRAL_USERNAME` | the user name of the token |
   | `MAVEN_CENTRAL_PASSWORD` | the password of the token |
   | `SIGNING_KEY` | the secret key, as `gpg --armor --export-secret-keys FINGERPRINT` writes it, all of it |
   | `SIGNING_KEY_PASSWORD` | its passphrase |

**At each upload:**

1. Push the tag. In the run of "Release" approve the job (Review deployments) and wait until it is green.
2. Open Deployments in the portal. When the deployment is validated, look at the list of the artifacts once more and publish
   it, or drop it.
3. When Central serves the version, build a project outside this repository against it: Gradle builds name
   `io.github.johnnycube:talos-kmp-client`, Maven builds `talos-kmp-client-jvm`. Then say on `main`, in the README and the roadmap,
   which version is there, and add a line to the notes of the GitHub release.

When the job fails before the upload, nothing is in the portal. If the cause was not in the tag, such as a network failure, run
it again: in Actions, "Release", Run workflow, with "Use workflow from" the tag `v1.0.1` and the same tag as input. The
environment takes no branch, and the job refuses an input that is not the tag it runs from. If the cause is in the tag, the
next version corrects it. A deployment that was uploaded twice: drop one.

**What cannot be undone:** a version on Central can never be changed, replaced or deleted. Until "Publish" is pressed an upload
can be dropped.

## Style

- ktlint checks the layout of the code, with the rules in `.editorconfig`: lines of at most 140 characters, trailing commas allowed.
- Answers are decoded, sorted and converted on `Dispatchers.Default` (`GrpcTalosClient.offCaller`), never on the caller's
  dispatcher (`CallerThreadTest`).
- Never swallow a `CancellationException`; `TalosException` refuses one as its cause.
- Comments and documents are plain, short English. They say why, and name the test that holds a rule. They name no issue or
  task of another project: give the reason instead.
- A document says what is true today. What was not tried is called not tried.
