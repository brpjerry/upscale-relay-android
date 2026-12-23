package org.upscalerelay.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.upscalerelay.client.PairingRequiredException
import org.upscalerelay.client.ServerCredential

class PairedServersTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { folder.root.resolve("paired-servers.json") }
    private val credential = ServerCredential("first")

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a credential belongs to one host and port and outlives the app`() {
        PairedServers(file).apply {
            remember("server.local", 8590, credential)
            remember("server.local", 9000, ServerCredential("second"))
        }
        val reopened = PairedServers(file)
        assertEquals(credential, reopened.credentialFor("Server.local", 8590))
        assertEquals("second", reopened.credentialFor("server.local", 9000)?.value)
        assertNull(reopened.credentialFor("server.local", 8591))
        assertNull(reopened.credentialFor("other.local", 8590))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `pairing again replaces the credential`() {
        PairedServers(file).remember("server.local", 8590, credential)
        PairedServers(file).remember("server.local", 8590, ServerCredential("new"))
        assertEquals("new", PairedServers(file).credentialFor("server.local", 8590)?.value)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `an unreadable file means pairing again`() {
        file.writeText("""{"server.local:8590":""")
        val servers = PairedServers(file)
        assertNull(servers.credentialFor("server.local", 8590))
        servers.remember("server.local", 8590, credential)
        assertEquals(credential, PairedServers(file).credentialFor("server.local", 8590))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the form is for the server whose address is entered, and replaces only its own error`() {
        val request = PairingRequest("server.local", 8590, "Pair first.")
        val state = RelayUiState(host = "server.local ", port = "8590", pairing = request, error = "Pair first.")
        assertEquals(request, state.pairingHere)
        assertNull(state.errorBesidePairing)
        assertNull(state.copy(error = "Pairing required — ${PairingRequiredException.TEXT}").errorBesidePairing)
        assertEquals("Disk full.", state.copy(error = "Disk full.").errorBesidePairing)

        val elsewhere = state.copy(port = "9000")
        assertNull(elsewhere.pairingHere)
        assertEquals("Pair first.", elsewhere.errorBesidePairing)
    }
}
