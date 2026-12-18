package io.github.johnnycube.taloskmp.client

import com.squareup.wire.FieldEncoding
import com.squareup.wire.Message
import com.squareup.wire.ProtoWriter
import cosi.resource.GetRequest
import cosi.resource.ListRequest
import cosi.resource.ListResponse
import dev.talos.api.common.NetIP
import dev.talos.api.common.NetIPPrefix
import dev.talos.api.resource.definitions.block.DiskSpec
import dev.talos.api.resource.definitions.block.MountRequestSpec
import dev.talos.api.resource.definitions.enums.BlockEncryptionProviderType
import dev.talos.api.resource.definitions.enums.BlockFilesystemType
import dev.talos.api.resource.definitions.enums.NethelpersFamily
import dev.talos.api.resource.definitions.enums.NethelpersLinkType
import dev.talos.api.resource.definitions.enums.NethelpersOperationalState
import dev.talos.api.resource.definitions.enums.NethelpersScope
import dev.talos.api.resource.definitions.network.AddressStatusSpec
import dev.talos.api.resource.definitions.network.LinkStatusSpec
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import okhttp3.Headers.Companion.headersOf
import okio.Buffer
import okio.ByteString.Companion.toByteString
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import dev.talos.api.resource.definitions.block.MountStatusSpec as BlockMountStatusSpec

class TalosResourcesTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)
    private val identity = pki.client().let { (keys, certificate) ->
        TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
    }

    private fun client(vararg endpoints: TalosEndpoint = arrayOf(apid.endpoint)) =
        TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), identity) { callTimeout = 5.seconds }

    @AfterTest
    fun stop() = apid.close()

    @Test
    fun `the labels and annotations of a resource are in its metadata`() = runBlocking<Unit> {
        val labels = mapOf("talos.dev/volume" to "EPHEMERAL", "empty" to "")
        val annotations = mapOf("note" to "two\nlines")
        val plain = FakeCosiState.resource("runtime", "Volumes.block.talos.dev", "b", ByteArray(0))
        val labelled = plain.copy(metadata = plain.metadata!!.copy(id = "a", labels = labels, annotations = annotations))
        apid.cosi(FakeCosiState(listOf(labelled, plain)))
        client().use { talos ->
            val (first, second) = talos.resources("runtime", "Volumes.block.talos.dev").map { it.metadata }
            assertEquals(listOf(labels, annotations), listOf(first.labels, first.annotations))
            assertEquals(listOf(emptyMap(), emptyMap<String, String>()), listOf(second.labels, second.annotations))
            assertEquals(labels, talos.resource("runtime", "Volumes.block.talos.dev", "a").metadata.labels)
        }
    }

    @Test
    fun `labels are field 10 of the COSI metadata and annotations field 11`() {
        // The bytes as cosi-project/runtime v1.12.0 and v1.16.3 write them, finalizers (9) before them: FakeApid
        // encodes with the same files the client decodes with, so it cannot see a wrong number.
        fun field(number: Int, value: ByteArray) = byteArrayOf((number shl 3 or 2).toByte(), value.size.toByte()) + value

        fun entry(key: String, value: String) = field(1, key.toByteArray()) + field(2, value.toByteArray())
        val bytes = field(3, "x".toByteArray()) + field(9, "f".toByteArray()) + field(10, entry("l", "1")) + field(11, entry("a", "2"))
        val metadata = cosi.resource.Metadata.ADAPTER.decode(bytes)
        assertEquals(listOf("x", mapOf("l" to "1"), mapOf("a" to "2")), listOf(metadata.id, metadata.labels, metadata.annotations))
    }

    private fun serve(vararg resources: cosi.resource.Resource, known: Set<String> = emptySet(), sensitive: Set<String> = emptySet()) =
        apid.cosi(FakeCosiState(resources.toList(), known, sensitive))

    private fun disk(id: String, spec: DiskSpec) = FakeCosiState.resource("runtime", "Disks.block.talos.dev", id, spec)

    /** [spec] with the varint field [tag] set to [value] after it, as a node with a newer enum value sends it. */
    private fun withVarint(spec: Message<*, *>, tag: Int, value: Long): ByteArray = withVarint(spec.encode(), tag, value)

    private fun withVarint(spec: ByteArray, tag: Int, value: Long): ByteArray {
        val buffer = Buffer().write(spec)
        ProtoWriter(buffer).apply {
            writeTag(tag, FieldEncoding.VARINT)
            writeVarint64(value)
        }
        return buffer.readByteArray()
    }

    private val sentLists get() = apid.requests.filter {
        it.url.encodedPath.endsWith("/List")
    }.map { ListRequest.ADAPTER.decode(FakeApid.grpcBody(it)) }
    private val sentGets get() = apid.requests.filter {
        it.url.encodedPath.endsWith("/Get")
    }.map { GetRequest.ADAPTER.decode(FakeApid.grpcBody(it)) }

    @Test
    fun `disks are listed from the block namespace and sorted by id`() = runBlocking<Unit> {
        val sda = DiskSpec(
            size = 512_110_190_592,
            model = "Samsung SSD 870",
            serial = "S6PNNX0T",
            wwid = "naa.5002538f",
            transport = "sata",
            rotational = false,
            dev_path = "/dev/sda",
            firmware_version = "SVT02B6Q",
        )
        serve(disk("vda", DiskSpec(size = 10_737_418_240, transport = "virtio", dev_path = "/dev/vda", readonly = true)), disk("sda", sda))
        val disks = client().use { it.disks("10.5.0.2") }

        assertEquals(
            listOf(
                Disk(
                    "sda", "/dev/sda", 512_110_190_592, "Samsung SSD 870", "S6PNNX0T", "naa.5002538f", "sata",
                    readOnly = false, rotational = false, cdrom = false, firmwareVersion = "SVT02B6Q",
                ),
                Disk("vda", "/dev/vda", 10_737_418_240, "", "", "", "virtio", true, false, false, null),
            ),
            disks,
        )
        val sent = sentLists.single()
        assertEquals("runtime" to "Disks.block.talos.dev", sent.namespace to sent.type)
        assertEquals("10.5.0.2", apid.requests.single().headers["node"])
    }

    @Test
    fun `a disk from Talos 1 12 or 1 13 has no firmware version`() = runBlocking<Unit> {
        // Those minors have no field 19: what they send is a DiskSpec without it, and the same with an empty one.
        serve(disk("sda", DiskSpec(size = 1, model = "QEMU HARDDISK", transport = "sata", dev_path = "/dev/sda")))
        assertNull(client().use { it.disks() }.single().firmwareVersion)
    }

    @Test
    fun `links say their state, carrier, hardware address and type`() = runBlocking<Unit> {
        val eth0 = LinkStatusSpec(
            index = 2,
            type = NethelpersLinkType.LINK_ETHER,
            hardware_addr = byteArrayOf(0x46, 0xd9.toByte(), 0x73, 0x2f, 0xe3.toByte(), 0x7b).toByteString(),
            mtu = 1500,
            operational_state = NethelpersOperationalState.OPER_STATE_UP,
            kind = "veth",
            link_state = true,
            speed_megabits = 10_000,
            master_index = 5,
            driver = "veth",
        )
        val lo = LinkStatusSpec(
            index = 1,
            type = NethelpersLinkType.LINK_LOOPBCK,
            hardware_addr = ByteArray(6).toByteString(),
            mtu = 65536,
            operational_state = NethelpersOperationalState.OPER_STATE_UNKNOWN,
            link_state = true,
            speed_megabits = -1,
        )
        val down = LinkStatusSpec(index = 3, operational_state = NethelpersOperationalState.OPER_STATE_DOWN, alias = "uplink")
        serve(
            FakeCosiState.resource("network", "LinkStatuses.net.talos.dev", "lo", lo),
            FakeCosiState.resource("network", "LinkStatuses.net.talos.dev", "eth0", eth0),
            FakeCosiState.resource("network", "LinkStatuses.net.talos.dev", "eth1", down),
        )
        val links = client().use { it.networkLinks("n1") }

        assertEquals(listOf("eth0", "eth1", "lo"), links.map { it.id })
        assertEquals(
            NetworkLink("eth0", 2, "", 1, "veth", "46:d9:73:2f:e3:7b", 1500, LinkOperationalState.UP, true, 10_000, 5, "veth"),
            links[0],
        )
        assertEquals(LinkOperationalState.DOWN, links[1].operationalState)
        assertEquals("uplink", links[1].alias)
        assertFalse(links[1].carrier)
        assertEquals("", links[1].hardwareAddress)
        assertEquals(772, links[2].hardwareType)
        assertEquals("00:00:00:00:00:00", links[2].hardwareAddress)
        assertNull(links[2].speedMegabits)
        assertNull(links[2].masterIndex)
        assertEquals(LinkOperationalState.UNKNOWN, links[2].operationalState)
        assertEquals("network" to "LinkStatuses.net.talos.dev", sentLists.single().let { it.namespace to it.type })
    }

    @Test
    fun `a speed Talos does not know is none`() = runBlocking<Unit> {
        // ethtool's "unknown" is a 32-bit -1, which Talos sends without its sign: every virtio network card has it.
        val speeds = listOf(4_294_967_295, -1, 0, 1, 400_000)
        val links = speeds.mapIndexed { index, speed ->
            FakeCosiState.resource("network", "LinkStatuses.net.talos.dev", "eth$index", LinkStatusSpec(speed_megabits = speed))
        }
        serve(*links.toTypedArray())
        assertEquals(listOf<Long?>(null, null, null, 1, 400_000), client().use { it.networkLinks() }.map { it.speedMegabits })
    }

    @Test
    fun `a disk is read by the field numbers Talos writes`() = runBlocking<Unit> {
        // The bytes by hand, with the numbers of DiskSpec in Talos v1.14.7 (api/resource/definitions/block/block.proto):
        // elsewhere the tests encode with the files the client decodes with, so they cannot see a wrong number.
        val spec = Buffer()

        fun varint(number: Int, value: Long) = ProtoWriter(spec).run {
            writeVarint32(number shl 3)
            writeVarint64(value)
        }

        fun text(number: Int, value: String) = ProtoWriter(spec).run {
            writeVarint32(number shl 3 or 2)
            writeVarint32(value.length)
            writeString(value)
        }
        varint(1, 12_884_901_888)
        varint(2, 512)
        varint(3, 512)
        varint(4, 1)
        text(5, "Samsung SSD 870")
        text(6, "S6PNNX0T")
        text(7, "scsi:t-0x00")
        text(8, "naa.5002538f")
        text(9, "/pci0000:00/0000:00:1f.2")
        text(10, "/sys/class/block")
        text(11, "sata")
        varint(12, 1)
        varint(13, 1)
        text(14, "/dev/sda")
        text(15, "13 GB")
        text(16, "dm-0")
        text(17, "0b1a")
        text(18, "/dev/disk/by-id/x")
        text(19, "SVT02B6Q")
        serve(FakeCosiState.resource("runtime", "Disks.block.talos.dev", "sda", spec.readByteArray()))
        assertEquals(
            listOf(
                Disk(
                    "sda", "/dev/sda", 12_884_901_888, "Samsung SSD 870", "S6PNNX0T", "naa.5002538f", "sata",
                    readOnly = true, rotational = true, cdrom = true, firmwareVersion = "SVT02B6Q",
                ),
            ),
            client().use { it.disks() },
        )
    }

    @Test
    fun `a link type or state newer than the protocol files is kept or unknown`() = runBlocking<Unit> {
        val spec = withVarint(
            LinkStatusSpec(index = 7, operational_state = NethelpersOperationalState.OPER_STATE_UP),
            tag = 2,
            value = 4242,
        ).let { withVarint(it, tag = 10, value = 99) }
        serve(FakeCosiState.resource("network", "LinkStatuses.net.talos.dev", "x0", spec))
        val link = client().use { it.networkLinks() }.single()
        assertEquals(4242, link.hardwareType)
        assertEquals(LinkOperationalState.UNKNOWN, link.operationalState)
    }

    @Test
    fun `addresses carry their prefix, link, family and scope`() = runBlocking<Unit> {
        fun address(id: String, spec: AddressStatusSpec) = FakeCosiState.resource("network", "AddressStatuses.net.talos.dev", id, spec)
        val v4 = AddressStatusSpec(
            address = NetIPPrefix(byteArrayOf(10, 5, 0, 2).toByteString(), 24),
            local = NetIP(byteArrayOf(10, 5, 0, 2).toByteString()),
            link_index = 2,
            link_name = "eth0",
            family = NethelpersFamily.FAMILY_INET4,
            scope = NethelpersScope.SCOPE_GLOBAL,
        )
        val linkLocal = ByteArray(16).also {
            it[0] = 0xfe.toByte()
            it[1] = 0x80.toByte()
            it[15] = 1
        }
        val v6 = AddressStatusSpec(
            address = NetIPPrefix(linkLocal.toByteString(), 64),
            link_index = 2,
            link_name = "eth0",
            family = NethelpersFamily.FAMILY_INET6,
            scope = NethelpersScope.SCOPE_LINK,
        )
        val newer = withVarint(AddressStatusSpec(link_name = "lo", family = NethelpersFamily.FAMILY_INET4), tag = 9, value = 77)
        serve(
            address("eth0/fe80::1/64", v6),
            address("eth0/10.5.0.2/24", v4),
            FakeCosiState.resource("network", "AddressStatuses.net.talos.dev", "lo/x", newer),
        )
        val addresses = client().use { it.networkAddresses() }

        assertEquals(
            listOf(
                NetworkAddress("eth0/10.5.0.2/24", "10.5.0.2/24", "eth0", 2, AddressFamily.IPV4, AddressScope.GLOBAL),
                NetworkAddress("eth0/fe80::1/64", "fe80::1/64", "eth0", 2, AddressFamily.IPV6, AddressScope.LINK),
                NetworkAddress("lo/x", "", "lo", 0, AddressFamily.IPV4, AddressScope.UNKNOWN),
            ),
            addresses,
        )
    }

    @Test
    fun `mounts are the block mount statuses with their filesystem and volume`() = runBlocking<Unit> {
        fun mount(id: String, spec: Any) = when (spec) {
            is BlockMountStatusSpec -> FakeCosiState.resource("runtime", "MountStatuses.block.talos.dev", id, spec)
            else -> FakeCosiState.resource("runtime", "MountStatuses.block.talos.dev", id, spec as ByteArray)
        }
        val ephemeral = BlockMountStatusSpec(
            spec = MountRequestSpec(volume_id = "EPHEMERAL"),
            target = "/var",
            source = "/dev/sda6",
            filesystem = BlockFilesystemType.FILESYSTEM_TYPE_XFS,
            encryption_provider = BlockEncryptionProviderType.ENCRYPTION_PROVIDER_LUKS2,
        )
        // A bind mount within a volume, as on a node in docker: no source, no filesystem.
        val bound = BlockMountStatusSpec(spec = MountRequestSpec(volume_id = "/var/lib"), target = "/var/lib", read_only = true)
        val btrfs =
            BlockMountStatusSpec(
                spec = MountRequestSpec(volume_id = "u-data"),
                target = "/var/mnt/data",
                source = "/dev/sdb1",
                filesystem = BlockFilesystemType.FILESYSTEM_TYPE_BTRFS,
            )
        val newer = withVarint(BlockMountStatusSpec(target = "/var/mnt/x"), tag = 4, value = 42)
        serve(mount("EPHEMERAL", ephemeral), mount("/var/lib", bound), mount("u-data", btrfs), mount("x", newer))
        val mounts = client().use { it.mounts("n1") }

        assertEquals(
            listOf(
                Mount("/var/lib", "", "/var/lib", "none", "/var/lib", readOnly = true, encrypted = false),
                Mount("EPHEMERAL", "/dev/sda6", "/var", "xfs", "EPHEMERAL", readOnly = false, encrypted = true),
                Mount("u-data", "/dev/sdb1", "/var/mnt/data", "btrfs", "u-data", readOnly = false, encrypted = false),
                Mount("x", "", "/var/mnt/x", "42", "", readOnly = false, encrypted = false),
            ),
            mounts,
        )
        assertEquals("runtime" to "MountStatuses.block.talos.dev", sentLists.single().let { it.namespace to it.type })
    }

    /**
     * Talos 1.15 adds the filesystem types nfs (8) and tmpfs (9) (`pkg/machinery/resources/block/filesystemtype.go` of
     * v1.15.0-rc.0), which the vendored protocol files of 1.14 do not have: they arrive as unknown numbers.
     */
    @Test
    fun `the filesystems new in Talos 1_15 have their names and one newer still is its number`() = runBlocking<Unit> {
        fun mount(id: String, filesystem: Long) = FakeCosiState.resource(
            "runtime",
            "MountStatuses.block.talos.dev",
            id,
            withVarint(BlockMountStatusSpec(target = "/var/mnt/$id"), tag = 4, value = filesystem),
        )
        serve(mount("a", 8), mount("b", 9), mount("c", 10))

        assertEquals(listOf("nfs", "tmpfs", "10"), client().use { it.mounts("n1") }.map { it.filesystem })
    }

    @Test
    fun `a resource time at Go's zero time or not after the epoch is no time`() = runBlocking<Unit> {
        val goZero = java.time.Instant.ofEpochSecond(-62_135_596_800)
        val updated = java.time.Instant.parse("2026-12-09T00:38:00.624884578Z")
        fun disk(id: String, created: java.time.Instant?, updated: java.time.Instant?) =
            disk(id, DiskSpec(size = 1)).let { it.copy(metadata = it.metadata!!.copy(created = created, updated = updated)) }
        serve(disk("a", goZero, updated), disk("b", java.time.Instant.EPOCH, java.time.Instant.ofEpochSecond(-1)))
        val resources = client().use { it.resources("runtime", "Disks.block.talos.dev", node = "n1") }

        assertEquals(
            listOf(
                Triple("a", null, kotlin.time.Instant.parse("2026-12-09T00:38:00.624884578Z")),
                Triple("b", null, null),
            ),
            resources.map { Triple(it.metadata.id, it.metadata.created, it.metadata.updated) },
        )
    }

    @Test
    fun `a resource of any type comes with its metadata and its spec undecoded`() = runBlocking<Unit> {
        val spec = DiskSpec(size = 42, model = "QEMU", dev_path = "/dev/vda")
        serve(FakeCosiState.resource("runtime", "Disks.block.talos.dev", "vda", spec, yaml = "size: 42\nmodel: QEMU\n"))
        val resource = client().use { it.resource("runtime", "Disks.block.talos.dev", "vda", node = "n1") }

        assertEquals(ResourceMetadata("runtime", "Disks.block.talos.dev", "vda", "1", "test", "running", null, null), resource.metadata)
        assertEquals("size: 42\nmodel: QEMU\n", resource.yamlSpec)
        assertEquals(spec, DiskSpec.ADAPTER.decode(resource.protoSpec()))
        // The bytes handed out are a copy.
        resource.protoSpec().fill(0)
        assertContentEquals(spec.encode(), resource.protoSpec())
        val sent = sentGets.single()
        assertEquals(Triple("runtime", "Disks.block.talos.dev", "vda"), Triple(sent.namespace, sent.type, sent.id))
        assertEquals("n1", apid.requests.single().headers["node"])
    }

    @Test
    fun `resources of any type are listed sorted by id, an empty list too`() = runBlocking<Unit> {
        fun version(id: String) = FakeCosiState.resource("runtime", "Versions.runtime.talos.dev", id, ByteArray(0), "version: v1.14.7\n")
        serve(version("b"), version("a"), known = setOf("Volumes.block.talos.dev"))
        client().use { talos ->
            assertEquals(listOf("a", "b"), talos.resources("runtime", "Versions.runtime.talos.dev").map { it.metadata.id })
            assertEquals(emptyList(), talos.resources("runtime", "Volumes.block.talos.dev"))
        }
    }

    /** A List answer of [count] disks in one body, ended by [status] and [message]. */
    private fun listOfDisks(count: Int, status: Int = 0, message: String? = null): MockResponse {
        val body = Buffer()
        repeat(count) {
            val bytes = ListResponse(disk("d$it", DiskSpec(dev_path = "/dev/d$it"))).encode()
            body.writeByte(0).writeInt(bytes.size).write(bytes)
        }
        val trailers = when (message) {
            null -> headersOf("grpc-status", "$status")
            else -> headersOf("grpc-status", "$status", "grpc-message", message)
        }
        return MockResponse.Builder().addHeader("content-type", "application/grpc").body(body).trailers(trailers).build()
    }

    @Test
    fun `a list of 10,000 resources passes and one more is a protocol failure`() = runBlocking<Unit> {
        apid.on("/cosi.resource.State/List") { listOfDisks(10_000) }
        val talos = TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity) { callTimeout = 30.seconds }
        talos.use {
            assertEquals(10_000, it.resources("runtime", "Disks.block.talos.dev").size)
            apid.on("/cosi.resource.State/List") { listOfDisks(10_001) }
            assertFailsWith<TalosException.Protocol> { it.disks() }
        }
    }

    @Test
    fun `a list that fails after some resources is the failure, not a part of the list`() = runBlocking<Unit> {
        apid.on("/cosi.resource.State/List") { listOfDisks(3, status = 13, message = "boom") }
        val error = assertFailsWith<TalosException.Failed> { client().use { it.resources("runtime", "Disks.block.talos.dev") } }
        assertEquals("INTERNAL" to "boom", error.status to error.message)
    }

    @Test
    fun `labels and annotations count towards the 32 MiB of a list`() = runBlocking<Unit> {
        val type = "Volumes.block.talos.dev"
        val large = "x".repeat(1024 * 1024)
        val resources = List(17) { index ->
            val plain = FakeCosiState.resource("runtime", type, "v$index", ByteArray(0))
            plain.copy(metadata = plain.metadata!!.copy(labels = mapOf("l" to large), annotations = mapOf("a" to large)))
        }
        apid.cosi(FakeCosiState(resources))
        client().use { talos ->
            assertFailsWith<TalosException.Protocol> { talos.resources("runtime", type) }
            apid.cosi(FakeCosiState(resources.take(15)))
            assertEquals(15, talos.resources("runtime", type).size)
        }
    }

    @Test
    fun `a list of more than 32 MiB of specs is a protocol failure`() = runBlocking<Unit> {
        val mib = "x".repeat(1024 * 1024)
        fun versions(
            count: Int,
        ) = Array(count) { FakeCosiState.resource("runtime", "Versions.runtime.talos.dev", "v$it", ByteArray(0), mib) }
        serve(*versions(31), FakeCosiState.resource("runtime", "Versions.runtime.talos.dev", "w", ByteArray(1024 * 1024 - 1), mib))
        val error = assertFailsWith<TalosException.Protocol> { client().use { it.resources("runtime", "Versions.runtime.talos.dev") } }
        assertEquals("the resources listed exceed 33554432 bytes", error.message)
        // Counted as sent, each with its id and the numbers of its fields: 32 times a MiB of YAML is more than 32 MiB.
        serve(*versions(32))
        assertFailsWith<TalosException.Protocol> { client().use { it.resources("runtime", "Versions.runtime.talos.dev") } }
        serve(*versions(31))
        assertEquals(31, client().use { it.resources("runtime", "Versions.runtime.talos.dev") }.size)
    }

    @Test
    fun `a type the node does not know is UnknownResourceType, for get, list and a typed call`() = runBlocking<Unit> {
        serve()
        client().use { talos ->
            val get = assertFailsWith<TalosException.UnknownResourceType> { talos.resource("runtime", "Nope.talos.dev", "x", node = "n1") }
            assertEquals("Nope.talos.dev", get.type)
            assertEquals("resource type \"Nope.talos.dev\" is not supported", get.message)
            assertFailsWith<TalosException.UnknownResourceType> { talos.resources("runtime", "Nope.talos.dev", node = "n1") }
            // A node of a Talos version without the type.
            assertEquals("Disks.block.talos.dev", assertFailsWith<TalosException.UnknownResourceType> { talos.disks("n1") }.type)
        }
        // Each failure looked the definition up by the type in lower case, on the node the call was for.
        assertEquals(
            listOf("nope.talos.dev", "nope.talos.dev", "disks.block.talos.dev"),
            sentGets.filter { it.type == FakeCosiState.DEFINITION_TYPE }.map { it.id },
        )
        assertEquals(6, apid.requests.size)
        assertTrue(apid.requests.all { it.headers["node"] == "n1" })
    }

    @Test
    fun `a missing resource of a known type is NotFound and not an unknown type`() = runBlocking<Unit> {
        serve(disk("sda", DiskSpec()))
        val error = assertFailsWith<TalosException.NotFound> { client().use { it.resource("runtime", "Disks.block.talos.dev", "sdz") } }
        assertFalse(error is TalosException.UnknownResourceType)
        assertEquals("resource Disks.block.talos.dev(runtime/sdz@undefined) doesn't exist", error.message)
        // A NOT_FOUND comes only for a type the node knows: nothing is looked up.
        assertTrue(sentGets.none { it.type == FakeCosiState.DEFINITION_TYPE })
    }

    @Test
    fun `a type in the wrong case or namespace finds nothing and is not unknown`() = runBlocking<Unit> {
        serve(disk("sda", DiskSpec()))
        client().use { talos ->
            assertEquals(emptyList(), talos.resources("runtime", "disks.block.talos.dev"))
            assertEquals(emptyList(), talos.resources("network", "Disks.block.talos.dev"))
            val error = assertFailsWith<TalosException.NotFound> { talos.resource("runtime", "disks.block.talos.dev", "sda") }
            assertFalse(error is TalosException.UnknownResourceType)
        }
    }

    @Test
    fun `when the definition cannot be read the failure stays as the node answered`() = runBlocking<Unit> {
        serve(sensitive = setOf(FakeCosiState.DEFINITION_TYPE))
        assertFailsWith<TalosException.PermissionDenied> { client().use { it.resource("runtime", "Nope.talos.dev", "x") } }
    }

    @Test
    fun `a type the role may not read is PermissionDenied`() = runBlocking<Unit> {
        val secrets = "OSRootSecrets.secrets.talos.dev"
        serve(FakeCosiState.resource("secrets", secrets, "os", ByteArray(1)), sensitive = setOf(secrets))
        client().use { talos ->
            assertEquals(
                "not authorized",
                assertFailsWith<TalosException.PermissionDenied> {
                    talos.resource("secrets", secrets, "os")
                }.message,
            )
            assertFailsWith<TalosException.PermissionDenied> { talos.resources("secrets", secrets) }
        }
    }

    @Test
    fun `a typed resource with only YAML is a protocol failure`() = runBlocking<Unit> {
        serve(FakeCosiState.resource("runtime", "Disks.block.talos.dev", "sda", ByteArray(0), "size: 1\n"))
        assertFailsWith<TalosException.Protocol> { client().use { it.disks() } }
    }

    @Test
    fun `an endpoint out of reach is Unavailable, a server outside the CA too`() = runBlocking<Unit> {
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        assertFailsWith<TalosException.Unavailable> { client(closed).use { it.disks() } }
        val other = TestPki()
        val foreign = TalosClients.create(listOf(apid.endpoint), TestPki.pem(other.ca), identity) { callTimeout = 5.seconds }
        val error = assertFailsWith<TalosException> { foreign.use { it.resources("runtime", "Disks.block.talos.dev") } }
        assertIs<TalosException.Unavailable>(error)
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `blank arguments are refused before any call`() = runBlocking<Unit> {
        client().use { talos ->
            assertFailsWith<IllegalArgumentException> { talos.resource("runtime", " ", "x") }
            assertFailsWith<IllegalArgumentException> { talos.resource("", "Disks.block.talos.dev", "x") }
            assertFailsWith<IllegalArgumentException> { talos.resource("runtime", "Disks.block.talos.dev", "") }
            assertFailsWith<IllegalArgumentException> { talos.resources("runtime", "") }
            assertFailsWith<IllegalArgumentException> { talos.resources("runtime", "Disks.block.talos.dev", node = "a,b") }
        }
        assertTrue(apid.requests.isEmpty())
    }
}
