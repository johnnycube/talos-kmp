# Vendored protocol definitions

The Talos files are copied unchanged, so the generated code matches what the servers speak. Wire generates only the
types the roots in `../../../build.gradle.kts` reach.

| Path | Source | Version |
| --- | --- | --- |
| `machine/`, `common/`, `resource/definitions/{runtime,cluster,enums}/` | `siderolabs/talos`, `api/` | `v1.14.7` |
| `google/rpc/status.proto` | `siderolabs/talos`, `api/vendor/` | `v1.14.7` |
| `cosi/resource/state.proto` | written here: the `Get` and `List` subset of the COSI `State` service, wire compatible with `cosi-project/runtime` | `v1.16.3` |

Licenses: the Talos files are MPL-2.0 (Copyright Sidero Labs), `google/rpc/status.proto` is Apache-2.0
(Copyright Google). The COSI specification repository has no license, so its files are not copied.

To update: copy the same files from the new tag, run `./gradlew build`, and review the change of
`talos-kmp-api/api/` (the generated public API).
