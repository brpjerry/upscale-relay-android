package org.upscalerelay.client

import java.io.IOException

/**
 * What a server gave this device when they were paired (PROTOCOL.md §7.1).
 *
 * A secret. It travels only in the Authorization header, and only to the host
 * and port it came from: never in a URL, a log line or an error text. That is
 * why it is a type of its own, whose text says nothing.
 */
data class ServerCredential(val value: String) {
    init {
        // OkHttp quotes the value of a header it refuses, so refuse it here.
        require(isHeaderSafe(value)) { "The server sent an invalid credential." }
    }

    val authorization: String get() = "Bearer $value"

    override fun toString(): String = "ServerCredential"
}

/** Visible ASCII, as every bearer token here is. */
internal fun isHeaderSafe(token: String): Boolean = token.isNotEmpty() && token.all { it in '!'..'~' }

/** The server lets in paired devices only, and takes no credential from this one. */
class PairingRequiredException(serverMessage: String) :
    RelayServerException(CODE, serverMessage, TEXT) {
    companion object {
        const val CODE = "pairing_required"
        const val TEXT = "This server only lets in paired devices."
    }
}

/**
 * Pairs this device with the server at [host]:[port] using the [code] it
 * shows, and returns the credential for it.
 *
 * Throws [RelayServerException] with the server's own words when it refuses
 * the code, [RelayHttpStatusException] with 404 when it has no pairing (the
 * option is off, or the server is older), and another [IOException] when it
 * could not be asked.
 */
suspend fun pairWithServer(host: String, port: Int, code: String, deviceName: String): ServerCredential =
    ControlChannel(host, port, onFailure = {}).use { it.pair(code, deviceName) }
