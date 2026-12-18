<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# talos-kmp, unreleased

What the reviews before 1.0 found. One break in the API, and some calls behave otherwise.

## What you have to do

| Before | Now |
| --- | --- |
| `TlsVersionUnsupported(message, cause)` | `TlsVersionUnsupported(endpoint, message, cause)`. Only who builds one, in a test, changes something: name the endpoint. Who catches one can now read `endpoint` instead of taking it from the text |
| `TalosEndpoint` took every host without white space and `/?#@` | Only letters, digits, `.`, `-` and `_` of ASCII, or an IPv6 address without a zone; anything else is an `IllegalArgumentException`. In `TalosEndpoint.parse` a port is ASCII digits after a colon: `[::1]443`, read as port 443 before, and `host:+443` are refused. A check of your own for what a user types has to refuse the same. Give a name of another script in its `xn--` form |
| A complete message that cannot be decoded, and an answer with no message or more than one, was `Unavailable`, after every endpoint was asked, or nothing but a timeout | `TalosException.Protocol` at once; for a write `UnknownOutcome` with a `Protocol` as its cause. Unchanged: an answer that breaks off, has no `grpc-status` or is an HTTP error such as 503 counts as a broken connection, so a read asks the next endpoint and is `Unavailable` when none answers, and a write is `UnknownOutcome` |
| A CA, a certificate or a key that is no PEM failed with an exception of Bouncy Castle | `IllegalArgumentException`, as for one that is missing |
| `OutgoingWrite` was equal only to itself | Equal by its content |
| `NetworkLink.speedMegabits` was 4294967295 for a speed the driver does not know | null, as for a driver that reports none |

If you shrink an Android app with R8, compare your rules with the block in the README's "Android".

## Changes

- **A bound for what a node may send.** A message of more than 32 MiB is refused before it is read; that is Talos's own limit,
  and `talosctl`'s. The client asks for no compressed answer and refuses one. The 32 MiB of a list are now counted as the node
  sent them, and hold for `clusterMembers` too.
- **64 reads at a time in a client**, not five per endpoint: a few nodes that do not answer no longer let the calls for the
  others run out of time in a queue. A call that waits for a place still uses up its `callTimeout`.
- **An endpoint that answered with an error is remembered** like one that answered with a result, so the next call no longer
  starts with an endpoint that is down.
- A talosconfig nested more than 32 levels deep is a `TalosconfigException`, not a stack overflow.
- **One version for all artifacts.** Each artifact has constraints on the others, so a Gradle build that raises one raises
  all. Maven builds have to name each at the same version (rule 9 of the README).
- The README names the levels it needs, Java 17 and Android API level 30, and how they may rise; the build now compiles
  against the class library of Java 17. It has a "Getting started" and the rules for R8 to copy.
- The client uses no internal class of OkHttp any more.
- `publication/bundle.py` takes the artifacts it made into a project outside the build, by Gradle's metadata and by the POMs
  alone, compiles against them and makes a call.
- The documentation says what `Unavailable` covers, when a node name is refused, that every enum may get a constant, and what
  `Talosconfig.context()` does in a file with one context and no current one.
