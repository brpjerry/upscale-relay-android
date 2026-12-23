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
    private var pausedSinceFileChange = false

    private val stream: PlaybackSession?
        get() = published()?.takeIf { it.state.value.hasStream }

    /**
     * Whether something is there to play or to seek in. If not, a play or
     * pause waits for the stream being made, and so does a seek ([seekLater]).
     */
    val ready: Boolean
        get() = ui.value.directLocalFallback || stream != null

    fun togglePaused() = if (ui.value.paused) play() else pause()

    /** Also counts when already paused: a file change under way then ends paused. */
    fun pause() {
        pausedSinceFileChange = true
        if (!ui.value.paused) apply(paused = true)
    }

    fun play() {
        if (ui.value.paused) apply(paused = false)
    }

    /**
     * A seek with no stream to seek in: the next stream of this video starts
     * there ([nextStart]), and the seek bar shows it until then. Between two
     * files there is no session, so nothing says which file a seek is for or
     * how long that is, and it is dropped.
     */
    fun seekLater(seconds: Double) = ui.update {
        val session = it.session
        it.copy(
            seekPreviewSeconds = null,
            seekTargetSeconds = if (session == null) {
                it.seekTargetSeconds
            } else {
                seconds.coerceIn(0.0, session.durationSeconds ?: Double.MAX_VALUE)
            },
        )
    }

    /** Where the stream being made starts, if the last one stopped at [stoppedAt]. */
    fun nextStart(stoppedAt: Double): Double = ui.value.seekTargetSeconds ?: stoppedAt

    private fun apply(paused: Boolean) {
        ui.update { it.copy(paused = paused) }
        // Pausing is always safe. Playing is not: without a stream, the player
        // may still hold the one a reconnect froze.
        if (paused || ready) pausePlayer(paused)
        stream?.setPaused(paused)
    }

    /** The search for the next or previous file begins. */
    fun fileChangeBegins() {
        pausedSinceFileChange = false
    }

    /**
     * Whether the file found starts paused. A file change plays it even when
     * the one before was paused, unless a pause came after the change began.
     */
    fun pausedForNextFile(): Boolean = ui.value.paused && pausedSinceFileChange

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
}
