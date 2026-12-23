package org.upscalerelay.android

import org.upscalerelay.protocol.DisplaySize
import kotlin.math.min

/*
 * How large a picture to ask the server for. It makes the stream to fit
 * RelayUiState.display, and that stream then plays in whatever window the
 * player has later: too large costs nothing the user sees, too small is
 * blurred until something else restarts the stream.
 */

/** The kind of window the app is in, as the Activity reports it. */
enum class PlayerWindow {
    FULL_SCREEN,

    /** Beside or above another app: as large as the user made it, and in any shape. */
    MULTI_WINDOW,

    /** A small copy of the player that grows back to its old size. */
    PICTURE_IN_PICTURE,
}

/**
 * The size to ask for once the window measures [measured], [last] being the
 * one asked for until now. A video opened, reconnected or advanced to in
 * Picture-in-Picture is made for the player it grows back to.
 */
internal fun sizeToAskFor(last: DisplaySize, measured: DisplaySize, window: PlayerWindow): DisplaySize =
    if (window == PlayerWindow.PICTURE_IN_PICTURE) last else measured

/**
 * Whether [RelayUiState.display] is the size the player will have. Opening a
 * video asks the Activity to turn to landscape, and in full screen the new
 * size follows; any other window stays as it is.
 */
internal val RelayUiState.playerSizeSettled: Boolean
    get() = playerWindow != PlayerWindow.FULL_SCREEN || display.width > display.height

/**
 * Whether a stream made for [made] is clearly smaller than one made for [now]
 * would be. [picture] has the shape of the stream's picture; one that covers
 * the whole screen ([cover]) takes the display's shape instead.
 */
internal fun clearlySmaller(made: DisplaySize, now: DisplaySize, picture: DisplaySize, cover: Boolean): Boolean {
    if (cover) {
        return now.width > made.width * CLEARLY_LARGER || now.height > made.height * CLEARLY_LARGER
    }
    fun scaleIn(display: DisplaySize) =
        min(display.width.toDouble() / picture.width, display.height.toDouble() / picture.height)
    return scaleIn(now) > scaleIn(made) * CLEARLY_LARGER
}

/** Less than this is hard to see and not worth a reload: system bars, a divider moved a little. */
private const val CLEARLY_LARGER = 1.2
