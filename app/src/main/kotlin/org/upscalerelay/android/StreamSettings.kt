package org.upscalerelay.android

import org.upscalerelay.protocol.DisplaySize
import org.upscalerelay.protocol.DisplayTarget

/*
 * The playback settings a relay stream is opened with, and whether the stream
 * on screen still carries the ones chosen now. A setting changed while an
 * open, reconnect or file advance is under way may or may not have been read
 * by it, and until it publishes, the session on screen may be the file being
 * left. So a change is decided only once that work has published its session
 * (RelayViewModel.applyStreamSettings), against what that session was opened
 * with.
 */

/** What a relay open reads from the settings; a change to any of them may restart the stream. */
internal data class StreamSettings(
    val model: String,
    val qualityTier: String,
    val fitMode: String,
    val resizeAlgorithm: String,
    val tenBitVideo: Boolean,
    /** The size it was made to fit. No setting: only a clearly larger player restarts it ([playerOutgrew]). */
    val display: DisplaySize,
)

/** The settings an open made now would read. */
internal val RelayUiState.streamSettings: StreamSettings
    get() = StreamSettings(selectedModel, qualityTier, fitMode, resizeAlgorithm, tenBitVideo, display)

/**
 * What the stream an open that read these settings carries: the model and
 * tier the server resolved them to (an unadvertised choice falls back), as
 * the settings show them once the open has published ([settledChoice]).
 */
internal fun StreamSettings.carrying(chosenModel: String, qualityTier: String): StreamSettings =
    copy(model = chosenModel, qualityTier = qualityTier)

/**
 * A setting once an open that read [read] publishes [resolved], the value it
 * actually used: the server's resolution, unless the user has chosen again
 * while the open ran. That newer choice stays, and the restart that follows
 * the open applies it.
 */
internal fun <T> settledChoice(current: T, read: T, resolved: T): T = if (current == read) resolved else current

/**
 * Whether the relay stream on screen must restart to carry the settings
 * chosen now. [openedWith] is what it was opened with ([carrying]); null when
 * no stream is known to carry any: a restart, reconnect or advance has taken
 * it down and not published another. 10-bit changes restart only a stream they
 * change ([tenBitVideoChangesStream]), judged against the session on screen,
 * which is the published one by the time this is asked.
 */
internal fun RelayUiState.settingsRestartNeeded(openedWith: StreamSettings?, decodesMain10: Boolean): Boolean {
    if (openedWith == null) return true
    val wanted = streamSettings
    return wanted.qualityTier != openedWith.qualityTier ||
        wanted.fitMode != openedWith.fitMode ||
        wanted.resizeAlgorithm != openedWith.resizeAlgorithm ||
        wanted.model != openedWith.model ||
        (wanted.tenBitVideo != openedWith.tenBitVideo && tenBitVideoChangesStream(decodesMain10))
}

/** Whether the stream [openedWith] was made for a clearly smaller player than there is now. */
internal fun RelayUiState.playerOutgrew(openedWith: StreamSettings): Boolean {
    val picture = session?.let { DisplaySize(it.downlinkWidth, it.downlinkHeight) } ?: return false
    return clearlySmaller(openedWith.display, display, picture, cover = fitMode == "cover")
}

/** The screen a video is made for. */
internal data class TargetScreen(val size: DisplaySize, val target: DisplayTarget)

/**
 * The screen a download is made for: this device's at its best, as the player
 * has it in full screen. The file is kept, so a small window, a battery saver
 * or anything else that passes has no say in it, unlike for a stream. Nor has
 * [RelayUiState.display]: until a player was laid out, that is a placeholder.
 */
internal fun RelayUiState.downloadScreen(sdkInt: Int) = TargetScreen(
    checkNotNull(fullScreen) { "The size of this screen is not known yet." },
    displayTargetFor(sourceHdr = null, displayHdr, hdrOutput, sdkInt, powerSave = false),
)

/**
 * What a display of [width] by [height] gives the player in full screen, which
 * is in landscape however the device is held. Null for what is no screen: the
 * server refuses a video for one.
 */
internal fun fullScreenSize(width: Int, height: Int): DisplaySize? =
    if (minOf(width, height) < 2) null else DisplaySize(maxOf(width, height), minOf(width, height))
