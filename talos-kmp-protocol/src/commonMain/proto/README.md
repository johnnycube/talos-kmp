# Vendored protocol definitions

The Talos files are copied unchanged, so the generated code matches what the servers speak. Wire generates only the
types the roots in `../../../build.gradle.kts` reach.

| Path | Source | Version |
| --- | --- | --- |
| `machine/`, `common/`, `resource/definitions/{runtime,cluster,enums,block,network}/` | `siderolabs/talos`, `api/` | `v1.14.7` |
| `google/rpc/status.proto`, `google/api/expr/v1alpha1/{checked,syntax}.proto` | `siderolabs/talos`, `api/vendor/` | `v1.14.7` |
| `cosi/resource/state.proto` | written here: the `Get` and `List` subset of the COSI `State` service, wire compatible with `cosi-project/runtime` | `v1.16.3` |

Licenses: the Talos files are MPL-2.0 (Copyright Sidero Labs), the files under `google/` are Apache-2.0 (Copyright
Google). The COSI specification repository has no license, so its files are not copied.

`block.proto` imports the two `google/api/expr` files (CEL expressions of volume selectors); they are there so the
file compiles, and no type of theirs is generated.

The resource specs are vendored at the newest Talos minor and read from every supported one. Protobuf keeps that
working as long as Talos only adds fields and enum values, which it did between 1.12 and 1.14 for the specs the client
decodes: `DiskSpec.firmware_version` is new in 1.14, the filesystem types `virtiofs` (1.13) and `btrfs` (1.14) are
new; every other field the client reads has the same number and type in v1.12.12, v1.13.13, v1.14.7 and v1.15.0-rc.0.
1.15 also adds the filesystem types `nfs` (8) and `tmpfs` (9): the client names them itself (`ResourceSpecs.kt`) until
the files here are updated.

To update: copy the same files from the new tag, run `./gradlew build`, and review the change of
`talos-kmp-protocol/api/` (the generated public API).
