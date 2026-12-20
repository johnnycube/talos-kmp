<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# talos-kmp, unreleased

## Changed

- `TalosEndpoint` refuses more texts that no host can be, in its constructor and in `parse`, with an `IllegalArgumentException` as
  before: a name with an empty label (`a..b`, `.a`), with a label over 63 characters or with more than 253 in all, and a text with
  a `:` that is no IPv6 address (`::::`, `1:2:3`, `::10.0.0.256`). Until now they failed only in `TalosClients.create`, or
  not before the first call, and `1:2:3:4:5:6:7::1` with an `ArrayIndexOutOfBoundsException` out of OkHttp. One dot at the
  end of a name (`cp-1.example.org.`) stays valid.
- It also refuses a name of numbers alone that is no IPv4 address of four decimal numbers: `10.1`, `010.0.0.1`, `2130706433` and
  `0x7f.1`, which the system's resolver can read as another address than is written, and `10.0.0.256`. `talosctl` reaches nothing
  under the decimal ones either.
- And a name with an `xn--` label that does not decode (`xn--c.lab`), or that stands for another text than it shows: OkHttp decodes such
  a label and encodes it again, so `xn--127-.0.0.1` was dialled as 127.0.0.1 and `xn--evil-.example` as evil.example, while a write's
  check was told the name as written. The `xn--` form of a real name (`xn--bcher-kva.example`) stays valid.

## Compatibility

- The live tests of 1.13 run on Talos v1.13.14, before on v1.13.13. 1.12 and 1.14 stay at v1.12.12 and v1.14.8, the newest of each. All 21
  tests passed on it with `os:reader`, `os:operator` and `os:admin`, on the development machine.

## Migration

| Was | Now |
| --- | --- |
| `TalosEndpoint("10.1")`, dialled at 10.0.0.1 | `IllegalArgumentException`. Write the address in full, `10.0.0.1` |
| `TalosEndpoint("xn--evil-.example")`, dialled as evil.example | `IllegalArgumentException`. Write the name itself |
| `TalosEndpoint("a..b")`, `TalosEndpoint("::::")`, which failed later | `IllegalArgumentException` at once. An app that stored such an address has to catch it when it reads it again |
