package org.upscalerelay.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Discovery against a scripted network: lookups are answered, and delays elapse, when the test says so. */
class ServerDiscoveryTest {
    private val network = FakeDirectory()
    private val delayed = mutableListOf<() -> Unit>()
    private val waits = mutableListOf<Long>()
    private val warnings = mutableListOf<String>()
    private val discovery = ServerDiscovery(network, { millis, action -> waits += millis; delayed += action }, { warnings += it })

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a server whose first lookup fails is listed once a later one works`() {
        discovery.start()
        network.announce("den")
        network.fail(errorCode = 3)
        assertEquals(emptyList<DiscoveredServer>(), discovery.servers.value)
        assertTrue("the error code is logged", warnings.single().contains("error 3"))

        elapse()
        network.answer("192.0.2.10", 8590)
        assertEquals(listOf(DiscoveredServer("den", "192.0.2.10", 8590)), discovery.servers.value)
        elapse()
        assertEquals("nothing is looked up again", emptyList<String>(), network.lookups)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a lookup without an address, or one the platform refuses, is retried too`() {
        discovery.start()
        network.announce("den")
        network.answer(host = null, port = 8590)
        network.refuse = true
        elapse()
        network.refuse = false
        elapse()
        network.answer("192.0.2.10", 8590)
        assertEquals(listOf("den"), discovery.servers.value.map { it.serviceName })
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a server that never resolves is given up on without holding up the others`() {
        discovery.start()
        network.announce("broken")
        network.announce("den")
        network.fail()
        // The other one has its turn while the first waits for its retry.
        assertEquals(listOf("den"), network.lookups)
        network.answer("192.0.2.10", 8590)

        var attempts = 1
        while (delayed.isNotEmpty()) {
            elapse()
            assertEquals(listOf("broken"), network.lookups)
            network.fail()
            attempts += 1
            assertTrue("no end to the retries", attempts <= 20)
        }
        assertEquals(ServerDiscovery.MAX_ATTEMPTS, attempts)
        assertTrue("each wait is longer than the last: $waits", waits.first() > 0 && waits.zipWithNext().all { (a, b) -> a < b })
        assertEquals(listOf("den"), discovery.servers.value.map { it.serviceName })

        network.announce("broken")
        network.answer("192.0.2.11", 8590)
        assertEquals("a later announcement is taken", listOf("den", "broken"), discovery.servers.value.map { it.serviceName })
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a retry that comes due during another lookup waits for it`() {
        discovery.start()
        network.announce("broken")
        network.fail()
        network.announce("den")
        elapse()
        assertEquals(listOf("den"), network.lookups)
        network.answer("192.0.2.10", 8590)
        assertEquals(listOf("broken"), network.lookups)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a server lost while it waits for a retry is not looked up until it is back`() {
        discovery.start()
        network.announce("den")
        network.fail()
        network.lose("den")
        elapse()
        assertEquals(emptyList<String>(), network.lookups)

        network.announce("den")
        network.fail()
        network.lose("den")
        network.announce("den")
        assertEquals(listOf("den"), network.lookups)
        elapse()
        network.answer("192.0.2.10", 8590)
        assertEquals("the retry of the earlier announcement adds no second lookup", emptyList<String>(), network.lookups)
        assertEquals(1, discovery.servers.value.size)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `discovery that failed to start works on the next try`() {
        network.refuse = true
        discovery.start()
        network.refuse = false
        discovery.start()
        assertEquals(1, network.starts)
        network.failToStart()
        discovery.start()
        assertEquals(2, network.starts)
        discovery.start()
        assertEquals("already running", 2, network.starts)

        network.announce("den")
        network.answer("192.0.2.10", 8590)
        assertEquals(1, discovery.servers.value.size)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a lookup in flight across a restart holds its slot but not its result`() {
        discovery.start()
        network.announce("den")
        discovery.stop()
        discovery.start()
        network.announce("den")
        assertEquals("one lookup at a time", listOf("den"), network.lookups)
        network.answer("192.0.2.99", 1)
        assertEquals("the answer to the old lookup is dropped", emptyList<DiscoveredServer>(), discovery.servers.value)
        network.answer("192.0.2.10", 8590)
        assertEquals(listOf(DiscoveredServer("den", "192.0.2.10", 8590)), discovery.servers.value)
        discovery.stop()
        assertEquals(emptyList<DiscoveredServer>(), discovery.servers.value)
    }

    private fun elapse() {
        val due = delayed.toList()
        delayed.clear()
        due.forEach { it() }
    }

    private class FakeDirectory : ServiceDirectory {
        private class Lookup(val name: String, val resolved: (String?, Int) -> Unit, val failed: (Int) -> Unit)

        private var listener: ServiceDirectory.Listener? = null
        private val pending = ArrayDeque<Lookup>()

        /** Every call throws, as NsdManager does when its service is unavailable. */
        var refuse = false
        var starts = 0
        val lookups: List<String> get() = pending.map { it.name }

        override fun startBrowsing(listener: ServiceDirectory.Listener) {
            if (refuse) throw IllegalStateException("NSD is not there")
            starts += 1
            this.listener = listener
        }

        override fun stopBrowsing() {
            listener = null
        }

        override fun resolve(service: FoundService, onResolved: (host: String?, port: Int) -> Unit, onFailed: (Int) -> Unit) {
            if (refuse) throw IllegalStateException("NSD is not there")
            // Not check(): discovery takes a RuntimeException for a refused lookup.
            assertTrue("NsdManager resolves one service at a time", pending.isEmpty())
            pending += Lookup(service.name, onResolved, onFailed)
        }

        fun announce(name: String) = listener!!.onFound(FoundService(name))
        fun lose(name: String) = listener!!.onLost(name)
        fun failToStart() = listener!!.onStartFailed(0)
        fun answer(host: String?, port: Int) = pending.removeFirst().resolved(host, port)
        fun fail(errorCode: Int = 0) = pending.removeFirst().failed(errorCode)
    }
}
