package org.upscalerelay.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.upscalerelay.client.PairingRequiredException
import org.upscalerelay.client.ServerCredential
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The credential of every server this tablet is paired with, by host and port.
 *
 * Apart from the settings on purpose: [file] belongs in noBackupFilesDir, and
 * the settings backup the user can export never reads it. A credential handed
 * to another device would let that one in as this one.
 *
 * Reads and writes the disk; not for the main thread.
 */
class PairedServers(private val file: File) {
    private val credentials: MutableMap<String, ServerCredential> by lazy { read().toMutableMap() }

    /** What the server at exactly this address gave, or null if it never did. */
    @Synchronized
    fun credentialFor(host: String, port: Int): ServerCredential? = credentials[key(host, port)]

    /** Throws an [IOException] if it could not be saved; it still counts until the app ends. */
    @Synchronized
    fun remember(host: String, port: Int, credential: ServerCredential) {
        credentials[key(host, port)] = credential
        val text = JsonObject(credentials.mapValues { JsonPrimitive(it.value.value) }).toString()
        // Replaced in one step: a write cut short must not lose the others.
        val next = File(file.path + ".new")
        next.writeText(text)
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** An unreadable file means pairing again, not an app that cannot start. */
    private fun read(): Map<String, ServerCredential> = runCatching {
        Json.parseToJsonElement(file.readText()).jsonObject
            .mapValues { ServerCredential(it.value.jsonPrimitive.content) }
    }.getOrDefault(emptyMap())

    private fun key(host: String, port: Int) = "${host.lowercase()}:$port"
}

/** A server that wants this tablet paired before it lets it in. [message] says so, or what was wrong with the last code. */
data class PairingRequest(
    val host: String,
    val port: Int,
    val message: String,
    val codeRefused: Boolean = false,
)

/** The request of the server whose address is entered now. */
internal val RelayUiState.pairingHere: PairingRequest?
    get() = pairing?.takeIf { it.host == host.trim() && it.port == port.toIntOrNull() }

/** The error to show beside the pairing form, which already says that the server wants a code. */
internal val RelayUiState.errorBesidePairing: String?
    get() = error?.takeUnless { text ->
        // Playback ended by it puts the kind of failure in front of the text.
        pairingHere?.let { text == it.message || text.endsWith(PairingRequiredException.TEXT) } == true
    }

internal const val PAIRING_CODE_DIGITS = 6
