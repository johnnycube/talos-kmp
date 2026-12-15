package io.github.johnnycube.taloskmp.testing

/** The contract of the writer for [FakeTalosClient]: a fake that writes as the client does. */
class FakeWriterContractTest : TalosWriterContract() {
    override fun subject(endpoints: Int, unreachable: Int, closeAfterFirstFails: Boolean): Subject {
        val all = List(endpoints) { "fake-${it + 1}:50000" }
        val client = FakeTalosClient(all)
        client.unreachable = all.take(unreachable).toSet()
        if (closeAfterFirstFails) client.onUnreachable = { client.close() }
        return object : Subject {
            override val client = client
            override val endpoints = all
            override val trust = client.trust

            override fun reached(): List<String> = client.sent.map { "${it.action} ${it.node}" }

            override fun close() = client.close()
        }
    }
}
