package io.github.johnnycube.taloskmp.client

import kotlin.time.Instant

/**
 * A disk of a node, from its `Disks.block.talos.dev` resource (`talosctl get disks`). A node in a docker cluster has
 * none.
 *
 * Every text is what the node reports, unchecked: untrusted text, see "Text from a node" at [TalosClient].
 */
public class Disk(
    /** The resource id, the kernel's name of the disk: `sda`, `nvme0n1`, `vda`. */
    public val id: String,
    /** The device path, for example `/dev/sda`. */
    public val devPath: String,
    public val sizeBytes: Long,
    /** Empty when the disk does not report one, as are the following texts. */
    public val model: String,
    public val serial: String,
    public val wwid: String,
    /** How the disk is attached: `sata`, `nvme`, `virtio`, `usb`, ... */
    public val transport: String,
    public val readOnly: Boolean,
    public val rotational: Boolean,
    public val cdrom: Boolean,
    /**
     * The firmware version. Null when the node sent none: Talos reports it since 1.14, so it is always null from
     * 1.12 and 1.13, and also from 1.14 for a disk that does not report one.
     */
    public val firmwareVersion: String?,
) {
    override fun equals(other: Any?): Boolean = other is Disk &&
        other.id == id &&
        other.devPath == devPath &&
        other.sizeBytes == sizeBytes &&
        other.model == model &&
        other.serial == serial &&
        other.wwid == wwid &&
        other.transport == transport &&
        other.readOnly == readOnly &&
        other.rotational == rotational &&
        other.cdrom == cdrom &&
        other.firmwareVersion == firmwareVersion

    override fun hashCode(): Int = hashOf(
        id,
        devPath,
        sizeBytes,
        model,
        serial,
        wwid,
        transport,
        readOnly,
        rotational,
        cdrom,
        firmwareVersion,
    )

    override fun toString(): String =
        "Disk(id=$id, devPath=$devPath, sizeBytes=$sizeBytes, model=$model, serial=$serial, wwid=$wwid, transport=$transport, " +
            "readOnly=$readOnly, rotational=$rotational, cdrom=$cdrom, firmwareVersion=$firmwareVersion)"
}

/**
 * The operational state of a network link (RFC 2863), as the kernel reports it.
 * A minor release may add a constant: give a `when` an `else`.
 */
public enum class LinkOperationalState {
    UP,
    DOWN,
    LOWER_LAYER_DOWN,
    DORMANT,
    TESTING,
    NOT_PRESENT,

    /** The kernel does not know, which is normal for a loopback link; also a state this library does not know. */
    UNKNOWN,
}

/**
 * A network link of a node, from its `LinkStatuses.net.talos.dev` resource (`talosctl get links`).
 *
 * Every text is what the node reports, unchecked: untrusted text, see "Text from a node" at [TalosClient].
 */
public class NetworkLink(
    /** The resource id, the link's name: `eth0`, `lo`, `bond0`. */
    public val id: String,
    /** The kernel's index of the link, what [NetworkAddress.linkIndex] and [masterIndex] refer to. */
    public val index: Int,
    /** The link's alias; empty when it has none. */
    public val alias: String,
    /**
     * The hardware type, the kernel's `ARPHRD_*` number (`talosctl` column "Type"): 1 for Ethernet (`ether`), 772
     * for loopback, 65534 for a link without a hardware header (`nohdr`, WireGuard for example).
     */
    public val hardwareType: Int,
    /** The kind of a virtual link: `bond`, `bridge`, `vlan`, `veth`, `wireguard`, ...; empty for a physical one. */
    public val kind: String,
    /** The hardware address as colon-separated lower-case hex (`46:d9:73:2f:e3:7b`); empty when there is none. */
    public val hardwareAddress: String,
    public val mtu: Int,
    public val operationalState: LinkOperationalState,
    /** Whether the link has a carrier (`talosctl` column "Link State"). */
    public val carrier: Boolean,
    /** The speed the driver reports; null when it reports none or does not know it, as for a virtio network card. */
    public val speedMegabits: Long?,
    /** The [index] of the bond or bridge this link is part of; null when it is part of none. */
    public val masterIndex: Int?,
    /** The kernel driver, for example `virtio_net`; empty for a virtual link. */
    public val driver: String,
) {
    override fun equals(other: Any?): Boolean = other is NetworkLink &&
        other.id == id &&
        other.index == index &&
        other.alias == alias &&
        other.hardwareType == hardwareType &&
        other.kind == kind &&
        other.hardwareAddress == hardwareAddress &&
        other.mtu == mtu &&
        other.operationalState == operationalState &&
        other.carrier == carrier &&
        other.speedMegabits == speedMegabits &&
        other.masterIndex == masterIndex &&
        other.driver == driver

    override fun hashCode(): Int = hashOf(
        id,
        index,
        alias,
        hardwareType,
        kind,
        hardwareAddress,
        mtu,
        operationalState,
        carrier,
        speedMegabits,
        masterIndex,
        driver,
    )

    override fun toString(): String =
        "NetworkLink(id=$id, index=$index, alias=$alias, hardwareType=$hardwareType, kind=$kind, " +
            "hardwareAddress=$hardwareAddress, mtu=$mtu, operationalState=$operationalState, carrier=$carrier, " +
            "speedMegabits=$speedMegabits, masterIndex=$masterIndex, driver=$driver)"
}

/** The address family of a [NetworkAddress]. A minor release may add a constant: give a `when` an `else`. */
public enum class AddressFamily { IPV4, IPV6, UNKNOWN }

/** Where a [NetworkAddress] is valid, as the kernel scopes it. A minor release may add a constant: give a `when` an `else`. */
public enum class AddressScope {
    GLOBAL,
    SITE,

    /** Valid on its link only, for example an IPv6 `fe80::` address. */
    LINK,

    /** Valid on the node only, for example `127.0.0.1`. */
    HOST,
    NOWHERE,

    /** A scope this library does not know. */
    UNKNOWN,
}

/**
 * An address of a node, from its `AddressStatuses.net.talos.dev` resource (`talosctl get addresses`).
 *
 * Every text is what the node reports, unchecked: untrusted text, see "Text from a node" at [TalosClient].
 */
public class NetworkAddress(
    /** The resource id: the link and the address, `eth0/10.5.0.2/24`. */
    public val id: String,
    /** The address with its prefix length, `10.5.0.2/24` or `fd00::2/64`; empty when the node sent none. */
    public val address: String,
    /** The [NetworkLink.id] of the link it is on. */
    public val linkName: String,
    /** The [NetworkLink.index] of the link it is on. */
    public val linkIndex: Int,
    public val family: AddressFamily,
    public val scope: AddressScope,
) {
    override fun equals(other: Any?): Boolean = other is NetworkAddress &&
        other.id == id &&
        other.address == address &&
        other.linkName == linkName &&
        other.linkIndex == linkIndex &&
        other.family == family &&
        other.scope == scope

    override fun hashCode(): Int = hashOf(id, address, linkName, linkIndex, family, scope)

    override fun toString(): String =
        "NetworkAddress(id=$id, address=$address, linkName=$linkName, linkIndex=$linkIndex, family=$family, scope=$scope)"
}

/**
 * A mount of a node, from its `MountStatuses.block.talos.dev` resource (`talosctl get mountstatus`): the volumes
 * Talos mounts (`EPHEMERAL` on `/var`, `STATE`, the directories it binds into them), not every mount of the kernel.
 *
 * Every text is what the node reports, unchecked: untrusted text, see "Text from a node" at [TalosClient].
 */
public class Mount(
    /** The resource id: the volume, `EPHEMERAL`, or a directory Talos binds, `/var/lib/kubelet`. */
    public val id: String,
    /** The device or directory mounted; empty when there is none, as for every mount of a node in docker. */
    public val source: String,
    /** Where it is mounted, for example `/var`. */
    public val target: String,
    /**
     * The filesystem as `talosctl` names it: `xfs`, `ext4`, `vfat`, `iso9660`, `swap`, `none` (a directory bound
     * within a volume), since Talos 1.13 `virtiofs`, since 1.14 `btrfs`, since 1.15 `nfs` and `tmpfs`. A type this
     * library does not know is its number.
     */
    public val filesystem: String,
    /** The volume the mount belongs to (`talosctl` column "Volume"). */
    public val volumeId: String,
    public val readOnly: Boolean,
    /** Whether the volume is encrypted (LUKS2). */
    public val encrypted: Boolean,
) {
    override fun equals(other: Any?): Boolean = other is Mount &&
        other.id == id &&
        other.source == source &&
        other.target == target &&
        other.filesystem == filesystem &&
        other.volumeId == volumeId &&
        other.readOnly == readOnly &&
        other.encrypted == encrypted

    override fun hashCode(): Int = hashOf(id, source, target, filesystem, volumeId, readOnly, encrypted)

    override fun toString(): String =
        "Mount(id=$id, source=$source, target=$target, filesystem=$filesystem, volumeId=$volumeId, readOnly=$readOnly, " +
            "encrypted=$encrypted)"
}

/**
 * The metadata of any resource, as `talosctl get -o yaml` shows it under `metadata`.
 *
 * Every text is what the node reports, unchecked: untrusted text, see "Text from a node" at [TalosClient].
 */
public class ResourceMetadata(
    public val namespace: String,
    /** The full type, for example `Disks.block.talos.dev`. */
    public val type: String,
    public val id: String,
    /** The resource version, a counter of its changes as text. */
    public val version: String,
    /** The controller that owns the resource; empty when none does. */
    public val owner: String,
    /** `running`, or `tearingDown` while the resource is being removed. */
    public val phase: String,
    /** When the resource was created, by the node's clock; null when the node names no time, see [updated]. */
    public val created: Instant?,
    /**
     * When the resource last changed, by the node's clock. Null when the node sends none, Go's zero time, or a time at
     * or before the Unix epoch.
     */
    public val updated: Instant?,
    /** The labels (`talosctl get -o yaml` shows them); empty when there are none. */
    public val labels: Map<String, String> = emptyMap(),
    /** The annotations; empty when there are none. */
    public val annotations: Map<String, String> = emptyMap(),
) {
    override fun equals(other: Any?): Boolean = other is ResourceMetadata &&
        other.namespace == namespace &&
        other.type == type &&
        other.id == id &&
        other.version == version &&
        other.owner == owner &&
        other.phase == phase &&
        other.created == created &&
        other.updated == updated &&
        other.labels == labels &&
        other.annotations == annotations

    override fun hashCode(): Int =
        hashOf(namespace, type, id, version, owner, phase, created, updated, labels, annotations)

    /** With the number of labels and annotations, not their text, which is any controller's and of any length. */
    override fun toString(): String =
        "ResourceMetadata(namespace=$namespace, type=$type, id=$id, version=$version, owner=$owner, phase=$phase, " +
            "created=$created, updated=$updated, labels: ${labels.size}, annotations: ${annotations.size})"
}

/**
 * Any resource, as [TalosClient.resource] and [TalosClient.resources] return it: the metadata and the spec as the
 * node sent it, undecoded.
 *
 * Every text is what the node reports, unchecked: untrusted text, see "Text from a node" at [TalosClient].
 */
public class TalosResource(
    public val metadata: ResourceMetadata,
    protoSpec: ByteArray,
    /**
     * The spec as YAML, what `talosctl get -o yaml` shows under `spec`; empty when the node sent no YAML. Talos
     * sends it for every resource it knows.
     */
    public val yamlSpec: String,
) {
    private val protoSpec = protoSpec.copyOf()

    /**
     * The spec in protobuf, encoded with the message of its type (`DiskSpec` for a disk, ...), a copy; empty when the
     * node sent none. The bytes are Talos's. The messages this library itself decodes are generated in `talos-kmp-protocol`,
     * which is outside the promise of 1.x: for another type, or for a stable one, generate them from Talos's protocol files.
     */
    public fun protoSpec(): ByteArray = protoSpec.copyOf()

    override fun equals(other: Any?): Boolean = other is TalosResource &&
        other.metadata == metadata &&
        other.yamlSpec == yamlSpec &&
        other.protoSpec.contentEquals(protoSpec)

    override fun hashCode(): Int = (metadata.hashCode() * 31 + yamlSpec.hashCode()) * 31 + protoSpec.contentHashCode()

    override fun toString(): String = "TalosResource(${metadata.namespace}/${metadata.type}/${metadata.id}, ${protoSpec.size} bytes)"
}
