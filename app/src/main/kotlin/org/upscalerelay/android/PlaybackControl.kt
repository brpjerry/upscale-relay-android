package org.upscalerelay.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.upscalerelay.client.PlaybackSession
import org.upscalerelay.client.hasStream

/**
 * Play, pause and seek for a player that may have no stream: the file is
 * still opening, the session is reconnecting, or the next file is on its way.
 *
 * What the user wants is always kept in [RelayUiState.paused]. A stream on
 * screen carries it out at once, and one still being made begins with it
 * ([start]).
 */
internal class PlaybackControl(
    private val ui: MutableStateFlow<RelayUiState>,
    /** The relay session published last, or null while the next one is being made. */
    private val published: () -> PlaybackSession?,
    private val pausePlayer: (Boolean) -> Unit,
) {
    private val stream: PlaybackSession?
        get() = published()?.takeIf { it.state.value.hasStream }

    fun togglePaused() {
        val paused = !ui.value.paused
        ui.update { it.copy(paused = paused) }
        val relay = stream
        // Pausing is always safe. Playing is not: without a stream, the player
        // may still hold the one a reconnect froze.
        if (paused || relay != null || ui.value.directLocalFallback) pausePlayer(paused)
        relay?.setPaused(paused)
    }

    /**
     * Hands a stream just published to the player ([load]) and starts it the
     * way the user wants it by now. Nothing here suspends, so no pause can
     * fall between reading that and acting on it.
     */
    fun start(session: PlaybackSession, load: () -> Unit) {
        val paused = ui.value.paused
        load()
        pausePlayer(paused)
        session.startServerPlayback(paused)
    }

    /** False while no stream can take a seek. The one being made starts where the last one stopped. */
    fun takesSeeks(): Boolean = ui.value.directLocalFallback || stream != null
}

/**
 * Whether the next file starts paused. A file change plays it even when the
 * one before was paused ([pausedBefore]), unless a pause came after the change began.
 */
internal fun pausedForNextFile(pausedNow: Boolean, pausedBefore: Boolean): Boolean = pausedNow && !pausedBefore
