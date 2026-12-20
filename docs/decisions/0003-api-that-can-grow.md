# 0003: An API that can grow

Date: 15 December 2026 (0.5.0). Status: accepted.

## Question

From 1.0 on a break needs a new major version. Talos adds fields often. What has to be given up before 1.0 so that the library can
follow?

## Decision

- No public data class: `copy` and `componentN` make every new property a break.
- Only this library implements `TalosClient`, `TalosWriter` and `TalosWriterProvider`. Tests have `FakeTalosClient`.
- Settings are properties of a block, not parameters. Enums may get constants. The direct kinds of `TalosException` are fixed, and a
  new failure is a subtype of one.

The nine rules a user can rely on are in the README, "What 1.x will keep".

## What follows

- `checkKotlinAbi` ties the dumps to the code, and `checkApiBaseline` holds them to those of the last releases.
- Models have `equals`, `hashCode` and `toString` written by hand, and `PublicModelsTest` for them.
