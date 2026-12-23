package org.upscalerelay.android

/**
 * This state after the store reported [value]. The settings come from the
 * store once, at launch. From then on the state owns them and the store
 * follows: a snapshot is only the echo of an earlier save, and copying it back
 * would undo whatever was chosen or typed since. History, recents and progress
 * change only in the store, so they always come from it.
 */
internal fun RelayUiState.withStored(value: AppPreferences): RelayUiState {
    val launched = if (preferencesLoaded) {
        this
    } else {
        withSettings(value).copy(
            destination = TabletDestination.entries.firstOrNull { it.name == value.lastDestination } ?: destination,
        )
    }
    return launched.copy(
        recentLocalUris = value.recentLocalUris,
        recentLocalRootUris = value.recentLocalRootUris,
        playbackProgress = value.playbackPositions,
        preferencesLoaded = true,
    )
}

/** This state with every setting [value] holds: what launch and a backup import apply. */
internal fun RelayUiState.withSettings(value: AppPreferences): RelayUiState = copy(
    host = value.host,
    port = value.port.toString(),
    autoPlayNext = value.autoPlayNext,
    selectedModel = value.model,
    qualityTier = value.qualityTier,
    fitMode = value.fitMode,
    resizeAlgorithm = value.resizeAlgorithm,
    debandEnabled = value.debandEnabled,
    tenBitVideo = value.tenBitVideo,
    hdrOutput = value.hdrOutput,
    cacheMib = value.cacheMib,
    subtitlesEnabled = value.subtitlesEnabled,
    preferredSubtitle = value.preferredSubtitle,
    diagnosticsVisible = value.diagnosticsVisible,
    gesturesEnabled = value.gesturesEnabled,
    librarySort = LibrarySort.entries.firstOrNull { it.name == value.librarySort } ?: LibrarySort.NAME,
    displayResampleSync = value.displayResampleSync,
    interpolationEnabled = value.interpolationEnabled,
    interpolationScaler = value.interpolationScaler,
    backgroundPlayback = value.backgroundPlayback,
    fileLoggingEnabled = value.fileLoggingEnabled,
    playbackHistoryLimit = value.playbackHistoryLimit,
    skipSeconds = value.skipSeconds,
)
