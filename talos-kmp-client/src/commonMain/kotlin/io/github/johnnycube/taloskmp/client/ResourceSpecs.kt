package io.github.johnnycube.taloskmp.client

import com.squareup.wire.FieldEncoding
import com.squareup.wire.Message
import com.squareup.wire.ProtoReader
import cosi.resource.Resource
import dev.talos.api.resource.definitions.block.DiskSpec
import dev.talos.api.resource.definitions.enums.BlockEncryptionProviderType
import dev.talos.api.resource.definitions.enums.NethelpersFamily
import dev.talos.api.resource.definitions.enums.NethelpersOperationalState
import dev.talos.api.resource.definitions.enums.NethelpersScope
import dev.talos.api.resource.definitions.network.AddressStatusSpec
import dev.talos.api.resource.definitions.network.LinkStatusSpec
import okio.Buffer
import okio.ByteString
import dev.talos.api.resource.definitions.block.MountStatusSpec as BlockMountStatusSpec

// The specs of the typed resources, decoded into the models of Resources.kt. Fields that only some Talos minors send
// are null when the node did not send them; an enum value newer than the vendored protocol files is kept where the
// model can say it (a number) and UNKNOWN where it cannot.

internal fun toDisk(id: String, spec: DiskSpec) = Disk(
    id = id,
    devPath = spec.dev_path,
    sizeBytes = spec.size,
    model = spec.model,
    serial = spec.serial,
    wwid = spec.wwid,
    transport = spec.transport,
    readOnly = spec.readonly,
    rotational = spec.rotational,
    cdrom = spec.cdrom,
    firmwareVersion = spec.firmware_version.ifEmpty { null },
)

/** What ethtool says for a speed it does not know, a 32-bit -1, and Talos sends without the sign. */
private const val UNKNOWN_SPEED = 0xFFFFFFFFL

internal fun toNetworkLink(id: String, spec: LinkStatusSpec) = NetworkLink(
    id = id,
    index = spec.index,
    alias = spec.alias,
    hardwareType = spec.unknownVarint(LINK_TYPE_TAG)?.toInt() ?: spec.type.value,
    kind = spec.kind,
    hardwareAddress = macText(spec.hardware_addr),
    mtu = spec.mtu,
    operationalState = if (spec.unknownVarint(LINK_OPERATIONAL_STATE_TAG) !=
        null
    ) {
        LinkOperationalState.UNKNOWN
    } else {
        when (spec.operational_state) {
            NethelpersOperationalState.OPER_STATE_UP -> LinkOperationalState.UP
            NethelpersOperationalState.OPER_STATE_DOWN -> LinkOperationalState.DOWN
            NethelpersOperationalState.OPER_STATE_LOWER_LAYER_DOWN -> LinkOperationalState.LOWER_LAYER_DOWN
            NethelpersOperationalState.OPER_STATE_DORMANT -> LinkOperationalState.DORMANT
            NethelpersOperationalState.OPER_STATE_TESTING -> LinkOperationalState.TESTING
            NethelpersOperationalState.OPER_STATE_NOT_PRESENT -> LinkOperationalState.NOT_PRESENT
            NethelpersOperationalState.OPER_STATE_UNKNOWN -> LinkOperationalState.UNKNOWN
        }
    },
    carrier = spec.link_state,
    speedMegabits = spec.speed_megabits.takeIf { it in 1 until UNKNOWN_SPEED },
    masterIndex = spec.master_index.takeIf { it != 0 },
    driver = spec.driver,
)

internal fun toNetworkAddress(id: String, spec: AddressStatusSpec) = NetworkAddress(
    id = id,
    address = spec.address?.let { prefix -> ipText(prefix.ip)?.let { "$it/${prefix.prefix_length}" } }.orEmpty(),
    linkName = spec.link_name,
    linkIndex = spec.link_index,
    family = when {
        spec.unknownVarint(ADDRESS_FAMILY_TAG) != null -> AddressFamily.UNKNOWN
        spec.family == NethelpersFamily.FAMILY_INET4 -> AddressFamily.IPV4
        spec.family == NethelpersFamily.FAMILY_INET6 -> AddressFamily.IPV6
        else -> AddressFamily.UNKNOWN
    },
    scope = when {
        // SCOPE_GLOBAL is 0, the value a field has when the node sent one this library does not know.
        spec.unknownVarint(ADDRESS_SCOPE_TAG) != null -> AddressScope.UNKNOWN
        else -> when (spec.scope) {
            NethelpersScope.SCOPE_GLOBAL -> AddressScope.GLOBAL
            NethelpersScope.SCOPE_SITE -> AddressScope.SITE
            NethelpersScope.SCOPE_LINK -> AddressScope.LINK
            NethelpersScope.SCOPE_HOST -> AddressScope.HOST
            NethelpersScope.SCOPE_NOWHERE -> AddressScope.NOWHERE
        }
    },
)

internal fun toMount(id: String, spec: BlockMountStatusSpec) = Mount(
    id = id,
    source = spec.source,
    target = spec.target,
    filesystem = spec.unknownVarint(MOUNT_FILESYSTEM_TAG)?.let { NEWER_FILESYSTEMS[it] ?: it.toString() }
        ?: spec.filesystem.name.removePrefix("FILESYSTEM_TYPE_").lowercase(),
    volumeId = spec.spec?.volume_id.orEmpty(),
    readOnly = spec.read_only,
    // A provider this library does not know is still one.
    encrypted = spec.encryption_provider != BlockEncryptionProviderType.ENCRYPTION_PROVIDER_NONE ||
        spec.unknownVarint(MOUNT_ENCRYPTION_PROVIDER_TAG) != null,
)

internal fun Resource.toTalosResource(): TalosResource {
    val metadata = metadata
    return TalosResource(
        metadata = ResourceMetadata(
            namespace = metadata?.namespace.orEmpty(),
            type = metadata?.type.orEmpty(),
            id = metadata?.id.orEmpty(),
            version = metadata?.version.orEmpty(),
            owner = metadata?.owner.orEmpty(),
            phase = metadata?.phase.orEmpty(),
            created = metadata?.created?.toTimeOrNull(),
            updated = metadata?.updated?.toTimeOrNull(),
            labels = metadata?.labels.orEmpty(),
            annotations = metadata?.annotations.orEmpty(),
        ),
        protoSpec = spec?.proto_spec?.toByteArray() ?: ByteArray(0),
        yamlSpec = spec?.yaml_spec.orEmpty(),
    )
}

/** Colon-separated lower-case hex, as `talosctl` shows a hardware address; empty for none. */
internal fun macText(bytes: ByteString): String = (0 until bytes.size).joinToString(":") {
    (bytes[it].toInt() and 0xff).toString(16).padStart(2, '0')
}

/**
 * The value of the varint field [tag] that Wire kept among the unknown fields, as it does with an enum value that is
 * not in the vendored files; null when there is none.
 */
internal fun Message<*, *>.unknownVarint(tag: Int): Long? {
    val unknown = unknownFields
    if (unknown.size == 0) return null
    var value: Long? = null
    val reader = ProtoReader(Buffer().write(unknown))
    val token = reader.beginMessage()
    while (true) {
        val next = reader.nextTag()
        if (next == -1) break
        if (next == tag && reader.peekFieldEncoding() == FieldEncoding.VARINT) value = reader.readVarint64() else reader.skip()
    }
    reader.endMessageAndGetUnknownFields(token)
    return value
}

private const val LINK_TYPE_TAG = 2
private const val LINK_OPERATIONAL_STATE_TAG = 10
private const val ADDRESS_FAMILY_TAG = 8
private const val ADDRESS_SCOPE_TAG = 9
private const val MOUNT_FILESYSTEM_TAG = 4
private const val MOUNT_ENCRYPTION_PROVIDER_TAG = 7

/**
 * Filesystem types of Talos 1.15 (`api/resource/definitions/enums/enums.proto` of v1.15.0-rc.0) that the vendored files
 * of 1.14 do not have. Named here and not in those files, because a new enum constant changes the public API of
 * talos-kmp-protocol. Remove it when the files are updated.
 */
private val NEWER_FILESYSTEMS = mapOf(8L to "nfs", 9L to "tmpfs")
