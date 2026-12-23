package org.upscalerelay.client

import kotlinx.coroutines.flow.StateFlow

/** The part of a relay session that play and pause act on. */
interface PlaybackSession {
    val state: StateFlow<SessionState>

    /** Starts the stream just prepared, held on its first frame if [paused]. */
    fun startServerPlayback(paused: Boolean = false)

    /** Pauses or plays the stream; nothing changes when it already is as asked. */
    fun setPaused(paused: Boolean)
}
