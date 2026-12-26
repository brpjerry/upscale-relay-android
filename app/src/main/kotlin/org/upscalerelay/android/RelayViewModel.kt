package org.upscalerelay.android

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.upscalerelay.client.ConnectedLibrary
import org.upscalerelay.client.Download
import org.upscalerelay.client.DownloadState
import org.upscalerelay.client.DownloadStorageException
import org.upscalerelay.client.FailureDetail
import org.upscalerelay.client.FailureKind
import org.upscalerelay.client.MediaStalledException
import org.upscalerelay.client.PairingRequiredException
import org.upscalerelay.client.PlaybackEndpoint
import org.upscalerelay.client.PlayerBufferSnapshot
import org.upscalerelay.client.RelayHttpStatusException
import org.upscalerelay.client.RelayServerException
import org.upscalerelay.client.RelaySessionController
import org.upscalerelay.client.SessionState
import org.upscalerelay.client.TeardownUnconfirmedException
import org.upscalerelay.client.TransportStats
import org.upscalerelay.client.UpscaleSettings
import org.upscalerelay.client.classifyFailure
import org.upscalerelay.client.downloadRequest
import org.upscalerelay.client.pairWithServer
import org.upscalerelay.demux.AndroidMediaSource
import org.upscalerelay.demux.LocalDocumentHttpServer
import org.upscalerelay.demux.LocalDocumentBrowser
import org.upscalerelay.demux.LocalDocumentEntry
import org.upscalerelay.player.mpv.ExternalMedia
import org.upscalerelay.player.mpv.MpvMetrics
import org.upscalerelay.player.mpv.MpvPlaybackState
import org.upscalerelay.player.mpv.MpvPlayerEngine
import org.upscalerelay.player.mpv.MpvTrack
import org.upscalerelay.player.mpv.RelayAuxMode
import org.upscalerelay.player.mpv.RelayLoad
import org.upscalerelay.player.mpv.VideoOutput
import org.upscalerelay.protocol.Capabilities
import org.upscalerelay.protocol.ChapterInfo
import org.upscalerelay.protocol.DisplaySize
import org.upscalerelay.protocol.DisplayTarget
import org.upscalerelay.protocol.HighBitDepth
import org.upscalerelay.protocol.LibraryNode
import org.upscalerelay.protocol.SessionInfo
import org.upscalerelay.protocol.SeekProgress
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class RelayViewModel(application: Application) : AndroidViewModel(application) {
    val playerEngine = MpvPlayerEngine(application)
    private val playerReady = CompletableDeferred<Unit>()
    private val mutableUi = MutableStateFlow(RelayUiState())
    val ui: StateFlow<RelayUiState> = mutableUi.asStateFlow()
    private var controller: RelaySessionController? = null
    private var controllerCollectors: Job? = null
    private var metricsJob: Job? = null
    private var seekJob: Job? = null
    private var openingJob: Job? = null
    private var closingJob: Job? = null
    // A failed release barrier must not be bypassed by an automatic retry.
    private var cleanupFailure: Throwable? = null

    // A session the server never acknowledged tearing down, because its
    // control connection was already dead when the teardown was due (a tablet
    // that slept, Wi-Fi that dropped). It cannot be asked any more, but the
    // server releases a session by itself when its connection goes, and says
    // so in /status. No new session is opened until the next connection has
    // had that confirmed (confirmPriorRelease).
    @Volatile
    private var unconfirmedRelease: UnconfirmedRelease? = null

    private class UnconfirmedRelease(
        val sessionId: String,
        val host: String,
        val port: Int,
        // A session opened for a resume (PROTOCOL.md §1.2) is held past the
        // release wait unless the next connection takes it over and tears it
        // down with this. In memory only: a secret, never logged or saved.
        val resumeToken: String? = null,
        // The server that issued the token, when it named itself: the token goes to that one only.
        val serverId: String? = null,
        // How long the server holds the session past the usual release (§1.2).
        val graceMillis: Long = 0,
    )
    private val disposalMutex = Mutex()
    private val loggingMutex = Mutex()
    private val actionConnectMutex = Mutex()
    private val actionErrors = CoroutineExceptionHandler { _, error ->
        AppLog.e(TAG, "playback action failed: ${error.message}")
        mutableUi.update { it.copy(busy = false, seeking = false, reconnecting = null, error = error.message) }
    }
    private var sessionStartedAt: Instant? = null
    private var playerVersions: Map<String, String> = emptyMap()
    private val preferences = AppPreferencesStore(application)

    // Shared with the downloads, which outlive this and need the same credentials.
    private val pairedServers = Downloads.pairedServers(application)
    private val downloads = Downloads.manager(application)

    // Outlives the ViewModel, so a change made just before leaving is still saved.
    private val saves = SaveQueue(CoroutineScope(Dispatchers.IO), ::reportFailedSave)
    private val attachmentCacheRoot = application.cacheDir.resolve("relay-attachments").toPath()
    private var autoConnectAttempted = false
    private var subtitlePreferenceAppliedSession: String? = null
    private var trackDiagnosticsLoggedSession: String? = null
    private var localDocumentServer: LocalDocumentHttpServer? = null
    private var localDocumentUri: String? = null
    private var localTreeUri: Uri? = null
    private var localDirectoryStack: List<Pair<Uri, String>> = emptyList()
    // Provider-order listing of the current local directory; the UI list is
    // re-derived from it whenever the sort preference changes.
    private var localEntriesRaw: List<LocalDocumentEntry> = emptyList()
    private var seekTargetSetAt = 0L
    private var autoAdvanceJob: Job? = null

    // The one quiet connect that follows an event — the browse connection
    // was seen to die, the app came to the foreground, a network appeared.
    // There is no timer and no attempt budget behind it: if it fails nothing
    // is said, and the next thing the user does that needs the server
    // connects on demand (connectionForAction) and reports for itself.
    private var quietConnectJob: Job? = null
    private val connectivityManager =
        application.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    // The cold-start connect that runs behind the cached listing. Like the
    // connect that follows leaving the player (closingJob), nothing shows
    // while it runs; an action that needs the server waits for both in
    // connectionForAction.
    private var backgroundConnectJob: Job? = null
    private var quietRefreshJob: Job? = null

    // The sort changed while a library request was running; the re-sort
    // follows it (refreshServerDirectoryForSort).
    private var sortRefreshPending = false

    // "host:port" the listing on screen came from. A connect to the same
    // server keeps that listing up while it runs; any other server starts
    // from an empty screen.
    private var libraryOrigin: String? = null

    // The message of a connect the user asked for and did not get, while it
    // is the one on screen. It describes a condition, not an event, so the
    // next connect that succeeds takes it down.
    private var connectionError: String? = null

    // Counts every playback the user (or auto-play) starts. A connect may
    // clear the player fields only for playback that is older than itself:
    // an open made while the connect waited — on the network after a wake or
    // at launch — is newer, and the connect must leave its file alone.
    private var playbackRequests = 0L

    // An open is on its first attempt and will reconnect and try again by
    // itself if the control socket turns out to be dead, so the failure
    // collector must not put that first failure on screen.
    private var openRetryPending = false
    private val libraryCacheFile = application.filesDir.resolve("library-cache.json")
    private val inForeground = MutableStateFlow(true)
    private val appInForeground: Boolean get() = inForeground.value

    // A recoverable failure that has not been shown to the user: recovery is
    // either running or waiting for the app to come back to the foreground.
    // It becomes an error banner only once recovery truly gives up, so a
    // tablet that slept long enough to lose the socket retries on wake
    // instead of greeting the user with a prompt.
    private var pendingFailure: FailureDetail? = null

    // Last browsed server-library directory, mirrored from DataStore so the
    // first connect after an app restart can restore it.
    private var persistedLibraryPath: String = ""

    // First-visible item index/offset per browser list (keyed "server:<path>"
    // or "local:<name>"), so leaving for the player and coming back — or
    // reconnecting — lands on the same spot instead of the top.
    private val listScrollPositions = mutableMapOf<String, Pair<Int, Int>>()

    fun savedListScroll(key: String): Pair<Int, Int> = listScrollPositions[key] ?: (0 to 0)

    fun saveListScroll(key: String, index: Int, offset: Int) {
        listScrollPositions[key] = index to offset
    }

    // Phase 5: discovery, automatic reconnect/resume, and playback watchdogs.
    private val discovery = ServerDiscovery(application)
    private var reconnectJob: Job? = null
    private var restartJob: Job? = null

    /** Applies a settings change to the stream once any open in flight has published its session (applyStreamSettings). */
    private var settingsJob: Job? = null
    private var resizeJob: Job? = null

    /**
     * What the relay stream on screen was opened with (StreamSettings.carrying);
     * null from the moment a restart, reconnect or advance takes it down until
     * one publishes the next, and while no relay stream plays.
     */
    private var streamOpenedWith: StreamSettings? = null

    private val playback = PlaybackControl(
        ui = mutableUi,
        published = { controller?.takeIf { streamOpenedWith != null } },
        pausePlayer = { playerEngine.setPaused(it) },
    )

    private var reconnectExhausted = false
    private var activeOrigin: PlaybackOrigin? = null
    private val networkEpoch = MutableStateFlow(0L)
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null
    private var resumeCount = 0
    private var lastReceivedBytes = 0L
    private var lastReceiveChangeAt = 0L
    private var lastPausedForCache = false
    private var lastDriftResyncAt = 0L
    private var lastHdrReloadAt = 0L
    private var powerSaveReceiver: BroadcastReceiver? = null
    private var rebufferTimestamps: List<Long> = emptyList()
    private var metricsStartedAt = 0L
    private var playbackPositions: Map<String, PlaybackProgress> = emptyMap()
    private var lastProgressSaveAt = 0L
    // When "previous" last restarted the file; a second press soon after means
    // the previous file (see resolveChapterStep).
    private var lastFileRestartPressAt = 0L
    private var decoderDropsWindow: Pair<Long, Long> = 0L to 0L
    private var warningDismissed = false

    private sealed interface PlaybackOrigin {
        /** [scope] is the server's history scope (serverHistoryScope) when it opened. */
        data class ServerFile(val path: String, val scope: String) : PlaybackOrigin
        data class LocalDocument(val uriValue: String) : PlaybackOrigin

        /** A finished download. Its watch history is the server video's. */
        data class Downloaded(val download: Download) : PlaybackOrigin
    }

    private fun progressKey(origin: PlaybackOrigin): String = when (origin) {
        is PlaybackOrigin.ServerFile -> serverHistoryKey(origin.scope, origin.path)
        is PlaybackOrigin.LocalDocument -> "local:${origin.uriValue}"
        is PlaybackOrigin.Downloaded -> origin.download.historyKey
    }

    // Every server's recents (history keys); the UI gets the current server's.
    private var recentServerKeys: List<String> = emptyList()

    // The "host:port" the saved history scope was recorded for.
    private var historyScopeOrigin = ""

    /**
     * Makes [scope] the server whose history and recents the UI shows, and
     * remembers it for [origin] so the next cold start shows it before the
     * connect has confirmed the server.
     */
    private fun adoptHistoryScope(origin: String, scope: String) {
        val changed = mutableUi.value.historyScope != scope
        if (changed) {
            mutableUi.update {
                it.copy(historyScope = scope, recentPaths = recentPathsIn(scope))
            }
        }
        if (changed || historyScopeOrigin != origin) {
            historyScopeOrigin = origin
            persist { preferences.setHistoryScope(origin, scope) }
        }
    }

    private fun recentPathsIn(scope: String): List<String> =
        recentServerKeys.mapNotNull { serverHistoryPath(it, scope) }

    // Phase 5.5: system media integration.
    private var mediaSession: MediaSession? = null
    private var focusRequest: AudioFocusRequest? = null
    private val audioFocus = AudioFocus(
        request = ::requestAudioFocus,
        abandon = ::abandonAudioFocus,
        playing = { !mutableUi.value.paused },
        mayResume = { appInForeground },
        setPaused = { paused -> if (paused) pauseForSystem() else resumeForSystem() },
    )

    /** Headphones unplugged or a headset gone: the sound would go on from the speakers. */
    private var noisyReceiver: BroadcastReceiver? = null
    private var publishedMetadataKey: String? = null
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            inForeground.value = true
            // The media controls work again.
            updateMediaSession(mutableUi.value.mpvMetrics)
            // In case it could not start before, for example without Wi-Fi.
            discovery.start()
            restartIfPlayerGrew()
            resumeDownloads()
            // Sleeping kills the control socket. Whatever died while we were
            // away is re-made here — playback first, then the browse
            // connection. (When the failure is detected only after wake, the
            // failure collector routes into the same two calls.)
            if (!resumePendingPlayback("app foregrounded") &&
                !reconnectQuietly("app foregrounded")
            ) {
                // The connection survived, but the server's files may have
                // changed while the app was away.
                refreshLibraryQuietly()
            }
        }

        override fun onStop(owner: LifecycleOwner) {
            inForeground.value = false
            // Nothing plays out of sight: leaving the app or turning the
            // screen off pauses (Picture-in-Picture is in sight).
            // That goes for a video still opening or reconnecting too, and for
            // one another app's sound has paused: none may start playing
            // behind another app. A local file waits for the connection
            // before it has a playingPath.
            if (mutableUi.value.playingPath != null || openingJob?.isActive == true) {
                setPaused(true)
            }
        }
    }
    private val bridgeControls = object : PlaybackBridge.Controls {
        override fun togglePlayPause() {
            viewModelScope.launch(actionErrors) { inSight { togglePaused() } }
        }

        override fun playbackSeekBy(seconds: Double) {
            viewModelScope.launch(actionErrors) { inSight { runPlaybackCatching { seekRelative(seconds) } } }
        }

        override fun stopPlayback() {
            viewModelScope.launch(actionErrors) { runPlaybackCatching { closePlayback() } }
        }
    }

    private var metricsTickCount = 0L
    private val diagnosticsFile = DiagnosticsFile(application.filesDir.resolve("phase4-latest.json")) { error ->
        AppLog.w(TAG, "the diagnostics file is not being written: ${error.message}")
    }

    init {
        playerEngine.logSink = { level, line ->
            // mpv lines already reach logcat inside the engine.
            AppLog.fileOnly(if (level <= 20) 'E' else if (level <= 30) 'W' else 'I', "mpv", line)
        }
        playerEngine.cachedSeekCompletedListener = ::refreshAfterCachedSeek
        viewModelScope.launch(actionErrors) {
            try {
                withContext(Dispatchers.IO) { playerEngine.initialize() }
                playerVersions = playerEngine.versionInfo()
                playerReady.complete(Unit)
            } catch (error: Throwable) {
                playerReady.completeExceptionally(error)
                throw error
            }
        }
        viewModelScope.launch(actionErrors) {
            playerEngine.state.collectLatest { state ->
                if (state == MpvPlaybackState.PLAYING) controller?.markRendering()
                if (state == MpvPlaybackState.ENDED) {
                    // mpv fires END_FILE for a true end-of-file *and* for a
                    // downlink that dies mid-file (e.g. the server dropping
                    // while the tablet sleeps). Only a genuine EOF near the
                    // duration may pin the entry at 100%; a mid-file END_FILE
                    // must keep the real position maybeSaveProgress last
                    // recorded, and the reconnect path takes it from there.
                    // A file advance stops the file being left after
                    // activeOrigin has moved on to the next one.
                    val reconnecting = reconnectJob?.isActive == true ||
                        restartJob?.isActive == true || autoAdvanceJob?.isActive == true
                    val duration = mutableUi.value.session?.durationSeconds
                        ?: mutableUi.value.mpvMetrics.durationSeconds
                    val position = mutableUi.value.mpvMetrics.positionSeconds
                    val atEnd = duration > 0 && position >= duration - RESUME_END_WINDOW_SECONDS
                    // Leaving the player stops mpv too; that is never the
                    // file reaching its end.
                    val leaving = mutableUi.value.playingPath == null
                    if (!reconnecting && !leaving && atEnd) {
                        AppLog.i(TAG, "playback ended (natural EOS)")
                        // A completed playthrough keeps a 100% entry (position
                        // == duration); resume ignores it, so the next open
                        // still starts from the beginning.
                        activeOrigin?.let { origin ->
                            persist {
                                preferences.setPlaybackPosition(progressKey(origin), duration, duration)
                            }
                        }
                    } else {
                        AppLog.i(
                            TAG,
                            "playback ended without EOS (pos=%.1f dur=%.1f reconnecting=%b); keeping saved progress"
                                .format(position, duration, reconnecting),
                        )
                        if (!reconnecting && !leaving && !atEnd && mutableUi.value.playingDownload != null) {
                            // No connection failed, so nothing else ends this or says why.
                            mutableUi.update { it.copy(error = "The video stopped because its file could not be read.") }
                            closePlayback()
                        }
                    }
                }
                mutableUi.value = mutableUi.value.copy(playerState = state)
                if (state == MpvPlaybackState.ENDED) maybeAutoAdvance()
            }
        }
        val connectivity = connectivityManager
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networkEpoch.update { it + 1 }
                // A session being resumed tries again now rather than after
                // its backoff: the network it lacked is back.
                controller?.networkAvailable()
                // A restored network is the moment to re-make whatever its
                // absence broke: Wi-Fi often re-associates seconds after the
                // wake-triggered connect has already failed.
                viewModelScope.launch(actionErrors) {
                    discovery.start()
                    resumeDownloads()
                    if (!resumePendingPlayback("network available")) {
                        reconnectQuietly("network available")
                    }
                }
            }
        }
        runPlaybackCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
            .onSuccess { connectivityCallback = networkCallback }
        // The battery saver turns the panel's HDR boost off, so HDR videos go
        // back to SDR while it is on (displayTargetFor).
        val power = application.getSystemService(Context.POWER_SERVICE) as PowerManager
        mutableUi.update { it.copy(powerSave = power.isPowerSaveMode) }
        val powerSaveChanged = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val powerSave = power.isPowerSaveMode
                if (powerSave == mutableUi.value.powerSave) return
                AppLog.i(TAG, "battery saver ${if (powerSave) "on" else "off"}")
                mutableUi.update { it.copy(powerSave = powerSave) }
                reloadIfHdrStale()
            }
        }
        runPlaybackCatching {
            ContextCompat.registerReceiver(
                application,
                powerSaveChanged,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onSuccess { powerSaveReceiver = powerSaveChanged }
        viewModelScope.launch(actionErrors) {
            playerEngine.presentedOutput.collect { output -> mutableUi.update { it.copy(videoOutput = output) } }
        }
        discovery.start()
        viewModelScope.launch(actionErrors) {
            downloads.load()
            downloads.downloads.collect { list -> mutableUi.update { it.copy(downloads = list) } }
        }
        PlaybackBridge.controls = bridgeControls
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        viewModelScope.launch(actionErrors) {
            discovery.servers.collectLatest { servers ->
                mutableUi.update { it.copy(discoveredServers = servers) }
            }
        }
        viewModelScope.launch(actionErrors) {
            preferences.values.collectLatest { value ->
                // Still render settings and the initialization error if native
                // startup failed; a failed player must not strand the splash.
                runPlaybackCatching { playerReady.await() }
                val firstLoad = !mutableUi.value.preferencesLoaded
                // Read before the first frame is drawn, so the list the user
                // left is what the app opens on rather than a connect screen.
                val cachedLibrary = if (firstLoad) {
                    readLibraryCache("${value.host.trim()}:${value.port}")
                } else {
                    null
                }
                if (cachedLibrary != null) libraryOrigin = cachedLibrary.origin
                recentServerKeys = value.recentServerKeys
                if (firstLoad) historyScopeOrigin = value.historyScopeOrigin
                // At launch the saved scope stands in for the server's
                // identity until the connect confirms it.
                val launchOrigin = "${value.host.trim()}:${value.port}"
                val launchScope = value.historyScope.takeIf {
                    it.isNotEmpty() && value.historyScopeOrigin == launchOrigin
                } ?: serverHistoryScope(null, value.host, value.port)
                mutableUi.update { state ->
                    val scope = if (firstLoad) launchScope else state.historyScope
                    state.withStored(value).copy(
                        currentDirectory = cachedLibrary?.directory ?: state.currentDirectory,
                        directoryStack = cachedLibrary?.stack ?: state.directoryStack,
                        directoryCursorStack = cachedLibrary?.stack?.map { null }
                            ?: state.directoryCursorStack,
                        libraryRoot = cachedLibrary?.let { it.stack.firstOrNull() ?: it.directory }
                            ?: state.libraryRoot,
                        historyScope = scope,
                        recentPaths = recentPathsIn(scope),
                    )
                }
                playbackPositions = value.playbackPositions
                persistedLibraryPath = value.lastLibraryPath
                if (firstLoad) {
                    applyRestoredSettings()
                } else if (mutableUi.value.fileLoggingEnabled && !AppLog.active) {
                    // A log that stopped on a write error starts again once
                    // storage takes writes, which this stored change shows.
                    syncFileLogging(true, reopening = true)
                }
                if (firstLoad && !autoConnectAttempted) {
                    autoConnectAttempted = true
                    // Opening the app is asking for the library: connect
                    // without being told to, and without a word if the
                    // server is not there — the Connect button says so when
                    // it is pressed.
                    connect(visible = false)
                }
            }
        }
        viewModelScope.launch(actionErrors) {
            // Identity, not equality: listings are replaced wholesale, and a
            // deep compare of two large trees on every metrics tick is waste.
            ui.map { it.currentDirectory to it.directoryStack }
                .distinctUntilChanged { old, new -> old.first === new.first && old.second === new.second }
                .collectLatest { (directory, stack) ->
                    val origin = libraryOrigin
                    if (directory == null || origin == null) return@collectLatest
                    delay(LIBRARY_CACHE_WRITE_DELAY_MILLIS)
                    writeLibraryCache(LibrarySnapshot(origin, directory, stack))
                }
        }
    }

    private suspend fun readLibraryCache(origin: String): LibrarySnapshot? =
        withContext(Dispatchers.IO) {
            runPlaybackCatching { LibraryCacheCodec.decode(libraryCacheFile.readText()) }.getOrNull()
        }?.takeIf { it.origin == origin }

    private suspend fun writeLibraryCache(snapshot: LibrarySnapshot) {
        withContext(Dispatchers.IO) {
            runPlaybackCatching {
                val text = LibraryCacheCodec.encode(snapshot)
                if (text == null) {
                    libraryCacheFile.delete()
                } else {
                    val pending = File(libraryCacheFile.path + ".tmp")
                    pending.writeText(text)
                    if (!pending.renameTo(libraryCacheFile)) {
                        libraryCacheFile.delete()
                        pending.renameTo(libraryCacheFile)
                    }
                }
            }
        }
    }

    fun setHost(value: String) {
        mutableUi.value = mutableUi.value.copy(host = value)
        persist { preferences.setHost(value) }
    }

    fun setPort(value: String) {
        val filtered = value.filter(Char::isDigit)
        mutableUi.value = mutableUi.value.copy(port = filtered)
        filtered.toIntOrNull()?.takeIf { it in 1..65535 }?.let { port ->
            persist { preferences.setPort(port) }
        }
    }

    fun selectDestination(value: TabletDestination) {
        mutableUi.value = mutableUi.value.copy(destination = value)
        persist { preferences.setLastDestination(value.name) }
    }

    fun setDisplayResampleSync(value: Boolean) {
        mutableUi.value = mutableUi.value.copy(displayResampleSync = value)
        applyVideoSyncPreferences()
        persist { preferences.setDisplayResampleSync(value) }
    }

    fun setInterpolationEnabled(value: Boolean) {
        mutableUi.value = mutableUi.value.copy(interpolationEnabled = value)
        applyVideoSyncPreferences()
        persist { preferences.setInterpolationEnabled(value) }
    }

    fun setInterpolationScaler(value: String) {
        if (value !in MpvPlayerEngine.INTERPOLATION_SCALERS) return
        mutableUi.value = mutableUi.value.copy(interpolationScaler = value)
        applyVideoSyncPreferences()
        persist { preferences.setInterpolationScaler(value) }
    }

    fun setFileLoggingEnabled(value: Boolean) {
        mutableUi.value = mutableUi.value.copy(fileLoggingEnabled = value)
        persist { preferences.setFileLoggingEnabled(value) }
        syncFileLogging(value)
    }

    /**
     * Starts/stops the Documents log to match the preference (idempotent).
     * [reopening] is an attempt nobody asked for: if it fails, the next one
     * may work, and no error screen covers the video over it.
     */
    private fun syncFileLogging(enabled: Boolean, reopening: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO + actionErrors) {
            loggingMutex.withLock {
                if (enabled == mutableUi.value.fileLoggingEnabled) configureFileLogging(enabled, reopening)
            }
        }
    }

    private fun configureFileLogging(enabled: Boolean, reopening: Boolean) {
        if (enabled == AppLog.active) {
            mutableUi.update { it.copy(fileLoggingEnabled = enabled, logFileName = AppLog.currentFileName) }
            return
        }
        if (!enabled) {
            AppLog.i(TAG, "file logging disabled")
            AppLog.attach(null)
            mutableUi.update { it.copy(fileLoggingEnabled = false, logFileName = null) }
            return
        }
        val logger = FileLogger.start(getApplication())
        AppLog.attach(logger)
        if (logger == null) {
            if (reopening) return
            mutableUi.update {
                it.copy(
                    fileLoggingEnabled = false,
                    logFileName = null,
                    error = "Unable to create the log file in Documents.",
                )
            }
            persist { preferences.setFileLoggingEnabled(false) }
            return
        }
        val app = getApplication<Application>()
        val version = runPlaybackCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        }.getOrNull() ?: "unknown"
        AppLog.i(TAG, "=== Upscale Relay $version · file logging enabled ===")
        AppLog.i(TAG, "device=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT}")
        AppLog.i(TAG, "fingerprint=${Build.FINGERPRINT}")
        AppLog.i(TAG, "mpv=${playerVersions["mpv"]} ffmpeg=${playerVersions["ffmpeg"]}")
        mutableUi.update { it.copy(fileLoggingEnabled = true, logFileName = logger.displayName) }
    }

    /** Hands settings read from the store or a backup to the logger and the player. */
    private fun applyRestoredSettings() {
        val state = mutableUi.value
        syncFileLogging(state.fileLoggingEnabled)
        playerEngine.setDeband(state.debandEnabled)
        playerEngine.setCacheSize(state.cacheMib * MIB)
        applyVideoSyncPreferences()
    }

    private fun applyVideoSyncPreferences() {
        val state = mutableUi.value
        playerEngine.setVideoSyncPreferences(
            displayResample = state.displayResampleSync,
            interpolation = state.interpolationEnabled,
            scaler = state.interpolationScaler,
        )
    }

    fun setAutoPlayNext(value: Boolean) {
        mutableUi.value = mutableUi.value.copy(autoPlayNext = value)
        persist { preferences.setAutoPlayNext(value) }
    }

    /** Connect to a server discovered over mDNS; manual entry stays untouched. */
    fun connectTo(server: DiscoveredServer) {
        if (mutableUi.value.busy) return
        mutableUi.value = mutableUi.value.copy(host = server.host, port = server.port.toString())
        persist {
            preferences.setHost(server.host)
            preferences.setPort(server.port)
        }
        connect()
    }

    fun dismissPerformanceWarning() {
        warningDismissed = true
        mutableUi.update { it.copy(performanceWarning = null) }
    }

    /** The window's size, whenever it changes. The Activity reports the kind of window first. */
    fun updateDisplaySize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val state = mutableUi.value
        val size = sizeToAskFor(state.display, DisplaySize(width, height), state.playerWindow)
        if (size == state.display) return
        mutableUi.update { it.copy(display = size) }
        restartIfPlayerGrew()
    }

    /** The size of the whole display, as it is held now. */
    fun updateFullScreenSize(width: Int, height: Int) {
        val size = fullScreenSize(width, height) ?: return
        mutableUi.update { it.copy(fullScreen = size) }
    }

    fun updatePlayerWindow(value: PlayerWindow) {
        mutableUi.update { it.copy(playerWindow = value) }
    }

    /**
     * Replaces a stream made for a clearly smaller window (split screen) once
     * the player has kept its new size for a moment: not at every step while
     * the user drags the divider. A size is no reason to start a stream that
     * failed or ended, though.
     */
    private fun restartIfPlayerGrew() {
        resizeJob?.cancel()
        if (mutableUi.value.playingPath == null) return
        resizeJob = viewModelScope.launch(actionErrors) {
            delay(PLAYER_RESIZE_SETTLE_MILLIS)
            awaitOpens(restarts = true)
            // An interrupted connection first settles whether the stream stays.
            controller?.resuming?.first { !it }
            // Out of sight the new stream would wait for a Surface, and the
            // sound with it. onStart asks again.
            if (!appInForeground || closingJob?.isActive == true) return@launch
            val state = mutableUi.value
            if (state.playsWithoutRelay || !playback.ready || state.playerState == MpvPlaybackState.ENDED) return@launch
            val origin = activeOrigin ?: return@launch
            if (streamOpenedWith?.let(state::playerOutgrew) != true) return@launch
            restartActiveSession(origin, "a larger player", "Loading a larger picture")
        }
    }

    /** What the Activity's display can show as HDR, read by MainActivity whenever it may have changed. */
    fun updateDisplayHdr(value: DisplayHdr) {
        if (value == mutableUi.value.displayHdr) return
        AppLog.i(TAG, "display ${if (value.hdr) "shows HDR, peak ${value.peakNits ?: "unknown"} nits" else "is SDR"}")
        mutableUi.update { it.copy(displayHdr = value) }
        reloadIfHdrStale()
    }

    fun setQualityTier(value: String) {
        if (value in RelaySessionController.ANDROID_HEVC_TIERS) {
            val changed = mutableUi.value.qualityTier != value
            mutableUi.value = mutableUi.value.copy(qualityTier = value)
            persist { preferences.setQualityTier(value) }
            if (changed) applyStreamSettings()
        }
    }

    fun setFitMode(value: String) {
        if (value in RelaySessionController.FIT_MODES) {
            val changed = mutableUi.value.fitMode != value
            mutableUi.value = mutableUi.value.copy(fitMode = value)
            persist { preferences.setFitMode(value) }
            if (changed) applyStreamSettings()
        }
    }

    fun setResizeAlgorithm(value: String) {
        val advertised = mutableUi.value.capabilities?.resizeAlgorithms.orEmpty()
        if (value.isNotEmpty() && advertised.isNotEmpty() && value !in advertised) return
        val changed = mutableUi.value.resizeAlgorithm != value
        mutableUi.value = mutableUi.value.copy(resizeAlgorithm = value)
        persist { preferences.setResizeAlgorithm(value) }
        if (changed) applyStreamSettings()
    }

    fun setDebandEnabled(value: Boolean) {
        mutableUi.value = mutableUi.value.copy(debandEnabled = value)
        playerEngine.setDeband(value)
        persist { preferences.setDebandEnabled(value) }
    }

    /** "Use 10 bit video": every video at 10 bits, not only HDR; restarts only a stream it changes. */
    fun setTenBitVideo(value: Boolean) {
        val changed = mutableUi.value.tenBitVideo != value
        mutableUi.value = mutableUi.value.copy(tenBitVideo = value)
        persist { preferences.setTenBitVideo(value) }
        if (changed) applyStreamSettings()
    }

    /**
     * "Show HDR videos in HDR": an HDR video playing switches at its current
     * position.
     */
    fun setHdrOutput(value: Boolean) {
        mutableUi.update { it.copy(hdrOutput = value) }
        persist { preferences.setHdrOutput(value) }
        reloadIfHdrStale()
    }

    /**
     * "Cache size": mpv's cache, which the server keeps filled (PROTOCOL.md
     * §5). No restart: mpv resizes as it plays, and the server's buffer
     * target follows at the next buffer report.
     */
    fun setCacheMib(value: Int) {
        val mib = validCacheMib(value)
        if (mutableUi.value.cacheMib == mib) return
        mutableUi.update { it.copy(cacheMib = mib) }
        playerEngine.setCacheSize(mib * MIB)
        persist { preferences.setCacheMib(mib) }
    }

    fun setModel(value: String) {
        val advertised = mutableUi.value.capabilities?.models.orEmpty().map { it.name }
        if (advertised.isNotEmpty() && value !in advertised) return
        val changed = mutableUi.value.selectedModel != value
        mutableUi.value = mutableUi.value.copy(selectedModel = value)
        persist { preferences.setModel(value) }
        if (changed) applyStreamSettings()
    }

    fun setSubtitlesEnabled(value: Boolean) {
        mutableUi.value = mutableUi.value.copy(subtitlesEnabled = value)
        persist { preferences.setSubtitlesEnabled(value) }
        if (mutableUi.value.endpoint != null) {
            val subtitles = mutableUi.value.tracks.filter { it.type == MpvTrack.Type.SUBTITLE }
            val preferred = subtitles.firstOrNull {
                it.preferenceKey == mutableUi.value.preferredSubtitle
            } ?: subtitles.firstOrNull()
            playerEngine.selectSubtitleTrack(if (value) preferred?.id else null)
        }
    }

    fun setDiagnosticsVisible(value: Boolean) {
        mutableUi.value = mutableUi.value.copy(diagnosticsVisible = value)
        persist { preferences.setDiagnosticsVisible(value) }
    }

    fun setGesturesEnabled(value: Boolean) {
        mutableUi.value = mutableUi.value.copy(gesturesEnabled = value)
        persist { preferences.setGesturesEnabled(value) }
    }

    /**
     * Long-press action: toggles the file between fully watched (100%) and
     * unwatched (0%). Files never played have no duration on record; equal
     * sentinel values still render as 100% and sit below the resume threshold,
     * and real values take over the next time the file plays.
     */
    fun markWatched(key: String) {
        val existing = playbackPositions[key]
        val duration = existing?.durationSeconds?.takeIf { it > 0 } ?: 1.0
        val target = if (isWatched(key)) 0.0 else duration
        persist { preferences.setPlaybackPosition(key, target, duration) }
    }

    /**
     * Whether the saved progress for a key reads as fully watched, so the
     * watched toggle, the percentage on the card, and auto-advance all agree
     * on what "finished" means.
     */
    private fun isWatched(key: String): Boolean = playbackPositions[key].isWatched

    /** Filename offered to the create-document picker for a backup. */
    fun suggestedBackupFileName(): String = BackupCodec.suggestedFileName(Instant.now())

    /** Writes every saved setting and the watch history to the chosen file. */
    fun exportData(target: Uri) {
        viewModelScope.launch(actionErrors) {
            mutableUi.update { it.copy(backupStatus = null) }
            runPlaybackCatching {
                val snapshot = saves.inOrder { preferences.snapshot() }
                val text = BackupCodec.encode(snapshot, appVersionName(), Instant.now())
                withContext(Dispatchers.IO) {
                    val stream = getApplication<Application>().contentResolver
                        .openOutputStream(target, "wt")
                        ?: throw IOException("The chosen location could not be opened for writing.")
                    stream.use { it.write(text.toByteArray()) }
                }
                snapshot
            }.onSuccess { snapshot ->
                AppLog.i(TAG, "exported backup (${snapshot.playbackPositions.size} history entries)")
                mutableUi.update {
                    it.copy(
                        backupStatus = BackupStatus(
                            "Exported the settings and ${snapshot.playbackPositions.size} " +
                                "watch-history ${entryWord(snapshot.playbackPositions.size)}.",
                        ),
                    )
                }
            }.onFailure { error ->
                AppLog.e(TAG, "backup export failed: ${error.message}")
                mutableUi.update {
                    it.copy(
                        backupStatus = BackupStatus(
                            error.message ?: "Could not write the backup file.",
                            failed = true,
                        ),
                    )
                }
            }
        }
    }

    /** Restores a backup file over the saved settings and watch history. */
    fun importData(source: Uri) {
        viewModelScope.launch(actionErrors) {
            mutableUi.update { it.copy(backupStatus = null) }
            runPlaybackCatching {
                val text = withContext(Dispatchers.IO) {
                    val stream = getApplication<Application>().contentResolver.openInputStream(source)
                        ?: throw IOException("The chosen file could not be opened.")
                    // Bounded by hand: InputStream.readNBytes is API 33 and
                    // readBytes() would happily pull in a multi-gigabyte pick.
                    stream.use { input ->
                        val collected = ByteArrayOutputStream()
                        val chunk = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(chunk)
                            if (read < 0) break
                            require(collected.size() + read <= BackupCodec.MAX_BYTES) {
                                "That file is too large to be a backup."
                            }
                            collected.write(chunk, 0, read)
                        }
                        String(collected.toByteArray(), Charsets.UTF_8)
                    }
                }
                saves.inOrder {
                    preferences.importAll(BackupCodec.decode(text, preferences.snapshot()))
                    // As the store holds them now, which is what the next launch reads.
                    preferences.snapshot()
                }
            }.onSuccess { restored ->
                AppLog.i(TAG, "imported backup (${restored.playbackPositions.size} history entries)")
                mutableUi.update {
                    it.withSettings(restored).copy(
                        backupStatus = BackupStatus(
                            "Restored the settings and ${restored.playbackPositions.size} " +
                                "watch-history ${entryWord(restored.playbackPositions.size)}. " +
                                "Reconnect to apply the server details.",
                        ),
                    )
                }
                applyRestoredSettings()
            }.onFailure { error ->
                AppLog.e(TAG, "backup import failed: ${error.message}")
                mutableUi.update {
                    it.copy(
                        backupStatus = BackupStatus(
                            error.message ?: "Could not read the backup file.",
                            failed = true,
                        ),
                    )
                }
            }
        }
    }

    fun dismissBackupStatus() {
        mutableUi.update { it.copy(backupStatus = null) }
    }

    private fun entryWord(count: Int) = if (count == 1) "entry" else "entries"

    private fun appVersionName(): String {
        val app = getApplication<Application>()
        return runPlaybackCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        }.getOrNull() ?: "unknown"
    }

    fun setPlaybackHistoryLimit(value: Int) {
        val limit = value.coerceIn(1, MAX_POSITIONS_LIMIT)
        mutableUi.update { it.copy(playbackHistoryLimit = limit) }
        // Excess entries are trimmed lazily: decode caps at the limit, and the
        // next position save persists the trimmed list.
        persist { preferences.setPlaybackHistoryLimit(limit) }
    }

    fun setSkipSeconds(value: Int) {
        val seconds = value.coerceIn(1, MAX_SKIP_SECONDS)
        mutableUi.update { it.copy(skipSeconds = seconds) }
        persist { preferences.setSkipSeconds(seconds) }
    }

    /**
     * Seeks forward (+1) or back (-1) by the configured skip amount (default
     * 1:25, e.g. past an opening). Shared by the player buttons, keyboard and
     * media-session controls.
     */
    fun skip(direction: Int) {
        if (direction == 0) return
        val seconds = mutableUi.value.skipSeconds.toDouble()
        seekRelative(if (direction > 0) seconds else -seconds)
    }

    fun setLibrarySort(value: LibrarySort) {
        if (mutableUi.value.librarySort == value) return
        mutableUi.update { it.copy(librarySort = value) }
        mutableUi.update { it.copy(localEntries = sortedLocalEntries(localEntriesRaw)) }
        persist { preferences.setLibrarySort(value.name) }
        refreshServerDirectoryForSort()
    }

    /**
     * The GET /library sort key for the current preference, or null when the
     * server predates sorting (its default name order applies).
     */
    private fun serverSortParam(): String? {
        val keys = mutableUi.value.capabilities?.librarySortKeys.orEmpty()
        val wanted = when (mutableUi.value.librarySort) {
            LibrarySort.NAME -> "name"
            LibrarySort.DATE -> "mtime"
        }
        return wanted.takeIf { it in keys }
    }

    private fun sortedLocalEntries(entries: List<LocalDocumentEntry>): List<LocalDocumentEntry> =
        when (mutableUi.value.librarySort) {
            LibrarySort.NAME -> entries.sortedWith(
                compareByDescending<LocalDocumentEntry> { it.isDirectory }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
            )
            LibrarySort.DATE -> entries.sortedWith(
                compareByDescending<LocalDocumentEntry> { it.isDirectory }
                    .thenByDescending { it.lastModifiedMillis ?: 0L }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
            )
        }

    /**
     * Re-fetches the open server directory, and every listing above it that
     * Up returns to, in the newly selected order.
     *
     * A cursor is an offset into one ordering; replayed under another, the
     * server answers with a wrong page, not an error. So nothing listed under
     * the old sort may page again: its cursors go at once, and the refreshed
     * chain brings new ones. Until it lands, Up shows the old listings.
     */
    private fun refreshServerDirectoryForSort() {
        val path = mutableUi.value.currentDirectory?.path ?: return
        if (mutableUi.value.capabilities?.hasLibrary != true || serverSortParam() == null) return
        mutableUi.update {
            it.copy(libraryNextCursor = null, directoryCursorStack = it.directoryCursorStack.map { null })
        }
        if (mutableUi.value.libraryLoading) {
            // libraryAction runs one request at a time; this one follows.
            sortRefreshPending = true
            return
        }
        libraryAction("Could not re-sort the library") { active ->
            val sort = serverSortParam()
            val root = active.fetchLibraryPage("", sort = sort)
            val restored = restoreServerDirectory(
                active = active,
                root = RestoredLibrary(root.directory, emptyList(), emptyList(), root.nextCursor),
                path = path,
                minimumChildren = 0,
            ) ?: throw IOException("the listing of '$path' could not be fetched")
            if (active !== controller || serverSortParam() != sort) return@libraryAction
            mutableUi.update { state ->
                // Up stays usable while this runs: show the directory the
                // user is standing in, never put them back down.
                val view = restored.truncatedTo(state.currentDirectory?.path ?: path)
                if (view.directory.path != state.currentDirectory?.path) return@update state
                state.copy(
                    libraryRoot = view.stack.firstOrNull() ?: view.directory,
                    currentDirectory = view.directory,
                    directoryStack = view.stack,
                    directoryCursorStack = view.cursorStack,
                    libraryNextCursor = view.nextCursor,
                    selectedLibraryNode = null,
                )
            }
        }
    }

    /**
     * One library request made for a user action. This is where the wait for
     * a connect that has been running behind the list finally shows: the
     * action raises the loading overlay, lets the connect finish, and only
     * then asks the server. The flag is owned here from start to finish so a
     * controller swapped mid-request cannot leave it set.
     */
    private fun libraryAction(
        failurePrefix: String,
        request: suspend (RelaySessionController) -> Unit,
    ) {
        if (mutableUi.value.libraryLoading) return
        mutableUi.update { it.copy(libraryLoading = true, error = null) }
        viewModelScope.launch(actionErrors) {
            try {
                // A failed connect has already said why.
                var active = connectionForAction() ?: return@launch
                var result = runPlaybackCatching { request(active) }
                if (result.isFailure && active === controller) {
                    // Most often a connection that died while the tablet
                    // slept and had not been noticed. That is ours to fix,
                    // not the user's to read about: reconnect and ask again.
                    AppLog.i(TAG, "library request failed (${result.exceptionOrNull()?.message}); retrying on a fresh connection")
                    active = reconnectForAction() ?: return@launch
                    result = runPlaybackCatching { request(active) }
                }
                result.onFailure { error ->
                    if (active === controller) reportLibraryError("$failurePrefix: ${error.message}")
                }
            } finally {
                mutableUi.update { it.copy(libraryLoading = false) }
                if (sortRefreshPending) {
                    sortRefreshPending = false
                    refreshServerDirectoryForSort()
                }
            }
        }
    }

    /**
     * The live control connection for a user action. Connects that happen on
     * their own never block the screen, so the action that actually needs the
     * server is where the wait lands: it lets a connect already in flight
     * finish, and makes one attempt of its own when there is still nothing to
     * talk to. Returns null — with the reason in `error` — when the server
     * cannot be reached.
     *
     * One at a time: a library request and an open that waited for the same
     * close share the connection the first of them makes.
     *
     * Never call this from closingJob or backgroundConnectJob themselves.
     */
    private suspend fun connectionForAction(): RelaySessionController? = actionConnectMutex.withLock {
        closingJob?.join()
        backgroundConnectJob?.join()
        quietConnectJob?.join()
        controller?.takeIf { it.state.value == SessionState.BROWSING }?.let { return@withLock it }
        val host = mutableUi.value.host.trim()
        val port = mutableUi.value.port.toIntOrNull()
        if (host.isBlank() || port == null || port !in 1..65535) {
            mutableUi.update { it.copy(error = "Enter a valid host and port.") }
            return@withLock null
        }
        connectInternal(host, port, visible = false, resetPlayback = false)
        controller?.takeIf { it.state.value == SessionState.BROWSING }
    }

    /**
     * Replaces a connection that just failed a user's request with a fresh
     * one, so the request can be made again before anything is reported.
     * Returns null — with the reason in `error` — when the server cannot be
     * reached.
     */
    private suspend fun reconnectForAction(): RelaySessionController? {
        quietConnectJob?.cancelAndJoin()
        val host = mutableUi.value.host.trim()
        val port = mutableUi.value.port.toIntOrNull() ?: return null
        connectInternal(host, port, visible = false, resetPlayback = false)
        return controller?.takeIf { it.state.value == SessionState.BROWSING }
    }

    /**
     * Brings the open directory up to date without showing anything: the
     * listing on screen stays usable and is swapped for the server's current
     * one when it arrives. Used when the app returns to the foreground with
     * its connection intact.
     */
    private fun refreshLibraryQuietly() {
        val state = mutableUi.value
        val directory = state.currentDirectory ?: return
        val active = controller?.takeIf { it.state.value == SessionState.BROWSING } ?: return
        if (state.playingPath != null || state.busy || state.libraryLoading) return
        if (state.capabilities?.hasLibrary != true) return
        if (quietRefreshJob?.isActive == true || closingJob?.isActive == true ||
            backgroundConnectJob?.isActive == true || openingJob?.isActive == true
        ) {
            return
        }
        quietRefreshJob = viewModelScope.launch(actionErrors) {
            val (fresh, cursor) = runPlaybackCatching {
                val first = active.fetchLibraryPage(directory.path, sort = serverSortParam())
                pageInChildren(active, first.directory, first.nextCursor, directory.children.size)
            }.getOrElse { error ->
                AppLog.i(TAG, "quiet library refresh failed: ${error.message}")
                // Usually a socket that died while the tablet slept and has
                // not been noticed yet; the reconnect refreshes the listing.
                if (active === controller) {
                    reconnectQuietly("library refresh failed", connectionKnownDead = true)
                }
                return@launch
            }
            mutableUi.update { current ->
                // Only if the user is still looking at the listing this
                // replaces, and nothing they started is in flight.
                if (active !== controller || current.currentDirectory !== directory ||
                    current.libraryLoading || current.busy
                ) {
                    current
                } else {
                    current.copy(
                        currentDirectory = fresh,
                        libraryRoot = if (fresh.path.isEmpty()) fresh else current.libraryRoot,
                        libraryNextCursor = cursor,
                        selectedLibraryNode = current.selectedLibraryNode?.takeIf { selected ->
                            fresh.children.any { it.path == selected.path }
                        },
                    )
                }
            }
        }
    }

    /**
     * Pages [directory] forward until it holds at least [wanted] children, so
     * a refreshed listing is as long as the one it replaces and the scroll
     * position still exists in it.
     */
    private suspend fun pageInChildren(
        active: RelaySessionController,
        directory: LibraryNode,
        cursor: String?,
        wanted: Int,
    ): Pair<LibraryNode, String?> {
        var current = directory
        var nextCursor = cursor
        var extraPages = 0
        while (nextCursor != null && current.children.size < wanted &&
            extraPages < RESTORE_MAX_EXTRA_PAGES
        ) {
            val more = active.fetchLibraryPage(current.path, nextCursor, sort = serverSortParam())
            current = current.copy(
                children = (current.children + more.directory.children).distinctBy { it.path },
            )
            nextCursor = more.nextCursor
            extraPages += 1
        }
        return current to nextCursor
    }

    /** Clears the recents of the server on screen. */
    fun clearRecents() {
        val scope = mutableUi.value.historyScope
        persist { preferences.clearRecents(scope) }
    }

    fun dismissError() {
        mutableUi.value = mutableUi.value.copy(error = null)
    }

    fun connect() = connect(visible = true)

    /**
     * [visible] is false only for the connect the app makes when it opens,
     * behind the cached listing or the connect panel; a connect the user
     * asked for always shows that it is working.
     */
    private fun connect(visible: Boolean) {
        if (mutableUi.value.busy || openingJob?.isActive == true || closingJob?.isActive == true) return
        cleanupFailure = null
        pendingFailure = null
        val host = mutableUi.value.host.trim()
        val port = mutableUi.value.port.toIntOrNull()
        if (host.isBlank() || port == null || port !in 1..65535) {
            if (visible) mutableUi.value = mutableUi.value.copy(error = "Enter a valid host and port.")
            return
        }
        if (visible) mutableUi.update { it.copy(busy = true, error = null) }
        val inFlight = backgroundConnectJob
        val quietConnect = quietConnectJob
        val job = viewModelScope.launch(actionErrors) {
            // Two connects must not interleave on one controller slot.
            quietConnect?.cancelAndJoin()
            inFlight?.join()
            connectInternal(host, port, quiet = !visible, visible = visible)
        }
        if (visible) openingJob = job else backgroundConnectJob = job
    }

    /**
     * Pairs with the server that asked for it, then connects. A refused code
     * leaves the request standing with the server's words. [code] is a secret
     * while it lasts: never log it or keep it in the state.
     */
    fun pair(code: String) {
        val request = mutableUi.value.pairingHere ?: return
        if (mutableUi.value.busy || openingJob?.isActive == true || closingJob?.isActive == true) return
        cleanupFailure = null
        pendingFailure = null
        mutableUi.update { it.copy(busy = true, error = null) }
        val inFlight = backgroundConnectJob
        val quietConnect = quietConnectJob
        openingJob = viewModelScope.launch(actionErrors) {
            // Their failure would end the loading state or take the form away.
            quietConnect?.cancelAndJoin()
            inFlight?.join()
            runPlaybackCatching { pairWithServer(request.host, request.port, code, deviceName()) }
                .onSuccess { credential ->
                    AppLog.i(TAG, "paired with ${request.host}:${request.port}")
                    withContext(Dispatchers.IO) {
                        runPlaybackCatching { pairedServers.remember(request.host, request.port, credential) }
                    }.onFailure { error -> reportFailedSave(error, first = true) }
                }
                .onFailure { error ->
                    // No pairing there any more: it lets everyone in.
                    if ((error as? RelayHttpStatusException)?.status == 404) return@onFailure
                    AppLog.i(TAG, "pairing with ${request.host}:${request.port} failed: ${classifyFailure(error)}")
                    val message = when {
                        error is RelayServerException -> error.serverMessage
                        error is RelayHttpStatusException || !classifyFailure(error).recoverable -> error.message
                        else -> null
                    } ?: "Could not reach the server at ${request.host}:${request.port}."
                    mutableUi.update {
                        it.copy(busy = false, pairing = request.copy(message = message, codeRefused = true))
                    }
                    return@launch
                }
            connectInternal(request.host, request.port)
        }
    }

    /** What the server's owner sees in its list of paired devices. */
    private fun deviceName(): String =
        Settings.Global.getString(getApplication<Application>().contentResolver, Settings.Global.DEVICE_NAME)
            ?.takeIf(String::isNotBlank) ?: Build.MODEL

    private suspend fun newController(host: String, port: Int): RelaySessionController {
        val credential = withContext(Dispatchers.IO) { pairedServers.credentialFor(host, port) }
        return RelaySessionController(host, port, attachmentCacheRoot, credential)
    }

    /** Has the screens where a server is chosen ask for its code. */
    private suspend fun askToPair(host: String, port: Int): PairingRequest {
        val paired = withContext(Dispatchers.IO) { pairedServers.credentialFor(host, port) } != null
        val request = PairingRequest(
            host,
            port,
            message = if (paired) {
                "This server no longer accepts this tablet. Pair it again."
            } else {
                PairingRequiredException.TEXT
            },
        )
        mutableUi.update { it.copy(pairing = request) }
        return request
    }

    /**
     * Opens a fresh control connection.
     *
     * When the library on screen already belongs to this server it stays
     * there, usable, for the whole connect, and is replaced in one step by
     * the server's current listing of the same directory — so a reconnect
     * never empties the screen. Only a different server starts from nothing.
     *
     * [quiet] belongs to the connects the app makes on its own: a failure
     * there is not news the user needs, so nothing is reported — whatever the
     * user does next that needs the server connects again and speaks for
     * itself. [visible] raises the shell's loading overlay
     * and is for connects the user asked for. [resetPlayback] is off for
     * callers that manage the player fields themselves, because a file may
     * already be opening on top of a connect that runs in the background.
     * Even when it is on, playback started after this connect began is left
     * alone (see playbackRequests).
     */
    private suspend fun connectInternal(
        host: String,
        port: Int,
        quiet: Boolean = false,
        visible: Boolean = true,
        resetPlayback: Boolean = true,
    ) {
        val playbackAtStart = playbackRequests
        playerReady.await()
        cleanupFailure?.let { throw it }
        val origin = "$host:$port"
        if (visible) mutableUi.update { it.copy(busy = true) }
        // OkHttp's WebSocket close path may touch the socket synchronously.
        // Retrying therefore must not dispose the previous controller on the
        // Android main thread.
        withContext(Dispatchers.IO) { disposeController() }
        awaitNetwork()
        val shown = mutableUi.value.currentDirectory
        val keepLibrary = shown != null && libraryOrigin == origin
        // The directory to re-open on the fresh connection (exiting a video
        // and reconnects both come through here). With nothing on screen
        // (first connect after an app restart) the persisted last-browsed
        // path takes its place.
        val previousDirectoryPath = shown?.path ?: persistedLibraryPath
        // The player belongs to whichever started last. An open that began
        // while this connect waited is waiting on it in turn, and gets this
        // connection when it is done; clearing its file would drop the open.
        val clearPlayer = resetPlayback && playbackRequests == playbackAtStart
        if (resetPlayback && !clearPlayer) AppLog.i(TAG, "connect leaves the newer open's player in place")
        mutableUi.update { state ->
            // A user-initiated connect clears the banner; a quiet retry leaves
            // it, since the message on screen may be one no reconnect answers.
            var next = state.copy(error = if (quiet) state.error else null)
            if (clearPlayer) {
                next = next.copy(
                    endpoint = null,
                    session = null,
                    playingPath = null,
                    paused = false,
                    seeking = false,
                    seekPreviewSeconds = null,
                    seekTargetSeconds = null,
                )
            }
            if (!keepLibrary) {
                next = next.copy(
                    currentDirectory = null,
                    capabilities = null,
                    libraryRoot = null,
                    libraryNextCursor = null,
                    directoryCursorStack = emptyList(),
                    selectedLibraryNode = null,
                )
            }
            next
        }
        AppLog.i(TAG, "connect $host:$port display=${mutableUi.value.display.width}x${mutableUi.value.display.height} keepLibrary=$keepLibrary")
        val next = newController(host, port)
        controller = next
        collectController(next)
        val rootSort = when (mutableUi.value.librarySort) {
            LibrarySort.NAME -> "name"
            LibrarySort.DATE -> "mtime"
        }
        try {
            runPlaybackCatching { next.connect(mutableUi.value.display, rootSort) }
                .onSuccess { connected ->
                    AppLog.i(
                        TAG,
                        "server auxiliary capabilities muxed=${connected.capabilities.muxedAuxTracks} " +
                            "attachmentCache=${connected.capabilities.attachmentCacheVersion}",
                    )
                    val selectedModel = mutableUi.value.selectedModel.takeIf { selected ->
                        connected.capabilities.models.any { it.name == selected }
                    } ?: connected.capabilities.phaseOneModel
                    val androidQualities = connected.capabilities.qualityOptions
                        .filter { it.androidSupported && it.id in RelaySessionController.ANDROID_HEVC_TIERS }
                    val selectedQuality = mutableUi.value.qualityTier.takeIf { selected ->
                        androidQualities.any { it.id == selected }
                    } ?: androidQualities.firstOrNull()?.id ?: "lossless-hevc"
                    // Capabilities first: the restore below sorts by what the
                    // server advertises.
                    mutableUi.update {
                        it.copy(
                            capabilities = connected.capabilities,
                            pairing = null,
                            selectedModel = selectedModel,
                            qualityTier = selectedQuality,
                        )
                    }
                    persist {
                        preferences.setModel(selectedModel)
                        preferences.setQualityTier(selectedQuality)
                    }
                    val rootView =
                        RestoredLibrary(connected.root, emptyList(), emptyList(), connected.nextCursor)
                    val restored = if (connected.capabilities.hasLibrary) {
                        restoreServerDirectory(
                            active = next,
                            root = rootView,
                            path = previousDirectoryPath,
                            // At least as long as the listing it replaces.
                            minimumChildren = if (keepLibrary) shown?.children?.size ?: 0 else 0,
                        ) ?: rootView
                    } else {
                        rootView
                    }
                    if (next === controller) {
                        libraryOrigin = origin
                        adoptHistoryScope(origin, serverHistoryScope(connected.capabilities.serverId, host, port))
                        // Reachable again: the banner that said otherwise goes.
                        val stale = connectionError
                        connectionError = null
                        if (stale != null) {
                            mutableUi.update { if (it.error == stale) it.copy(error = null) else it }
                        }
                        mutableUi.update { state ->
                            // "Up" stays usable behind a background connect.
                            val view = if (keepLibrary) {
                                restored.truncatedTo(state.currentDirectory?.path ?: previousDirectoryPath)
                            } else {
                                restored
                            }
                            state.copy(
                                libraryRoot = view.stack.firstOrNull() ?: view.directory,
                                currentDirectory = view.directory,
                                directoryStack = view.stack,
                                directoryCursorStack = view.cursorStack,
                                libraryNextCursor = view.nextCursor,
                                selectedLibraryNode = state.selectedLibraryNode?.takeIf { selected ->
                                    keepLibrary && view.directory.children.any { it.path == selected.path }
                                },
                            )
                        }
                        pendingFailure = null
                        // A download may have been waiting for this server.
                        resumeDownloads()
                    }
                }
                .onFailure { error ->
                    AppLog.i(TAG, "connect to $origin failed: ${error.message}")
                    // Asked for even when the connect was quiet: nothing here
                    // works until the tablet is paired.
                    val pairing = if (classifyFailure(error) == FailureKind.PAIRING_REQUIRED) {
                        askToPair(host, port)
                    } else {
                        mutableUi.update { it.copy(pairing = null) }
                        null
                    }
                    if (!quiet) {
                        // A server that is simply not there gets a sentence,
                        // not a socket exception; a server that answered and
                        // refused keeps its own words.
                        val message = when {
                            pairing != null -> pairing.message
                            classifyFailure(error).recoverable -> "Could not reach the server at $origin."
                            else -> error.message
                        }
                        connectionError = message
                        message?.let(::reportLibraryError)
                    }
                }
        } finally {
            if (visible) mutableUi.update { it.copy(busy = false) }
        }
    }

    /**
     * Re-opens [path] on a fresh connection, walking each path segment against
     * the current library so the Up chain gets current listings. Returns null
     * when any segment fails (the layout changed on the server); the caller
     * shows the root listing instead.
     */
    private suspend fun restoreServerDirectory(
        active: RelaySessionController,
        root: RestoredLibrary,
        path: String,
        minimumChildren: Int,
    ): RestoredLibrary? = runPlaybackCatching {
        var parent = root.directory
        var parentCursor = root.nextCursor
        val stack = mutableListOf<LibraryNode>()
        val cursors = mutableListOf<String?>()
        var currentPath = ""
        if (path.isNotEmpty()) {
            for (segment in path.split('/')) {
                currentPath = if (currentPath.isEmpty()) segment else "$currentPath/$segment"
                val page = active.fetchLibraryPage(currentPath, sort = serverSortParam())
                stack += parent
                cursors += parentCursor
                parent = page.directory
                parentCursor = page.nextCursor
            }
        }
        // Page in enough children that the remembered scroll position exists
        // again; LazyListState clamps if the list still ends up shorter than
        // before.
        val wanted = maxOf(savedListScroll("server:$path").first + 1, minimumChildren)
        val (directory, cursor) = pageInChildren(active, parent, parentCursor, wanted)
        RestoredLibrary(directory, stack.toList(), cursors.toList(), cursor)
    }.getOrElse { error ->
        AppLog.i(TAG, "library restore of '$path' fell back to root: ${error.message}")
        null
    }

    fun openDirectory(directory: LibraryNode) {
        if (directory.type != LibraryNode.Type.DIRECTORY) return
        // Up stays usable while the child loads. If the user has gone
        // elsewhere by the time it arrives, the late listing must not carry
        // them back down (or record the wrong parent).
        val from = mutableUi.value.currentDirectory?.path ?: return
        libraryAction("Could not load ${directory.name}") { active ->
            val page = active.fetchLibraryPage(directory.path, sort = serverSortParam())
            if (active !== controller) return@libraryAction
            // Read here, not before the request: a connect that finished
            // first has replaced the listing this was tapped in with a fresh
            // one of the same directory.
            val state = mutableUi.value
            val current = state.currentDirectory?.takeIf { it.path == from } ?: return@libraryAction
            mutableUi.value = state.copy(
                currentDirectory = page.directory,
                directoryStack = state.directoryStack + current,
                directoryCursorStack = state.directoryCursorStack + state.libraryNextCursor,
                libraryNextCursor = page.nextCursor,
                selectedLibraryNode = null,
            )
            persist { preferences.setLastLibraryPath(page.directory.path) }
        }
    }

    fun loadMoreLibrary() {
        if (mutableUi.value.libraryNextCursor == null) return
        val path = mutableUi.value.currentDirectory?.path ?: return
        libraryAction("Could not load more files") { active ->
            val state = mutableUi.value
            val directory = state.currentDirectory?.takeIf { it.path == path } ?: return@libraryAction
            val cursor = state.libraryNextCursor ?: return@libraryAction
            val page = active.fetchLibraryPage(directory.path, cursor, sort = serverSortParam())
            if (active !== controller || mutableUi.value.currentDirectory !== directory) {
                return@libraryAction
            }
            val merged = directory.copy(
                children = (directory.children + page.directory.children).distinctBy { it.path },
            )
            mutableUi.update {
                it.copy(
                    currentDirectory = merged,
                    libraryRoot = if (directory.path.isEmpty()) merged else it.libraryRoot,
                    libraryNextCursor = page.nextCursor,
                )
            }
        }
    }

    /**
     * A library request that failed twice — the second time on a connection
     * made for it — is a failure the user asked to hear about. Not over a
     * download they have opened since: that one needs no server.
     */
    private fun reportLibraryError(message: String) {
        mutableUi.update { if (it.playingDownload == null) it.copy(error = message) else it }
    }

    fun selectLibraryNode(node: LibraryNode) {
        mutableUi.value = mutableUi.value.copy(selectedLibraryNode = node)
    }

    /** Compact windows show detail full-screen; Back clears the selection. */
    fun clearLibrarySelection() {
        mutableUi.value = mutableUi.value.copy(selectedLibraryNode = null)
    }

    fun upDirectory() {
        val stack = mutableUi.value.directoryStack
        if (stack.isEmpty()) return
        mutableUi.value = mutableUi.value.copy(
            currentDirectory = stack.last(),
            directoryStack = stack.dropLast(1),
            libraryNextCursor = mutableUi.value.directoryCursorStack.lastOrNull(),
            directoryCursorStack = mutableUi.value.directoryCursorStack.dropLast(1),
            selectedLibraryNode = null,
        )
        persist { preferences.setLastLibraryPath(stack.last().path) }
    }

    fun openRecent(path: String) {
        // No connection needed up front: opening a file connects on demand.
        if (path.isNotBlank()) openFile(LibraryNode(
            type = LibraryNode.Type.FILE,
            name = path.substringAfterLast('/'),
            path = path,
        ))
    }

    fun openRecentLocal(uri: String) = openLocalDocument(uri)

    fun openLocalTree(uriValue: String) {
        if (mutableUi.value.busy) return
        viewModelScope.launch(actionErrors) {
            mutableUi.value = mutableUi.value.copy(busy = true, error = null)
            runPlaybackCatching {
                withContext(Dispatchers.IO) {
                    val tree = uriValue.toUri()
                    val root = LocalDocumentBrowser.rootDocumentUri(tree)
                    val name = LocalDocumentBrowser.displayName(getApplication(), root)
                    Triple(tree, root, name) to LocalDocumentBrowser.children(getApplication(), tree, root)
                }
            }.onSuccess { (rootInfo, entries) ->
                val (tree, root, name) = rootInfo
                localTreeUri = tree
                localDirectoryStack = listOf(root to name)
                localEntriesRaw = entries
                mutableUi.value = mutableUi.value.copy(
                    busy = false,
                    localDirectoryName = name,
                    localEntries = sortedLocalEntries(entries),
                    localCanGoUp = false,
                )
                persist { preferences.addRecentLocalRootUri(uriValue) }
            }.onFailure { error ->
                mutableUi.value = mutableUi.value.copy(
                    busy = false,
                    error = error.message ?: "Unable to open the selected folder.",
                )
            }
        }
    }

    fun openLocalEntry(entry: LocalDocumentEntry) {
        if (!entry.isDirectory) {
            openLocalDocument(entry.uri)
            return
        }
        val tree = localTreeUri ?: return
        viewModelScope.launch(actionErrors) {
            mutableUi.value = mutableUi.value.copy(busy = true, error = null)
            runPlaybackCatching {
                withContext(Dispatchers.IO) {
                    LocalDocumentBrowser.children(getApplication(), tree, entry.uri.toUri())
                }
            }.onSuccess { entries ->
                localDirectoryStack = localDirectoryStack + (entry.uri.toUri() to entry.name)
                localEntriesRaw = entries
                mutableUi.value = mutableUi.value.copy(
                    busy = false,
                    localDirectoryName = entry.name,
                    localEntries = sortedLocalEntries(entries),
                    localCanGoUp = true,
                )
            }.onFailure { error ->
                mutableUi.value = mutableUi.value.copy(
                    busy = false,
                    error = error.message ?: "Unable to open the selected folder.",
                )
            }
        }
    }

    fun upLocalDirectory() {
        val tree = localTreeUri ?: return
        if (localDirectoryStack.size <= 1 || mutableUi.value.busy) return
        val nextStack = localDirectoryStack.dropLast(1)
        val (directory, name) = nextStack.last()
        viewModelScope.launch(actionErrors) {
            mutableUi.value = mutableUi.value.copy(busy = true, error = null)
            runPlaybackCatching {
                withContext(Dispatchers.IO) {
                    LocalDocumentBrowser.children(getApplication(), tree, directory)
                }
            }.onSuccess { entries ->
                localDirectoryStack = nextStack
                localEntriesRaw = entries
                mutableUi.value = mutableUi.value.copy(
                    busy = false,
                    localDirectoryName = name,
                    localEntries = sortedLocalEntries(entries),
                    localCanGoUp = nextStack.size > 1,
                )
            }.onFailure { error ->
                mutableUi.value = mutableUi.value.copy(
                    busy = false,
                    error = error.message ?: "Unable to open the parent folder.",
                )
            }
        }
    }

    fun openLocalDocument(uriValue: String) {
        if (mutableUi.value.busy) return
        playbackRequests += 1
        openingJob = viewModelScope.launch(actionErrors) {
            mutableUi.update { it.copy(busy = true, error = null, paused = false) }
            val currentController = connectionForAction()
            if (currentController == null || mutableUi.value.capabilities == null) {
                mutableUi.value = mutableUi.value.copy(
                    busy = false,
                    error = mutableUi.value.error ?: "Unable to connect to the upscale server.",
                )
                return@launch
            }
            mutableUi.value = mutableUi.value.copy(
                busy = true,
                error = null,
                playingPath = uriValue,
                localPlayback = true,
                directLocalFallback = false,
                playingDownload = null,
                seekPreviewSeconds = null,
                seekTargetSeconds = null,
            )
            var bridge: LocalDocumentHttpServer? = null
            var pendingSource: AndroidMediaSource? = null
            var read: StreamSettings? = null
            try {
                runPlaybackCatching {
                    val settled = awaitPlayerSize()
                    read = settled.streamSettings
                    val (source, localBridge) = withContext(Dispatchers.IO) {
                        val uri = uriValue.toUri()
                        val source = AndroidMediaSource.open(getApplication(), uri).also { pendingSource = it }
                        try {
                            val localBridge = LocalDocumentHttpServer(getApplication(), uri)
                            bridge = localBridge // publish ownership before IO dispatcher returns
                            source to localBridge
                        } catch (error: Throwable) {
                            source.close()
                            throw error
                        }
                    }
                    confirmPriorRelease(currentController)
                    val endpoint = currentController.prepareLocalPlayback(
                        source = source,
                        originalMediaUrl = localBridge.url,
                        settings = upscaleSettings(settled),
                        bufferTargetMillis = cacheTargetEstimateMillis(
                            settled.cacheMib, settled.capabilities, settled.qualityTier,
                        ),
                    )
                    pendingSource = null // controller now owns the source
                    val (resumed, start) = applyResumePoint(currentController, endpoint, "local:$uriValue")
                    Triple(resumed, start, source.videoInfo.name)
                }.onSuccess { (endpoint, start, displayName) ->
                    AppLog.i(TAG, "opened local file '$displayName' session=${endpoint.session.sessionId} model=${endpoint.model} skippedByBounds=${endpoint.session.modelSkippedByBounds} source=${endpoint.session.sourceSize ?: "unread"} tier=${endpoint.qualityTier} out=${endpoint.session.downlinkWidth}x${endpoint.session.downlinkHeight} picture=${endpoint.session.pictureDiagnostics()} epoch=${endpoint.session.epoch}")
                    withContext(Dispatchers.IO) { localDocumentServer?.close() }
                    localDocumentServer = bridge
                    bridge = null
                    localDocumentUri = uriValue
                    activeOrigin = PlaybackOrigin.LocalDocument(uriValue)
                    warningDismissed = false
                    reconnectExhausted = false
                    sessionStartedAt = Instant.now()
                    val opened = checkNotNull(read)
                    streamOpenedWith = opened.carrying(endpoint.model, endpoint.qualityTier)
                    // A model chosen while this opened stays, and is saved
                    // already; the settings restart waiting on this applies it.
                    val adoptModel = mutableUi.value.selectedModel == opened.model
                    mutableUi.value = mutableUi.value.copy(
                        busy = false,
                        error = null,
                        endpoint = endpoint.localUrl,
                        session = endpoint.session,
                        playingPath = displayName,
                        seekTargetSeconds = startTarget(start),
                        selectedModel = settledChoice(mutableUi.value.selectedModel, opened.model, endpoint.model),
                        sessionDescription =
                            "${endpoint.modelDescription()} · ${endpoint.qualityTier} · " +
                                "${endpoint.session.downlinkWidth}×${endpoint.session.downlinkHeight}",
                    )
                    subtitlePreferenceAppliedSession = null
                    persist {
                        if (adoptModel) preferences.setModel(endpoint.model)
                        preferences.addRecentLocalUri(uriValue)
                    }
                    startStream(currentController, endpoint)
                }.onFailure { error ->
                    val fallbackBridge = bridge
                    withContext(Dispatchers.IO) { localDocumentServer?.close() }
                    localDocumentServer = fallbackBridge
                    bridge = null
                    localDocumentUri = uriValue.takeIf { fallbackBridge != null }
                    mutableUi.value = mutableUi.value.copy(
                        busy = false,
                        error = error.message ?: "Unable to start local playback.",
                        playingPath = if (fallbackBridge != null) uriValue else null,
                        localPlayback = fallbackBridge != null,
                        directLocalFallback = false,
                    )
                    if (fallbackBridge != null) {
                        persist { preferences.addRecentLocalUri(uriValue) }
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    try { bridge?.close() } finally { pendingSource?.close() }
                }
            }
        }
    }

    fun openFile(file: LibraryNode) {
        if (file.type != LibraryNode.Type.FILE || mutableUi.value.busy) return
        playbackRequests += 1
        openingJob = viewModelScope.launch(actionErrors) {
            mutableUi.value = mutableUi.value.copy(
                busy = true,
                error = null,
                playingPath = file.path,
                playingDownload = null,
                paused = false,
                seekPreviewSeconds = null,
                seekTargetSeconds = null,
            )
            runPlaybackCatching {
                // The player is already up with its "Preparing" overlay, so a
                // connect still running behind the library is waited out
                // there.
                var currentController = checkNotNull(connectionForAction()) {
                    mutableUi.value.error ?: "Unable to connect to the upscale server."
                }
                // Connected: the scope is now the server's own.
                val origin = PlaybackOrigin.ServerFile(file.path, mutableUi.value.historyScope)
                val settled = awaitPlayerSize()
                suspend fun prepare(active: RelaySessionController): PlaybackEndpoint {
                    confirmPriorRelease(active)
                    return active.preparePlayback(
                        path = file.path,
                        settings = upscaleSettings(settled),
                        bufferTargetMillis = cacheTargetEstimateMillis(
                            settled.cacheMib, settled.capabilities, settled.qualityTier,
                        ),
                    )
                }
                openRetryPending = true
                val first = runPlaybackCatching { prepare(currentController) }
                val endpoint = first.getOrElse { error ->
                    // A control socket that died unnoticed (the tablet slept)
                    // fails the open the moment it is used. The server is
                    // still there, so reconnect and open again rather than
                    // showing a connection error over a reachable server.
                    if (currentController.failure.value?.kind?.recoverable != true) {
                        openRetryPending = false
                        throw error
                    }
                    AppLog.i(TAG, "open failed on a dead connection (${error.message}); reconnecting once")
                    // Replacing the controller retires its failure collector,
                    // so the flag can drop once that is done.
                    val fresh = reconnectForAction()
                    openRetryPending = false
                    currentController = checkNotNull(fresh) {
                        mutableUi.value.error ?: "Unable to connect to the upscale server."
                    }
                    prepare(currentController)
                }
                openRetryPending = false
                val (resumed, start) = applyResumePoint(currentController, endpoint, progressKey(origin))
                OpenedServerFile(resumed, start, currentController, origin, settled.streamSettings)
            }
                .onSuccess { (endpoint, start, currentController, origin, read) ->
                    AppLog.i(TAG, "opened server file '${file.path.substringAfterLast('/')}' session=${endpoint.session.sessionId} model=${endpoint.model} skippedByBounds=${endpoint.session.modelSkippedByBounds} tier=${endpoint.qualityTier} out=${endpoint.session.downlinkWidth}x${endpoint.session.downlinkHeight} picture=${endpoint.session.pictureDiagnostics()} epoch=${endpoint.session.epoch}")
                    activeOrigin = origin
                    warningDismissed = false
                    reconnectExhausted = false
                    sessionStartedAt = Instant.now()
                    streamOpenedWith = read.carrying(endpoint.model, endpoint.qualityTier)
                    // A model chosen while this opened stays, and is saved
                    // already; the settings restart waiting on this applies it.
                    val adoptModel = mutableUi.value.selectedModel == read.model
                    mutableUi.value = mutableUi.value.copy(
                        busy = false,
                        error = null,
                        endpoint = endpoint.localUrl,
                        session = endpoint.session,
                        seekTargetSeconds = startTarget(start),
                        selectedModel = settledChoice(mutableUi.value.selectedModel, read.model, endpoint.model),
                        sessionDescription =
                            "${endpoint.modelDescription()} · ${endpoint.qualityTier} · " +
                                "${endpoint.session.downlinkWidth}×${endpoint.session.downlinkHeight}",
                    )
                    subtitlePreferenceAppliedSession = null
                    persist {
                        if (adoptModel) preferences.setModel(endpoint.model)
                        preferences.addRecent(progressKey(origin))
                    }
                    startStream(currentController, endpoint)
                }
                .onFailure { error ->
                    mutableUi.value = mutableUi.value.copy(
                        busy = false,
                        error = error.message,
                        playingPath = null,
                    )
                }
        }.also { job -> job.invokeOnCompletion { openRetryPending = false } }
    }

    /**
     * Setting playingPath asks the Activity to enter sensor landscape. Waits
     * for the recreated Compose surface to report its real pixels before the
     * server output size is negotiated.
     */
    private suspend fun awaitPlayerSize(): RelayUiState {
        val settled = withTimeoutOrNull(5_000) { ui.first { it.playerSizeSettled } }
        return checkNotNull(settled) { "Timed out waiting for the landscape player surface." }
    }

    /** The play button, Space, K and the notification. A video still opening or reconnecting begins as asked. */
    fun togglePaused() {
        if (mutableUi.value.playingPath != null) setPaused(!mutableUi.value.paused)
    }

    private fun setPaused(paused: Boolean) {
        // The latest wish stands: getting the audio focus back must not undo it.
        audioFocus.keepAsIs()
        // A stream that began paused did not take the audio focus, and another
        // app may have taken it since. A stream still being made takes it when
        // it starts (takeAudioFocusOrPause).
        if (!paused && mediaSession != null && playback.ready && !audioFocus.take()) {
            reportRefusedAudio()
            return
        }
        // Play right after coming back, before the metrics loop has looked.
        if (!paused && mutableUi.value.paused && playback.ready) restorePausedPosition(beforePlaying = true)
        runPlaybackCatching { if (paused) playback.pause() else playback.play() }
            .onFailure { error -> mutableUi.update { it.copy(error = error.message) } }
        // A pause can correct the position (PausedPosition): a skip or a
        // reconnect before the next metrics tick has to start from that.
        if (paused && playback.ready) mutableUi.update { it.copy(mpvMetrics = playerEngine.snapshot()) }
        // No metrics tick runs during a reconnect to turn the notification's button.
        updateMediaSession(mutableUi.value.mpvMetrics)
    }

    /** Plays a relay stream just published, or holds it on its first frame if it was paused while it was made. */
    private fun startStream(active: RelaySessionController, endpoint: PlaybackEndpoint) {
        takeAudioFocusOrPause()
        playerEngine.setPanscan(0.0)
        playback.start(active) { loadRelayEndpoint(endpoint) }
        startMetrics(active)
    }

    fun cycleAudioTrack() {
        val tracks = mutableUi.value.tracks.filter { it.type == MpvTrack.Type.AUDIO }
        if (tracks.isEmpty()) return
        val selected = tracks.indexOfFirst { it.selected }
        playerEngine.selectAudioTrack(tracks[(selected + 1).mod(tracks.size)].id)
    }

    fun cycleSubtitleTrack() {
        val tracks = mutableUi.value.tracks.filter { it.type == MpvTrack.Type.SUBTITLE }
        if (tracks.isEmpty()) return
        val selected = tracks.indexOfFirst { it.selected }
        val next = if (selected < 0) tracks.first().id
        else if (selected == tracks.lastIndex) null
        else tracks[selected + 1].id
        selectSubtitleTrack(next)
    }

    fun selectAudioTrack(id: Int) {
        playerEngine.selectAudioTrack(id)
    }

    fun selectSubtitleTrack(id: Int?) {
        playerEngine.selectSubtitleTrack(id)
        val enabled = id != null
        val preference = mutableUi.value.tracks.firstOrNull {
            it.type == MpvTrack.Type.SUBTITLE && it.id == id
        }?.preferenceKey
            ?: mutableUi.value.preferredSubtitle
        mutableUi.value = mutableUi.value.copy(
            subtitlesEnabled = enabled,
            preferredSubtitle = preference,
        )
        persist {
            preferences.setSubtitlesEnabled(enabled)
            if (id != null) preferences.setPreferredSubtitle(preference)
        }
    }

    fun adjustAudioDelay(deltaSeconds: Double) {
        val next = mutableUi.value.mpvMetrics.audioDelaySeconds + deltaSeconds
        playerEngine.setAudioDelay(next)
        mutableUi.update { it.copy(mpvMetrics = it.mpvMetrics.copy(audioDelaySeconds = next)) }
    }

    fun adjustSubtitleDelay(deltaSeconds: Double) {
        val next = mutableUi.value.mpvMetrics.subtitleDelaySeconds + deltaSeconds
        playerEngine.setSubtitleDelay(next)
        mutableUi.update { it.copy(mpvMetrics = it.mpvMetrics.copy(subtitleDelaySeconds = next)) }
    }

    fun seekRelative(seconds: Double) {
        seekTo((mutableUi.value.userPositionSeconds() + seconds).coerceAtLeast(0.0))
    }

    /**
     * The player's previous (-1) / next (+1) button, also reached from the
     * media-session skip actions. Between chapter marks it seeks; at the
     * edges of the file — and everywhere in a file without chapters — it
     * restarts or finishes the file, and with auto-play on moves between
     * files. See [resolveChapterStep] for the rules.
     */
    fun chapterStep(direction: Int) {
        val state = mutableUi.value
        if (state.playingPath == null || state.busy || closingJob?.isActive == true) return
        if (autoAdvanceJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        val position = state.userPositionSeconds()
        val step = resolveChapterStep(
            direction = direction,
            chapterStarts = state.chapters.map { it.startSeconds },
            positionSeconds = position,
            autoPlayNext = state.autoPlayNext && state.canChangeFile,
            repeatedRestart = now - lastFileRestartPressAt < PREVIOUS_FILE_REPEAT_MILLIS,
        ) ?: return
        lastFileRestartPressAt = if (step == ChapterStep.RestartFile) now else 0L
        when (step) {
            is ChapterStep.Seek -> seekTo(step.seconds)
            ChapterStep.RestartFile -> seekTo(0.0)
            ChapterStep.FinishFile -> finishFile()
            ChapterStep.PreviousFile -> playPreviousFile()
        }
    }

    /**
     * "Next" past the last chapter: the file is marked watched, and then
     * either the next one plays (auto-play on) or the player closes, exactly
     * as if the file had played to its end.
     */
    private fun finishFile() {
        val origin = activeOrigin
        if (origin == null) {
            closePlayback()
            return
        }
        val state = mutableUi.value
        val duration = (state.session?.durationSeconds ?: state.mpvMetrics.durationSeconds)
            .takeIf { it > 0 } ?: 1.0
        val key = progressKey(origin)
        fun markWatched() {
            // Also holds off the periodic save, which would put the real
            // position back over the 100%.
            lastProgressSaveAt = SystemClock.elapsedRealtime()
            persist { preferences.setPlaybackPosition(key, duration, duration) }
        }
        AppLog.i(TAG, "finishing '${state.playingPath?.substringAfterLast('/')}' from the next button")
        if (!state.autoPlayNext || !state.canChangeFile) {
            markWatched()
            closePlayback()
            return
        }
        playback.fileChangeBegins()
        autoAdvanceJob = viewModelScope.launch(actionErrors) {
            val next = adjacentFile(origin, forward = true)
            markWatched()
            if (next == null) {
                // Nothing left to play in this folder.
                closePlayback()
                return@launch
            }
            startAdjacentPlayback(next, "Playing next video")
        }
    }

    /** A second "previous" at the start of a file, with auto-play on. */
    private fun playPreviousFile() {
        val origin = activeOrigin ?: return
        playback.fileChangeBegins()
        autoAdvanceJob = viewModelScope.launch(actionErrors) {
            // No file before this one: the restart the first press did stands.
            val previous = adjacentFile(origin, forward = false) ?: return@launch
            startAdjacentPlayback(previous, "Playing previous video")
        }
    }

    private data class AdjacentFile(val origin: PlaybackOrigin, val displayPath: String, val local: Boolean)

    /** A server file's open, where it starts, and the settings it read. */
    private data class OpenedServerFile(
        val endpoint: PlaybackEndpoint,
        val startSeconds: Double,
        val controller: RelaySessionController,
        val origin: PlaybackOrigin.ServerFile,
        val read: StreamSettings,
    )

    /**
     * The file after ([forward]) or before the one playing, in the same
     * folder and in name order. Forward skips anything already watched, as
     * auto-play does; backward is simply the file before.
     */
    private suspend fun adjacentFile(origin: PlaybackOrigin, forward: Boolean): AdjacentFile? =
        when (origin) {
            is PlaybackOrigin.ServerFile -> {
                val active = controller ?: return null
                val parent = if ('/' in origin.path) origin.path.substringBeforeLast('/') else ""
                runPlaybackCatching {
                    if (forward) findNextServerFile(active, parent, origin.path, origin.scope)
                    else findPreviousServerFile(active, parent, origin.path)
                }.getOrNull()?.let {
                    AdjacentFile(PlaybackOrigin.ServerFile(it.path, origin.scope), it.path, local = false)
                }
            }
            is PlaybackOrigin.LocalDocument ->
                (if (forward) findNextLocalFile(origin.uriValue) else findPreviousLocalFile(origin.uriValue))
                    ?.let { AdjacentFile(PlaybackOrigin.LocalDocument(it.uri), it.name, local = true) }
            is PlaybackOrigin.Downloaded -> {
                val list = mutableUi.value.downloads
                (if (forward) nextDownload(list, origin.download) { isWatched(it.historyKey) }
                else previousDownload(list, origin.download))
                    ?.let { AdjacentFile(PlaybackOrigin.Downloaded(it), it.name, local = false) }
            }
        }

    /** Hands a button-initiated file change to the same restart auto-play uses. */
    private suspend fun startAdjacentPlayback(file: AdjacentFile, reason: String) {
        seekJob?.cancelAndJoin()
        seekJob = null
        metricsJob?.cancelAndJoin()
        metricsJob = null
        startNextPlayback(file.origin, file.displayPath, file.local, reason)
    }

    fun previewSeek(seconds: Double) {
        mutableUi.value = mutableUi.value.copy(seekPreviewSeconds = seconds)
    }

    fun commitSeek() {
        mutableUi.value.seekPreviewSeconds?.let { seekTo(it) }
    }

    fun cancelSeekPreview() {
        mutableUi.value = mutableUi.value.copy(seekPreviewSeconds = null)
    }

    fun seekTo(seconds: Double, allowCache: Boolean = true) {
        if (!seconds.isFinite() || mutableUi.value.busy || closingJob?.isActive == true) return
        val prior = seekJob
        if (mutableUi.value.playingDownload != null && prior?.isActive == true) {
            // It is being loaded again (reloadDownload), and starts where this says.
            mutableUi.update { it.copy(seekPreviewSeconds = null, seekTargetSeconds = startTarget(seconds.coerceAtLeast(0.0))) }
            return
        }
        seekJob = viewModelScope.launch(actionErrors) {
            prior?.cancelAndJoin()
            if (!playback.ready) {
                // Reconnecting, or restarting for new settings.
                playback.seekLater(seconds)
                return@launch
            }
            if (mutableUi.value.directLocalFallback) {
                val duration = mutableUi.value.mpvMetrics.durationSeconds
                val target = seconds.coerceIn(0.0, duration.takeIf { it > 0 } ?: Double.MAX_VALUE)
                playerEngine.seekDirect(target)
                seekTargetSetAt = SystemClock.elapsedRealtime()
                mutableUi.update {
                    it.copy(
                        seekPreviewSeconds = null,
                        seekTargetSeconds = target,
                    )
                }
                return@launch
            }
            val currentController = controller ?: return@launch
            val state = mutableUi.value
            val session = state.session ?: return@launch
            val timeBase = session.timeBase ?: run {
                mutableUi.update { it.copy(error = "Server did not provide the source time base.") }
                return@launch
            }
            val targetSeconds = seconds.coerceIn(0.0, session.durationSeconds ?: Double.MAX_VALUE)
            val targetPts = (targetSeconds / timeBase.value).roundToLong()
            val requestedTarget = displayTarget(state)
            val bypassCache = seekRequiresEpochReload(
                allowCache = allowCache,
                sessionDisplayTarget = currentController.displayTarget,
                requestedDisplayTarget = requestedTarget,
                session = session,
                requestedOutput = playerEngine.requestedOutput(),
            )
            seekTargetSetAt = SystemClock.elapsedRealtime()
            mutableUi.update {
                it.copy(
                    seekPreviewSeconds = null,
                    seekTargetSeconds = targetSeconds,
                )
            }
            if (!bypassCache && currentController.failure.value == null) {
                if (playerEngine.seekCachedForward(targetSeconds)) {
                    // A cached seek near the tail can drain mpv's cache after a
                    // long backpressure idle; restart the stall window so the
                    // server has the full timeout to resume sending.
                    lastReceiveChangeAt = SystemClock.elapsedRealtime()
                    AppLog.i(TAG, "seek to %.1fs (cached)".format(targetSeconds))
                    mutableUi.update { it.copy(seeking = false) }
                    return@launch
                }
                val latest = mutableUi.value
                if (closingJob?.isActive == true || latest.directLocalFallback || latest.busy ||
                    controller !== currentController || latest.session !== session
                ) {
                    return@launch
                }
            }
            mutableUi.update {
                it.copy(
                    seeking = true,
                    seekPreviewSeconds = null,
                    seekTargetSeconds = targetSeconds,
                )
            }
            AppLog.i(TAG, "seek to %.1fs".format(targetSeconds))
            try {
                currentController.expectPlayerReload()
                playerEngine.prepareReload()
                playerEngine.awaitIdle()
                val endpoint = currentController.seek(targetPts, displayTarget(mutableUi.value))
                // stop -> retire old loopback/queue -> settle -> loadfile.
                // Never pass start=: absolute Matroska PTS remain authoritative.
                delay(150)
                loadRelayEndpoint(endpoint)
                mutableUi.update {
                    it.copy(
                        endpoint = endpoint.localUrl,
                        session = endpoint.session,
                        seeking = false,
                    )
                }
            } catch (timeout: TimeoutCancellationException) {
                mutableUi.update { it.copy(seeking = false, error = timeout.message) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutableUi.update { it.copy(seeking = false, error = error.message) }
            }
        }
    }

    /**
     * Ends the open in flight, if any. Only that one: another can start while
     * this waits. onCleared joins the caller and no longer finds the job, so
     * its cancellation must not cut the wait short.
     */
    private suspend fun retireOpen() = withContext(NonCancellable) {
        val open = openingJob
        openingJob = null
        settingsJob?.cancelAndJoin()
        settingsJob = null
        open?.cancelAndJoin()
    }

    fun closePlayback() {
        AppLog.i(TAG, "close playback at %.1fs".format(mutableUi.value.mpvMetrics.positionSeconds))
        val closing = closingJob
        // Nothing left to close: this is a second back press on the same exit.
        if (closing?.isActive == true && mutableUi.value.playingPath == null) return
        // A download plays beside the connection behind the library, which stays.
        val relayed = mutableUi.value.playingDownload == null
        closingJob = viewModelScope.launch(actionErrors) {
            // The library the user came from is still in memory, so it is
            // back on screen at once; tearing the session down and opening a
            // fresh control connection happen behind it.
            // The pause ends here too, not after the teardown: by then the next
            // video may be opening, with a pause of its own.
            mutableUi.update { it.copy(endpoint = null, playingPath = null, paused = false) }
            retireOpen()
            closing?.join()
            if (relayed) backgroundConnectJob?.cancelAndJoin()
            activeOrigin = null
            streamOpenedWith = null
            reconnectExhausted = false
            pendingFailure = null
            if (relayed) quietConnectJob?.cancelAndJoin()
            autoAdvanceJob?.cancelAndJoin()
            autoAdvanceJob = null
            reconnectJob?.cancelAndJoin()
            reconnectJob = null
            restartJob?.cancelAndJoin()
            restartJob = null
            seekJob?.cancelAndJoin()
            seekJob = null
            metricsJob?.cancelAndJoin()
            metricsJob = null
            // Stop listening first: stopping mpv resets the session's sockets,
            // and that is the teardown working, not a failure to recover from
            // or report over the library.
            if (relayed) {
                controllerCollectors?.cancelAndJoin()
                controllerCollectors = null
            }
            stopPlayerForDisposal()
            stopSystemMediaIntegration()
            subtitlePreferenceAppliedSession = null
            try {
                if (relayed) disposeController()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { localDocumentServer?.close() }
                localDocumentServer = null
                localDocumentUri = null
            }
            // An open waiting for this makes its own connection (connectionForAction).
            val newerOpen = openingJob?.isActive == true
            mutableUi.update { it.closed(newerOpen) }
            if (!newerOpen) connectBehindLibrary()
        }
    }

    /**
     * Connects again once the player is down, unless the connection outlived
     * it or another is being made. Not part of closing: a download opened next
     * needs the player free, not the server, which may be out of reach.
     */
    private fun connectBehindLibrary() {
        if (backgroundConnectJob?.isActive == true || quietConnectJob?.isActive == true) return
        if (controller?.state?.value == SessionState.BROWSING) return
        val host = mutableUi.value.host.trim()
        val port = mutableUi.value.port.toIntOrNull() ?: 8590
        if (host.isEmpty()) return
        quietConnectJob = viewModelScope.launch(actionErrors) {
            connectInternal(host, port, quiet = true, visible = false, resetPlayback = false)
        }
    }

    /**
     * Plays a finished download. No server is needed: whatever goes on behind
     * the library, a connect included, is left alone.
     */
    fun playDownload(id: String) {
        val download = mutableUi.value.downloads.find { it.id == id && it.state == DownloadState.DONE } ?: return
        if (mutableUi.value.busy) return
        playbackRequests += 1
        openingJob = viewModelScope.launch(actionErrors) {
            mutableUi.update {
                it.copy(
                    busy = true,
                    error = null,
                    playingPath = download.name,
                    playingDownload = download,
                    paused = false,
                    seekPreviewSeconds = null,
                    seekTargetSeconds = null,
                )
            }
            runPlaybackCatching {
                playerReady.await()
                closingJob?.join()
                startDownload(download)
            }.onFailure { error ->
                downloadNotOpened(error)
            }
        }
    }

    /** Back to where it was opened from, with the reason. */
    private fun downloadNotOpened(error: Throwable) {
        AppLog.e(TAG, "could not play the download: ${error.message}")
        activeOrigin = null
        stopSystemMediaIntegration()
        mutableUi.update { it.closed(newerOpen = false).copy(error = error.message ?: "The video could not be played.") }
    }

    /** Loads [download] into the player. The last video goes first: if this one cannot be opened, nothing plays. */
    private suspend fun startDownload(download: Download) {
        val file = checkNotNull(download.file)
        metricsJob?.cancelAndJoin()
        metricsJob = null
        stopPlayerForDisposal()
        withContext(Dispatchers.IO) { localDocumentServer?.close() }
        localDocumentServer = null
        localDocumentUri = null
        val bridge = withContext(Dispatchers.IO) {
            val uri = if (file.startsWith("content:")) file.toUri() else Uri.fromFile(File(file))
            try {
                // Kept at once: whoever cancels this closes it.
                LocalDocumentHttpServer(getApplication(), uri).also { localDocumentServer = it }
            } catch (error: Exception) {
                AppLog.w(TAG, "cannot open '${download.name}': $error")
                throw IOException("${download.name} cannot be opened. It may have been moved or deleted.", error)
            }
        }
        activeOrigin = PlaybackOrigin.Downloaded(download)
        streamOpenedWith = null
        subtitlePreferenceAppliedSession = null
        warningDismissed = false
        sessionStartedAt = Instant.now()
        val key = download.historyKey
        val duration = download.durationSeconds ?: playbackPositions[key]?.durationSeconds
        val start = resumeSeconds(key, duration) ?: 0.0
        val output = downloadOutput(mutableUi.value, download)
        AppLog.i(TAG, "playing the download '${download.name}' at %.1fs as ${output.describe()}".format(start))
        takeAudioFocusOrPause()
        playerEngine.setPanscan(0.0)
        playerEngine.setPaused(mutableUi.value.paused)
        playerEngine.loadDirect(bridge.url, start, output)
        mutableUi.update {
            it.copy(
                busy = false,
                error = null,
                endpoint = bridge.url,
                session = null,
                fileChapters = emptyList(),
                sessionDescription = "Downloaded · ${download.statusLine()}",
                localPlayback = false,
                directLocalFallback = true,
                seeking = false,
                seekTargetSeconds = startTarget(start),
                // The last file's length and position are not this one's.
                mpvMetrics = playerEngine.snapshot(),
                tracks = emptyList(),
                reconnecting = null,
                performanceWarning = null,
            )
        }
        startMetrics(null)
    }

    /** How mpv presents [download] on the display as it is now. */
    private fun downloadOutput(state: RelayUiState, download: Download): VideoOutput =
        videoOutputFor(displayTarget(state, sourceHdr = download.color?.isHdr == true), download.color)

    fun playLocalFallback() {
        val bridge = localDocumentServer ?: return
        val uriValue = localDocumentUri ?: return
        if (closingJob?.isActive == true) return
        // A relay session that played hands over where it was. When the very
        // first relay open failed nothing has played yet (and the metrics may
        // still hold an earlier file's position), so start where the saved
        // history says, as a relay open would have.
        val relayPlayed = activeOrigin != null
        val position = if (relayPlayed) {
            mutableUi.value.userPositionSeconds()
        } else {
            val key = progressKey(PlaybackOrigin.LocalDocument(uriValue))
            resumeSeconds(key, playbackPositions[key]?.durationSeconds) ?: 0.0
        }
        AppLog.i(TAG, "direct local fallback at %.1fs (relay played: %b)".format(position, relayPlayed))
        // The original is what plays now: progress, history and the end of
        // the file all belong to it, whether or not the relay ever started.
        activeOrigin = PlaybackOrigin.LocalDocument(uriValue)
        streamOpenedWith = null
        // Asking for the original is asking to play; a pause from here on counts.
        mutableUi.update { it.copy(paused = false) }
        closingJob = viewModelScope.launch(actionErrors) {
            settingsJob?.cancelAndJoin()
            settingsJob = null
            openingJob?.cancelAndJoin()
            openingJob = null
            autoAdvanceJob?.cancelAndJoin()
            autoAdvanceJob = null
            reconnectJob?.cancelAndJoin()
            reconnectJob = null
            restartJob?.cancelAndJoin()
            restartJob = null
            metricsJob?.cancelAndJoin()
            metricsJob = null
            seekJob?.cancelAndJoin()
            seekJob = null
            stopPlayerForDisposal()
            val cleanupError = runPlaybackCatching { disposeController() }.exceptionOrNull()
            delay(100)
            takeAudioFocusOrPause()
            playerEngine.setPaused(mutableUi.value.paused)
            playerEngine.loadDirect(bridge.url, position)
            mutableUi.value = mutableUi.value.copy(
                endpoint = bridge.url,
                error = null,
                busy = false,
                directLocalFallback = true,
                seeking = false,
                seekPreviewSeconds = null,
                seekTargetSeconds = null,
                reconnecting = null,
                performanceWarning = cleanupError?.message,
            )
            startMetrics(null)
        }
    }

    fun retry() {
        cleanupFailure = null
        // A dropped stream is retried where it stopped; anything else goes
        // back to the library.
        if (resumePendingPlayback("retry")) return
        if (closingJob?.isActive == true) return
        closingJob = viewModelScope.launch(actionErrors) {
            retireOpen()
            activeOrigin = null
            streamOpenedWith = null
            reconnectExhausted = false
            pendingFailure = null
            quietConnectJob?.cancelAndJoin()
            autoAdvanceJob?.cancelAndJoin()
            autoAdvanceJob = null
            reconnectJob?.cancelAndJoin()
            reconnectJob = null
            restartJob?.cancelAndJoin()
            restartJob = null
            metricsJob?.cancelAndJoin()
            metricsJob = null
            seekJob?.cancelAndJoin()
            seekJob = null
            stopPlayerForDisposal()
            // A session that cannot be put away is reported by the connect below.
            runPlaybackCatching { disposeController() }
            stopSystemMediaIntegration()
            withContext(Dispatchers.IO) { localDocumentServer?.close() }
            localDocumentServer = null
            localDocumentUri = null
            val newerOpen = openingJob?.isActive == true
            mutableUi.update { it.copy(error = null).closed(newerOpen) }
            // Back to the library, which is still in memory: connect behind it.
            if (!newerOpen) connectBehindLibrary()
        }
    }

    private fun collectController(value: RelaySessionController) {
        controllerCollectors?.cancel()
        controllerCollectors = viewModelScope.launch(actionErrors) {
            // Only a connection that was up can be "lost". A connect that never
            // got through must not ask for another, or the two would chase
            // each other for as long as the server is away.
            var established = false
            launch {
                value.state.collectLatest { state ->
                    AppLog.d(TAG, "controller state=$state")
                    if (state == SessionState.BROWSING) established = true
                    mutableUi.update { it.copy(sessionState = state) }
                }
            }
            launch {
                value.stats.collectLatest { stats ->
                    mutableUi.update { it.copy(transportStats = stats) }
                }
            }
            launch {
                var wasResuming = false
                value.resuming.collect { resuming ->
                    if (resuming) {
                        AppLog.w(TAG, "control connection lost; resuming session ${value.sessionId}")
                    } else if (wasResuming) {
                        AppLog.i(TAG, "control connection resume ended (failure=${value.failure.value?.kind})")
                    }
                    wasResuming = resuming
                    mutableUi.update { it.copy(resumingConnection = resuming) }
                }
            }
            launch {
                value.openingProgress.collectLatest { progress ->
                    mutableUi.update { it.copy(openingProgress = progress) }
                }
            }
            launch {
                value.seekProgress.collectLatest { progress ->
                    mutableUi.update { it.copy(seekProgress = progress) }
                }
            }
            launch {
                value.failure.collectLatest { failure ->
                    if (failure != null) {
                        AppLog.e(TAG, "controller failure ${failure.exceptionType} (${failure.kind}): ${failure.summary}")
                        // The open in flight reconnects and tries again.
                        if (openRetryPending && failure.kind.recoverable) return@collectLatest
                        // The server's owner took this tablet's pairing back.
                        // A connect that never got in asks for itself.
                        if (failure.kind == FailureKind.PAIRING_REQUIRED) {
                            if (established) askToPair(value.host, value.port)
                            if (mutableUi.value.playingPath == null) return@collectLatest
                        }
                        // It plays from this device. The connection is made
                        // again once it closes (connectBehindLibrary).
                        if (mutableUi.value.playingDownload != null) return@collectLatest
                        if (maybeAutoResume(failure)) return@collectLatest
                        // An open ends its own loading state. The connection
                        // that failed may not even have been made for it.
                        val opening = openingJob?.isActive == true
                        if (mutableUi.value.playingPath == null && failure.kind.recoverable) {
                            // Losing the connection behind the library is not
                            // news. Re-make it if it had been up (the event
                            // itself proves it died; FAILED may not have
                            // reached the UI state yet) and say nothing
                            // either way: a connect the user asked for
                            // reports its own outcome.
                            if (established) {
                                reconnectQuietly("connection lost", connectionKnownDead = true)
                            }
                            mutableUi.update { it.copy(busy = opening && it.busy) }
                            return@collectLatest
                        }
                        mutableUi.update { it.copy(error = failureMessage(failure), busy = opening && it.busy) }
                    }
                }
            }
        }
    }

    private fun failureMessage(failure: FailureDetail): String =
        if (failure.summary.isBlank()) failure.kind.label
        else "${failure.kind.label} — ${failure.summary}"

    /**
     * Reconnects and resumes when relay playback loses its connection to a
     * transient network/server condition. Returns false when the failure
     * should surface as an ordinary error instead.
     */
    private fun maybeAutoResume(failure: FailureDetail): Boolean {
        if (reconnectJob?.isActive == true) return true // the reconnect owns the UI
        // A reconnect that failed stays failed: its own trailing failure
        // event must not start another. The pending failure is picked up by
        // the next thing that makes it worth trying — Retry, the app coming
        // to the foreground, a network appearing.
        if (reconnectExhausted) return pendingFailure != null
        val state = mutableUi.value
        val origin = activeOrigin ?: return false
        if (state.playsWithoutRelay) return false
        if (!failure.kind.recoverable || state.playingPath == null) return false
        beginAutoResume(origin, failure)
        return true
    }

    /**
     * One reconnect, made because playback needs it now. It runs under the
     * player's ordinary loading overlay; there are no counted attempts and no
     * backoff timer. The only second try is the one an event earns: the
     * network changing underneath the first (Wi-Fi returning after a wake)
     * means that attempt never had a chance.
     */
    private fun beginAutoResume(origin: PlaybackOrigin, failure: FailureDetail) {
        val position = mutableUi.value.userPositionSeconds()
        AppLog.w(TAG, "reconnecting playback: ${failure.kind} at %.1fs".format(position))
        reconnectJob = viewModelScope.launch(actionErrors) {
            // Freeze playback so the resume position cannot drift: the local
            // audio bridge outlives the relay session and would otherwise keep
            // the audio clock running under the recovery UI.
            runPlaybackCatching { playerEngine.setPaused(true) }
            metricsJob?.cancelAndJoin()
            metricsJob = null
            seekJob?.cancelAndJoin()
            seekJob = null
            // A settings restart whose connection failed brought this on; the
            // reconnect reads the latest settings, and takes over from it
            // rather than racing it for the controller.
            restartJob?.cancelAndJoin()
            restartJob = null
            mutableUi.update {
                it.copy(error = null, busy = false, reconnecting = ReconnectStatus("Reconnecting…"))
            }
            var lastError = failure.summary
            var tries = 0
            while (true) {
                var networkBefore = networkEpoch.value
                try {
                    restartPlayback(origin, position) { networkBefore = networkEpoch.value }
                    resumeCount += 1
                    AppLog.i(TAG, "playback reconnected")
                    pendingFailure = null
                    mutableUi.update { it.copy(reconnecting = null, error = null) }
                    return@launch
                } catch (timeout: TimeoutCancellationException) {
                    // A timeout is a failed reconnect, not this job being
                    // cancelled — TimeoutCancellationException extends
                    // CancellationException.
                    lastError = timeout.message ?: lastError
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    lastError = error.message ?: lastError
                    if (!classifyFailure(error).recoverable) {
                        reconnectExhausted = true
                        pendingFailure = null
                        mutableUi.update { it.copy(reconnecting = null, error = lastError) }
                        return@launch
                    }
                }
                tries += 1
                if (tries >= 2 || networkEpoch.value == networkBefore) break
                AppLog.i(TAG, "network changed during the reconnect; trying on the new one")
            }
            reconnectExhausted = true
            // Kept: Retry, the next foreground, or a network appearing picks
            // it up from here.
            pendingFailure = failure
            AppLog.e(TAG, "playback reconnect failed ($lastError)")
            if (!appInForeground) {
                // Nobody is looking. Say nothing and let onStart try again
                // rather than have the user wake the tablet to an error.
                mutableUi.update { it.copy(reconnecting = null, error = null) }
                return@launch
            }
            mutableUi.update {
                it.copy(reconnecting = null, error = "${failure.kind.label} — $lastError")
            }
        }
    }

    /**
     * Re-makes a dead browse connection without showing anything, once,
     * because something just happened that makes it worth trying: the
     * connection was seen to die, the app came to the foreground, or a
     * network appeared. Nothing is scheduled behind it. If it fails, nothing
     * is said — connectionForAction connects again when the user next needs
     * the server, and that one reports. connectInternal re-opens the
     * directory that is on screen.
     *
     * Returns true when a connect is running or was started here.
     */
    private fun reconnectQuietly(trigger: String, connectionKnownDead: Boolean = false): Boolean {
        val state = mutableUi.value
        if (!state.preferencesLoaded || cleanupFailure != null) return false
        if (state.playingPath != null || state.busy || !appInForeground) return false
        // Only a code gets in, and the user may just have been away to read it.
        if (state.pairingHere != null) return false
        // A fresh install knows no server yet.
        if (state.host.isBlank()) return false
        // On wake the UI state is the only signal; a failure event is proof
        // by itself.
        if (!connectionKnownDead &&
            state.sessionState != SessionState.FAILED &&
            state.sessionState != SessionState.DISCONNECTED
        ) {
            return false
        }
        if (quietConnectJob?.isActive == true || closingJob?.isActive == true ||
            backgroundConnectJob?.isActive == true || openingJob?.isActive == true ||
            reconnectJob?.isActive == true || restartJob?.isActive == true
        ) {
            return true
        }
        AppLog.i(TAG, "quiet reconnect ($trigger)")
        quietConnectJob = viewModelScope.launch(actionErrors) {
            val host = mutableUi.value.host.trim()
            val port = mutableUi.value.port.toIntOrNull() ?: 8590
            runPlaybackCatching { connectInternal(host, port, quiet = true, visible = false) }
                .onFailure { error -> AppLog.i(TAG, "quiet reconnect failed: ${error.message}") }
        }
        return true
    }

    /**
     * Reconnects playback for a failure that was left pending — a reconnect
     * that failed, or one that happened while the app was in the background,
     * typically a tablet that slept long enough for the control socket to
     * die. Returns true when a reconnect is already running or was started
     * here.
     */
    private fun resumePendingPlayback(trigger: String): Boolean {
        if (reconnectJob?.isActive == true || restartJob?.isActive == true) return true
        val origin = activeOrigin ?: return false
        val failure = pendingFailure ?: return false
        val state = mutableUi.value
        if (state.playingPath == null || state.playsWithoutRelay) return false
        pendingFailure = null
        reconnectExhausted = false
        AppLog.i(TAG, "reconnecting playback ($trigger)")
        beginAutoResume(origin, failure)
        return true
    }

    /**
     * Coming out of sleep the radio is usually still down for a moment. A
     * connect made into that fails for no reason the user would recognise, so
     * wait for the network to announce itself first. Returns at once when one
     * is already up, and gives up waiting after a bound so a tablet that is
     * genuinely offline still gets its error.
     */
    private suspend fun awaitNetwork() {
        if (connectivityManager.activeNetwork != null) return
        val snapshot = networkEpoch.value
        AppLog.i(TAG, "no network yet; waiting for one before connecting")
        withTimeoutOrNull(NETWORK_WAIT_MILLIS) { networkEpoch.first { it != snapshot } }
    }

    /**
     * Rebuilds the control connection and the active session at the given
     * position with the current UI settings, or where the user sought to
     * meanwhile. Shared by automatic resume, file advances and settings
     * restarts; it takes the published stream down (streamOpenedWith null)
     * and publishes the next with the settings it read, as every path that
     * publishes a relay session must. Out of sight it only takes the old one
     * down; the next one waits for the app to come back. [onConnecting] is
     * called when that wait and the one for a network are over.
     */
    private suspend fun restartPlayback(
        origin: PlaybackOrigin,
        positionSeconds: Double,
        preserveTrackChoices: Boolean = true,
        onConnecting: () -> Unit = {},
    ) {
        cleanupFailure?.let { throw it }
        streamOpenedWith = null
        stopPlayerForDisposal(preserveTrackChoices)
        withContext(Dispatchers.IO) { disposeController() }
        val (next, connected, state) = connectInSight(onConnecting)
        val host = state.host.trim()
        val port = state.port.toIntOrNull() ?: 8590
        val model = state.selectedModel.takeIf { selected ->
            connected.capabilities.models.any { it.name == selected }
        } ?: connected.capabilities.phaseOneModel
        val androidQualities = connected.capabilities.qualityOptions
            .filter { it.androidSupported && it.id in RelaySessionController.ANDROID_HEVC_TIERS }
        val tier = state.qualityTier.takeIf { selected ->
            androidQualities.any { it.id == selected }
        } ?: androidQualities.firstOrNull()?.id ?: "lossless-hevc"
        mutableUi.update {
            it.copy(
                capabilities = connected.capabilities,
                libraryRoot = connected.root,
            )
        }
        adoptHistoryScope("$host:$port", serverHistoryScope(connected.capabilities.serverId, host, port))
        val endpoint = when (origin) {
            is PlaybackOrigin.ServerFile -> next.preparePlayback(
                path = origin.path,
                settings = upscaleSettings(state.copy(selectedModel = model, qualityTier = tier)),
                bufferTargetMillis = cacheTargetEstimateMillis(state.cacheMib, connected.capabilities, tier),
            )
            is PlaybackOrigin.LocalDocument -> {
                val uri = origin.uriValue.toUri()
                var pendingSource: AndroidMediaSource? = null
                var pendingBridge: LocalDocumentHttpServer? = null
                try {
                    val source = withContext(Dispatchers.IO) {
                        AndroidMediaSource.open(getApplication(), uri).also { pendingSource = it }
                    }
                    val bridge = localDocumentServer?.takeIf { localDocumentUri == origin.uriValue }
                        ?: withContext(Dispatchers.IO) {
                            LocalDocumentHttpServer(getApplication(), uri).also { pendingBridge = it }
                        }.also { fresh ->
                            withContext(Dispatchers.IO) { localDocumentServer?.close() }
                            localDocumentServer = fresh
                            localDocumentUri = origin.uriValue
                            pendingBridge = null
                        }
                    next.prepareLocalPlayback(
                        source = source,
                        originalMediaUrl = bridge.url,
                        settings = upscaleSettings(state.copy(selectedModel = model, qualityTier = tier)),
                        bufferTargetMillis = cacheTargetEstimateMillis(state.cacheMib, connected.capabilities, tier),
                    ).also { pendingSource = null }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        try { pendingBridge?.close() } finally { pendingSource?.close() }
                    }
                }
            }
            is PlaybackOrigin.Downloaded -> error("A download plays without a relay session.")
        }
        var finalEndpoint = endpoint
        val timeBase = endpoint.session.timeBase
        var startSeconds = 0.0
        val wantedStart = playback.nextStart(positionSeconds)
        if (wantedStart > 0.5 && timeBase != null) {
            finalEndpoint = next.seek((wantedStart / timeBase.value).roundToLong())
            startSeconds = wantedStart
        }
        // Too late for this stream's start: carried out once it is there.
        val soughtSince = mutableUi.value.seekTargetSeconds?.takeIf { it != wantedStart }
        sessionStartedAt = Instant.now()
        subtitlePreferenceAppliedSession = null
        warningDismissed = false
        reconnectExhausted = false
        val startAt = startTarget(startSeconds)
        streamOpenedWith = state.streamSettings.carrying(finalEndpoint.model, finalEndpoint.qualityTier)
        mutableUi.update {
            it.copy(
                endpoint = finalEndpoint.localUrl,
                session = finalEndpoint.session,
                // A model or tier chosen while a reconnect or advance ran
                // stays; applyStreamSettings, waiting on it, applies it next.
                selectedModel = settledChoice(it.selectedModel, state.selectedModel, finalEndpoint.model),
                qualityTier = settledChoice(it.qualityTier, state.qualityTier, finalEndpoint.qualityTier),
                seeking = false,
                seekPreviewSeconds = null,
                seekTargetSeconds = soughtSince ?: startAt,
                busy = false,
                error = null,
                performanceWarning = null,
                sessionDescription =
                    "${finalEndpoint.modelDescription()} · ${finalEndpoint.qualityTier} · " +
                        "${finalEndpoint.session.downlinkWidth}×${finalEndpoint.session.downlinkHeight}",
            )
        }
        startStream(next, finalEndpoint)
        soughtSince?.let { seekTo(it) }
    }

    /**
     * Connects for the session about to be opened, with the settings of that
     * moment, once the app is in sight. Out of sight a new stream would only
     * wait for a Surface until the player's connect window ends, fail, and
     * ask for the next. If the app is left meanwhile, the connection is closed
     * and made again later: it may not live as long as the user is away.
     */
    private suspend fun connectInSight(
        onConnecting: () -> Unit,
    ): Triple<RelaySessionController, ConnectedLibrary, RelayUiState> {
        while (true) {
            if (!appInForeground) {
                AppLog.i(TAG, "the next stream waits for the app to come back")
                inForeground.first { it }
            }
            awaitNetwork()
            if (!appInForeground) continue
            onConnecting()
            val state = mutableUi.value
            val next = newController(state.host.trim(), state.port.toIntOrNull() ?: 8590)
            controller = next
            collectController(next)
            val connected = next.connect(state.display)
            confirmPriorRelease(next)
            if (appInForeground) return Triple(next, connected, state)
            withContext(Dispatchers.IO) { disposeController() }
        }
    }

    /**
     * A setting a relay open reads (StreamSettings) changed. An open,
     * reconnect or file advance in flight may or may not have read it, and
     * until it publishes, the session on screen may be the file being left, so
     * the decision waits for it and then compares what the published session
     * was opened with to the settings chosen by then. Any number of changes
     * made meanwhile come to one restart, with the latest settings.
     */
    private fun applyStreamSettings() {
        settingsJob?.cancel()
        settingsJob = viewModelScope.launch(actionErrors) {
            awaitOpens()
            maybeRestartActiveSession()
        }
    }

    private suspend fun awaitOpens(restarts: Boolean = false) {
        while (true) {
            val restarting = if (restarts) listOf(settingsJob, restartJob) else emptyList()
            val inFlight = (listOf(openingJob, reconnectJob, autoAdvanceJob) + restarting)
                .firstOrNull { it?.isActive == true } ?: return
            inFlight.join()
        }
    }

    /**
     * Restarts the relay stream if it does not carry the settings chosen now
     * (settingsRestartNeeded). A settings restart still running is replaced,
     * as it may have read an older value; one open at a time either way.
     */
    private fun maybeRestartActiveSession() {
        val origin = activeOrigin ?: return
        val state = mutableUi.value
        if (state.playingPath == null || state.playsWithoutRelay || closingJob?.isActive == true) return
        // A reconnect that failed out of sight is left to the next foreground
        // (resumePendingPlayback), which reads the settings chosen by then; a
        // restart now would only fail into an error nobody is looking at.
        if (pendingFailure != null && !appInForeground) return
        if (!state.settingsRestartNeeded(streamOpenedWith, decodesHevcMain10(state.display))) return
        restartActiveSession(origin, "changed playback settings", "Applying playback settings")
    }

    /** [cause] is for the log, [status] for the screen. */
    private fun restartActiveSession(origin: PlaybackOrigin, cause: String, status: String) {
        streamOpenedWith = null
        val prior = restartJob
        restartJob = viewModelScope.launch(actionErrors) {
            prior?.cancelAndJoin()
            seekJob?.cancelAndJoin()
            seekJob = null
            metricsJob?.cancelAndJoin()
            metricsJob = null
            val position = mutableUi.value.userPositionSeconds()
            AppLog.i(TAG, "restarting session for $cause at %.1fs".format(position))
            mutableUi.update { it.copy(reconnecting = ReconnectStatus(status), error = null) }
            try {
                restartPlayback(origin, position)
                // A failed reconnect may have left one for the next foreground
                // to retry; the stream is back, so there is nothing to retry.
                pendingFailure = null
                mutableUi.update { it.copy(reconnecting = null) }
            } catch (timeout: TimeoutCancellationException) {
                mutableUi.update {
                    it.copy(reconnecting = null, error = timeout.message ?: "Applying the new settings timed out.")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutableUi.update {
                    it.copy(reconnecting = null, error = error.message ?: "Unable to apply the new settings.")
                }
            }
        }
    }

    /**
     * After a natural end-of-file, plays the next *unwatched* video file of the
     * same directory in alphabetical order — anything saved at 100% is skipped,
     * whether it was played through or marked watched by hand. Server files
     * walk the library pages; local files walk the SAF directory the video was
     * opened from.
     *
     * With the auto-play preference off the finished video leaves the player
     * instead, exactly as the back button would.
     */
    private fun maybeAutoAdvance() {
        val state = mutableUi.value
        val origin = activeOrigin ?: return
        if (state.playingPath == null || state.busy) return
        if (reconnectJob?.isActive == true || restartJob?.isActive == true) return
        if (seekJob?.isActive == true || autoAdvanceJob?.isActive == true) return
        // Only a true end-of-file advances. A downlink that dies mid-file also
        // surfaces as END_FILE, and that is the reconnect path's business.
        val duration = state.session?.durationSeconds ?: state.mpvMetrics.durationSeconds
        if (duration <= 0 ||
            state.mpvMetrics.positionSeconds < duration - AUTO_ADVANCE_END_WINDOW_SECONDS
        ) {
            return
        }
        if (!state.autoPlayNext) {
            AppLog.i(TAG, "auto-play is off; returning to the library")
            closePlayback()
            return
        }
        if (!state.canChangeFile) return // the relay server is gone; stay on this file
        playback.fileChangeBegins()
        autoAdvanceJob = viewModelScope.launch(actionErrors) {
            val next = adjacentFile(origin, forward = true) ?: return@launch
            startNextPlayback(next.origin, next.displayPath, next.local)
        }
    }

    private suspend fun findNextServerFile(
        controller: RelaySessionController,
        directory: String,
        currentPath: String,
        scope: String,
    ): LibraryNode? {
        var cursor: String? = null
        var seenCurrent = false
        repeat(AUTO_ADVANCE_MAX_PAGES) {
            // Explicit name order regardless of the browse-sort preference:
            // "the next video" after an episode means the alphabetical next.
            val sort = "name".takeIf { it in mutableUi.value.capabilities?.librarySortKeys.orEmpty() }
            val page = controller.fetchLibraryPage(directory, cursor, sort = sort)
            for (child in page.directory.children) {
                if (child.type != LibraryNode.Type.FILE) continue
                if (seenCurrent && !isWatched(serverHistoryKey(scope, child.path))) return child
                if (child.path == currentPath) seenCurrent = true
            }
            cursor = page.nextCursor ?: return null
        }
        return null
    }

    private suspend fun findPreviousServerFile(
        controller: RelaySessionController,
        directory: String,
        currentPath: String,
    ): LibraryNode? {
        var cursor: String? = null
        var previous: LibraryNode? = null
        repeat(AUTO_ADVANCE_MAX_PAGES) {
            val sort = "name".takeIf { it in mutableUi.value.capabilities?.librarySortKeys.orEmpty() }
            val page = controller.fetchLibraryPage(directory, cursor, sort = sort)
            for (child in page.directory.children) {
                if (child.type != LibraryNode.Type.FILE) continue
                if (child.path == currentPath) return previous
                previous = child
            }
            cursor = page.nextCursor ?: return null
        }
        return null
    }

    private suspend fun findPreviousLocalFile(currentUri: String): LocalDocumentEntry? {
        val files = sortedLocalSiblings() ?: return null
        return files.getOrNull(files.indexOfFirst { it.uri == currentUri } - 1)
    }

    private suspend fun findNextLocalFile(currentUri: String): LocalDocumentEntry? {
        val files = sortedLocalSiblings() ?: return null
        val index = files.indexOfFirst { it.uri == currentUri }
        if (index < 0) return null
        return files.drop(index + 1).firstOrNull { !isWatched("local:${it.uri}") }
    }

    /** The video files of the open local folder, in name order. */
    private suspend fun sortedLocalSiblings(): List<LocalDocumentEntry>? {
        val tree = localTreeUri ?: return null
        val directory = localDirectoryStack.lastOrNull()?.first ?: return null
        val siblings = runPlaybackCatching {
            withContext(Dispatchers.IO) {
                LocalDocumentBrowser.children(getApplication(), tree, directory)
            }
        }.getOrNull() ?: return null
        return siblings.filterNot { it.isDirectory }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    private suspend fun startNextPlayback(
        origin: PlaybackOrigin,
        displayPath: String,
        local: Boolean,
        reason: String = "Playing next video",
    ) {
        AppLog.i(TAG, "$reason: '${displayPath.substringAfterLast('/')}'")
        // The open below reads the latest settings, so a settings restart
        // still running is replaced rather than left to race it for the
        // controller. A change still waiting is applied after this publishes.
        restartJob?.cancelAndJoin()
        restartJob = null
        playbackRequests += 1
        activeOrigin = origin
        mutableUi.update {
            it.copy(
                playingPath = displayPath,
                localPlayback = local,
                directLocalFallback = false,
                playingDownload = (origin as? PlaybackOrigin.Downloaded)?.download,
                // The session is the file being left: its chapters, length,
                // picture and model must not be shown as this file's.
                session = null,
                fileChapters = emptyList(),
                sessionDescription = "",
                paused = playback.pausedForNextFile(),
                seeking = false,
                seekPreviewSeconds = null,
                seekTargetSeconds = null,
                reconnecting = ReconnectStatus(reason),
                error = null,
            )
        }
        try {
            if (origin is PlaybackOrigin.Downloaded) {
                startDownload(origin.download)
                return
            }
            restartPlayback(origin, 0.0, preserveTrackChoices = false)
            mutableUi.update { it.copy(reconnecting = null) }
            persist {
                when (origin) {
                    is PlaybackOrigin.ServerFile -> preferences.addRecent(progressKey(origin))
                    is PlaybackOrigin.LocalDocument -> preferences.addRecentLocalUri(origin.uriValue)
                    is PlaybackOrigin.Downloaded -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (origin is PlaybackOrigin.Downloaded) return downloadNotOpened(error)
            AppLog.e(TAG, "auto-advance failed: ${error.message}")
            mutableUi.update {
                it.copy(
                    reconnecting = null,
                    error = "Could not play the video: ${error.message}",
                )
            }
        }
    }

    /** Creates the MediaSession, listens for lost headphones, and raises the service. */
    private fun startSystemMediaIntegration() {
        if (mediaSession == null) {
            mediaSession = MediaSession(getApplication(), "upscale-relay").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() = resumeForSystem()

                    override fun onPause() = pauseForSystem()

                    override fun onSeekTo(pos: Long) = inSight { seekTo(pos / 1000.0) }

                    override fun onFastForward() = inSight { skip(1) }

                    override fun onRewind() = inSight { skip(-1) }

                    override fun onSkipToNext() = inSight { chapterStep(1) }

                    override fun onSkipToPrevious() = inSight { chapterStep(-1) }

                    override fun onStop() = closePlayback()
                })
                isActive = true
            }
            PlaybackBridge.sessionToken = mediaSession?.sessionToken
        }
        // Mark the bridge active before the service starts: its collector
        // stops the service on an inactive snapshot, and the first metrics
        // tick that would publish one may not have run yet.
        PlaybackBridge.snapshot.value = PlaybackBridge.Snapshot(
            active = true,
            title = mutableUi.value.playingPath?.substringAfterLast('/') ?: "",
            playing = !mutableUi.value.paused,
            inSight = appInForeground,
        )
        registerNoisyReceiver()
        runPlaybackCatching { PlaybackService.start(getApplication()) }
    }

    private fun stopSystemMediaIntegration() {
        PlaybackBridge.snapshot.value = PlaybackBridge.Snapshot()
        runPlaybackCatching { PlaybackService.stop(getApplication()) }
        audioFocus.release()
        noisyReceiver?.let { receiver ->
            runPlaybackCatching { getApplication<Application>().unregisterReceiver(receiver) }
        }
        noisyReceiver = null
        mediaSession?.let { session ->
            session.isActive = false
            session.release()
        }
        mediaSession = null
        PlaybackBridge.sessionToken = null
        publishedMetadataKey = null
    }

    private fun requestAudioFocus(): Boolean {
        val audio = getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            .setOnAudioFocusChangeListener(audioFocus::changed)
            .build()
        val granted = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) focusRequest = request
        return granted
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { request ->
            val audio =
                getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.abandonAudioFocusRequest(request)
        }
        focusRequest = null
    }

    /**
     * Before a stream or the original loads: mpv is told to play or pause with
     * the load itself, so a refusal that came after it could be overruled.
     */
    private fun takeAudioFocusOrPause() {
        // A paused stream makes no sound, and taking the focus would stop
        // whatever else is playing. Resuming takes it (setPaused).
        if (mutableUi.value.paused || audioFocus.take()) return
        reportRefusedAudio()
        mutableUi.update { it.copy(paused = true) }
    }

    /** During a call, for example. The video stays paused; pressing play tries again. */
    private fun reportRefusedAudio() {
        AppLog.i(TAG, "the system refused the audio focus: staying paused")
        Toast.makeText(
            getApplication(),
            "Another app is using the sound. Press play again when it is done.",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                AppLog.i(TAG, "the headphones are gone: pausing")
                pauseForSystem()
            }
        }
        runPlaybackCatching {
            ContextCompat.registerReceiver(
                getApplication(),
                receiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onSuccess { noisyReceiver = receiver }
    }

    private fun pauseForSystem() {
        if (mutableUi.value.playingPath != null) setPaused(true)
    }

    private fun resumeForSystem() = inSight {
        if (mutableUi.value.playingPath != null) setPaused(false)
    }

    /**
     * For what a headset or the notification asks for. Without a picture
     * nothing may play, and a seek would load a stream that has to wait for one.
     */
    private inline fun inSight(action: () -> Unit) {
        if (appInForeground) action() else AppLog.i(TAG, "the app is not in sight: ignoring a media control")
    }

    /**
     * Applies a stored resume point to a freshly opened session by seeking
     * before mpv attaches. Points near the end (credits) or too close to the
     * start are ignored. Returns the endpoint to play and where it starts.
     */
    private suspend fun applyResumePoint(
        controller: RelaySessionController,
        endpoint: PlaybackEndpoint,
        key: String,
    ): Pair<PlaybackEndpoint, Double> {
        val saved = resumeSeconds(key, endpoint.session.durationSeconds) ?: return endpoint to 0.0
        val timeBase = endpoint.session.timeBase ?: return endpoint to 0.0
        AppLog.i(TAG, "resuming at saved position %.1fs".format(saved))
        return controller.seek((saved / timeBase.value).roundToLong()) to saved
    }

    /**
     * Where a stream just published starts, held as the seek target until mpv
     * plays there (releaseSeekTargetIfCaughtUp). A settings change waiting on
     * the open restarts it the moment it publishes, before mpv reports any
     * position of its own: userPositionSeconds would otherwise read the
     * previous file's, or zero over a resume point.
     */
    private fun startTarget(seconds: Double): Double {
        seekTargetSetAt = SystemClock.elapsedRealtime()
        return seconds
    }

    /** The saved position worth resuming at, or null near either end of the file. */
    private fun resumeSeconds(key: String, durationSeconds: Double?): Double? {
        val saved = playbackPositions[key]?.positionSeconds ?: return null
        val duration = durationSeconds?.takeIf { it > 0 } ?: return null
        if (!saved.isFinite() || saved < RESUME_MIN_SECONDS || saved > duration - RESUME_END_WINDOW_SECONDS) {
            return null
        }
        return saved
    }

    private fun loadRelayEndpoint(endpoint: PlaybackEndpoint) {
        val manifestBytes = endpoint.session.attachmentManifest.sumOf { it.size }
        val cache = endpoint.attachmentCacheStats
        AppLog.i(
            TAG,
            "relay auxiliary requested=${endpoint.requestedAuxTracks ?: "omitted"}/" +
                "${endpoint.requestedAuxAttachments ?: "omitted"} " +
                "confirmed=${endpoint.auxTracks}/${endpoint.auxAttachments} " +
                "manifestObjects=${endpoint.session.attachmentManifest.size} " +
                "manifestBytes=$manifestBytes cacheHits=${cache.hits} cacheMisses=${cache.misses} " +
                "verifiedBytes=${cache.verifiedBytes} evictions=${cache.evictions}",
        )
        val output = videoOutputFor(displayTarget(mutableUi.value, endpoint.session.hdrSource), endpoint.session)
        AppLog.i(TAG, "epoch ${endpoint.session.epoch} ${endpoint.session.pictureDiagnostics()} plays as ${output.describe()}")
        playerEngine.load(
            RelayLoad(
                streamUrl = endpoint.localUrl,
                externalMedia = endpoint.originalMediaUrl
                    ?.let { ExternalMedia(it, endpoint.originalMediaCredential?.authorization) },
                subtitleFontsDirectory = endpoint.subtitleFontsDirectory,
                auxMode = when {
                    endpoint.auxTracks == "muxed" -> RelayAuxMode.MUXED
                    endpoint.session.sourceHasAuxiliary == false -> RelayAuxMode.NONE
                    endpoint.session.sourceHasAudio == false -> RelayAuxMode.EXTERNAL_SUBTITLES
                    else -> RelayAuxMode.EXTERNAL
                },
                output = output,
            ),
        )
    }

    /**
     * Replaces an epoch that no longer fits the display (hdrPresentationStale)
     * with a reload at the current position, the way a seek does: the battery
     * saver, the display or "Show HDR videos in HDR" changed while an HDR
     * video played. Never while a load, seek or restart is under way, since
     * each of those decides for itself, and never in the background: without a
     * Surface the load would wait out the player's connect window.
     */
    private fun reloadIfHdrStale() {
        val state = mutableUi.value
        if (!appInForeground || !playsUndisturbed(state)) return
        val download = state.playingDownload
        val session = state.relaySession
        if (download != null) {
            val output = downloadOutput(state, download)
            if (output == playerEngine.requestedOutput() || !mayReloadForHdr()) return
            reloadDownload(output)
            return
        }
        if (session?.hdrSource != true) return
        val target = displayTarget(state, session.hdrSource)
        if (!hdrPresentationStale(target, session, playerEngine.requestedOutput()) || !mayReloadForHdr()) return
        val position = state.userPositionSeconds()
        AppLog.i(
            TAG,
            "display now calls for ${target.transfer} (${playerEngine.requestedOutput().describe()} asked for, epoch made for " +
                "${session.downlinkMapping?.transfer ?: "any display"}): reloading at %.1fs".format(position),
        )
        seekTo(position, allowCache = false)
    }

    private fun mayReloadForHdr(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHdrReloadAt < HDR_RELOAD_COOLDOWN_MILLIS) return false
        lastHdrReloadAt = now
        return true
    }

    /** The download playing, once more from where it is, on another [output]. */
    private fun reloadDownload(output: VideoOutput) {
        val bridge = localDocumentServer ?: return
        val position = mutableUi.value.userPositionSeconds()
        AppLog.i(TAG, "the download now plays as ${output.describe()}: reloading at %.1fs".format(position))
        seekJob = viewModelScope.launch(actionErrors) {
            mutableUi.update { it.copy(seekTargetSeconds = startTarget(position)) }
            playerEngine.prepareReload()
            playerEngine.awaitIdle()
            playerEngine.loadDirect(bridge.url, playback.nextStart(position), output)
        }
    }

    /**
     * Puts a video that was paused while its picture was away back where it
     * was paused, still paused ([MpvPlayerEngine.misplacedPause]), or
     * [beforePlaying] on from there.
     */
    private fun restorePausedPosition(beforePlaying: Boolean = false) {
        val position = playerEngine.misplacedPause(beforePlaying) ?: return
        val state = mutableUi.value
        if (!playsUndisturbed(state)) return
        // A relay stream without a time base cannot be sought (seekTo).
        if (!state.directLocalFallback && state.session?.timeBase == null) return
        AppLog.i(TAG, "the picture came back elsewhere: returning to the pause at %.1fs".format(position))
        seekTo(position, allowCache = false)
    }

    /** A video is on screen, playing or paused, and no load, seek (nor a drag towards one), restart or close is under way. */
    private fun playsUndisturbed(state: RelayUiState): Boolean =
        state.playingPath != null && !state.busy && !state.seeking && state.reconnecting == null &&
            state.seekPreviewSeconds == null &&
            state.playerState == MpvPlaybackState.PLAYING &&
            listOf(seekJob, restartJob, reconnectJob, closingJob, openingJob, autoAdvanceJob).none { it?.isActive == true }

    /**
     * The display named to the server (displayTargetFor) as things stand. An
     * open does not know its source yet, nor does a seek need to: the server
     * maps only HDR sources, so this names the display an HDR video would be
     * shown on, as the desktop does.
     */
    private fun displayTarget(state: RelayUiState, sourceHdr: Boolean? = null): DisplayTarget =
        // A relay that could not be made shows HDR tone-mapped on the SDR
        // surface: name an SDR display, so the server maps for what is shown.
        displayTargetFor(
            sourceHdr,
            state.displayHdr,
            state.hdrOutput && playerEngine.canPresentHdr(),
            Build.VERSION.SDK_INT,
            state.powerSave,
        )

    /** What an open asks the server for as things stand. */
    private fun upscaleSettings(
        state: RelayUiState,
        displayTarget: DisplayTarget = displayTarget(state),
    ) = UpscaleSettings(
        display = state.display,
        model = state.selectedModel,
        qualityTier = state.qualityTier,
        fitMode = state.fitMode,
        resizeAlgorithm = state.resizeAlgorithm.ifEmpty { null },
        highBitDepth = downlinkDepth(state),
        displayTarget = displayTarget,
    )

    /** The same for a download. */
    private fun downloadSettings(state: RelayUiState): UpscaleSettings {
        val screen = state.downloadScreen(Build.VERSION.SDK_INT)
        return upscaleSettings(state.copy(display = screen.size), screen.target)
    }

    /** "Download upscaled": the video at [path] of the server on screen. */
    fun downloadUpscaled(path: String) {
        val state = mutableUi.value
        val capabilities = state.capabilities?.takeIf { it.downloads } ?: return
        // Where the listing and those capabilities came from, whatever address is typed in by now.
        val origin = libraryOrigin ?: return
        val port = origin.substringAfterLast(':').toIntOrNull() ?: return
        viewModelScope.launch(actionErrors) {
            val added = runPlaybackCatching {
                val request = downloadRequest(path, downloadSettings(state), capabilities)
                val key = serverHistoryKey(state.historyScope, path)
                withContext(Dispatchers.IO) {
                    downloads.add(origin.substringBeforeLast(':'), port, path, request, key)
                }
            }.getOrElse { error ->
                AppLog.e(TAG, "could not add a download: ${error.message}")
                mutableUi.update { it.copy(error = "The download could not be added: ${error.message}") }
                return@launch
            }
            toast(if (added) "Added to Downloads" else "Already in Downloads")
            resumeDownloads()
        }
    }

    fun retryDownload(id: String) {
        viewModelScope.launch(actionErrors) {
            withContext(Dispatchers.IO) { downloads.retry(id) }
            resumeDownloads()
        }
    }

    /** Takes a download off this device, or cancels it here and on the server. */
    fun removeDownload(id: String) {
        // Telling a server that is out of reach takes a while; the list is quicker.
        Downloads.scope.launch {
            if (!downloads.remove(id)) {
                withContext(Dispatchers.Main) { toast("The file could not be deleted. It is still in its folder.") }
            }
        }
    }

    /** Has whatever is pending go on. Android starts the service only for an app in sight. */
    private fun resumeDownloads() {
        if (!appInForeground) return
        viewModelScope.launch(actionErrors) {
            downloads.load()
            if (downloads.downloads.value.any { it.isPending }) {
                downloads.wake()
                DownloadService.start(getApplication())
            } else {
                Downloads.scope.launch { downloads.releaseJobs() }
            }
        }
    }

    /** From the notification. */
    fun showDownloads() {
        viewModelScope.launch(actionErrors) {
            // The store's own destination comes with them, and would win.
            ui.first { it.preferencesLoaded }
            selectDestination(TabletDestination.DOWNLOADS)
        }
    }

    /**
     * Has new downloads saved in the picked folder [tree], or in the app's own
     * for null. The folders before keep their access: they hold the downloads
     * made until now.
     */
    fun setDownloadsFolder(tree: Uri?) {
        viewModelScope.launch(actionErrors) {
            if (tree != null) {
                val resolver = getApplication<Application>().contentResolver
                val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                // Local may read the same folder already, and earlier downloads may be in it.
                val before = resolver.persistedUriPermissions.find { it.uri == tree }
                val added = (if (before?.isReadPermission == true) 0 else Intent.FLAG_GRANT_READ_URI_PERMISSION) or
                    (if (before?.isWritePermission == true) 0 else Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                runPlaybackCatching {
                    withContext(Dispatchers.IO) {
                        resolver.takePersistableUriPermission(tree, access)
                        DocumentDownloadStorage(resolver, tree).check()
                    }
                }.onFailure { error ->
                    AppLog.w(TAG, "the picked downloads folder cannot be used: ${error.cause ?: error}")
                    if (added != 0) runPlaybackCatching { resolver.releasePersistableUriPermission(tree, added) }
                    val reason = (error as? DownloadStorageException)?.message ?: "Android gave no access to it."
                    mutableUi.update { it.copy(error = "That folder cannot be used for downloads. $reason") }
                    return@launch
                }
            }
            val value = tree?.toString().orEmpty()
            // Shown once it is saved: a new download goes where the store says.
            runPlaybackCatching { saves.inOrder { preferences.setDownloadsFolder(value) } }
                .onSuccess { mutableUi.update { it.copy(downloadsFolder = value) } }
                .onFailure { error ->
                    mutableUi.update { it.copy(error = "The downloads folder could not be saved: ${error.message}") }
                }
        }
    }

    private fun toast(text: String) = Toast.makeText(getApplication(), text, Toast.LENGTH_SHORT).show()

    /** Persists the watch position (throttled); near the end it clears it. */
    private fun maybeSaveProgress(mpv: MpvMetrics) {
        val origin = activeOrigin ?: return
        val state = mutableUi.value
        if (state.playingPath == null || state.seeking || mpv.seeking || playerEngine.isCachedSeekPending()) return
        if (reconnectJob?.isActive == true || restartJob?.isActive == true) return
        // During a file advance activeOrigin is the next file while mpv still
        // reports the one being left.
        if (autoAdvanceJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastProgressSaveAt < PROGRESS_SAVE_INTERVAL_MILLIS) return
        val position = mpv.positionSeconds
        if (position < RESUME_MIN_SECONDS) return
        lastProgressSaveAt = now
        val key = progressKey(origin)
        val duration = state.session?.durationSeconds ?: mpv.durationSeconds
        if (duration > 0 && position > duration - RESUME_END_WINDOW_SECONDS) {
            // Inside the credits window the file counts as fully played: pin
            // the entry at 100% rather than deleting it so history remains.
            persist { preferences.setPlaybackPosition(key, duration, duration) }
        } else {
            persist { preferences.setPlaybackPosition(key, position, duration.coerceAtLeast(0.0)) }
        }
    }

    /** Mirrors playback into the MediaSession and the notification bridge. */
    private fun updateMediaSession(mpv: MpvMetrics) {
        val session = mediaSession ?: return
        val state = mutableUi.value
        val title = state.playingPath?.substringAfterLast('/') ?: return
        val durationMillis =
            (((state.session?.durationSeconds ?: mpv.durationSeconds)) * 1000).roundToLong()
        val metadataKey = "$title|$durationMillis"
        if (metadataKey != publishedMetadataKey) {
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Upscale Relay")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMillis)
                    .build(),
            )
            publishedMetadataKey = metadataKey
        }
        val playing = !state.paused
        // Always offered: without chapters they restart and finish the file.
        val chapterActions =
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    // Out of sight only a tap on the notification goes on,
                    // which opens the app.
                    if (!appInForeground) {
                        PlaybackState.ACTION_STOP
                    } else {
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO or
                            PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or
                            PlaybackState.ACTION_STOP or chapterActions
                    },
                )
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    ((state.seekTargetSeconds ?: mpv.positionSeconds) * 1000).roundToLong(),
                    if (playing) 1f else 0f,
                )
                .build(),
        )
        PlaybackBridge.snapshot.value =
            PlaybackBridge.Snapshot(active = true, title = title, playing = playing, inSight = appInForeground)
    }

    private fun startMetrics(value: RelaySessionController?) {
        metricsJob?.cancel()
        startSystemMediaIntegration()
        lastReceivedBytes = 0L
        lastReceiveChangeAt = SystemClock.elapsedRealtime()
        lastPausedForCache = false
        lastDriftResyncAt = 0L
        rebufferTimestamps = emptyList()
        metricsStartedAt = SystemClock.elapsedRealtime()
        decoderDropsWindow = SystemClock.elapsedRealtime() to 0L
        metricsJob = viewModelScope.launch(actionErrors) {
            while (true) {
                val tracks = withContext(Dispatchers.IO) { playerEngine.trackSnapshot() }
                val metrics = playerEngine.snapshot()
                val sessionId = mutableUi.value.session?.sessionId ?: mutableUi.value.playingDownload?.id
                val subtitles = tracks.filter { it.type == MpvTrack.Type.SUBTITLE }
                if (sessionId != null && sessionId != trackDiagnosticsLoggedSession && tracks.isNotEmpty()) {
                    AppLog.i(
                        TAG,
                        "mpv tracks audio=${tracks.count { it.type == MpvTrack.Type.AUDIO }} " +
                            "subtitles=${subtitles.size} external=${tracks.count { it.external }}",
                    )
                    trackDiagnosticsLoggedSession = sessionId
                }
                if (
                    sessionId != null &&
                    subtitlePreferenceAppliedSession != sessionId &&
                    subtitles.isNotEmpty()
                ) {
                    playerEngine.selectSubtitleTrack(
                        if (mutableUi.value.subtitlesEnabled) {
                            subtitles.firstOrNull {
                                it.preferenceKey == mutableUi.value.preferredSubtitle
                            }?.id ?: subtitles.first().id
                        } else null,
                    )
                    subtitlePreferenceAppliedSession = sessionId
                }
                value?.updatePlayerBuffer(
                    PlayerBufferSnapshot(
                        metrics.cacheDurationMillis,
                        metrics.bitrateBitsPerSecond,
                        // Keeps the server filling the cache, however long that
                        // is at this stream's bitrate; until mpv holds a usable
                        // sample, the session keeps the target it has.
                        bufferTargetMillis = cacheTargetMillis(
                            mutableUi.value.cacheMib, metrics.cacheForwardBytes, metrics.cacheStateDurationMillis,
                        ),
                    ),
                )
                mutableUi.value = mutableUi.value.copy(mpvMetrics = metrics, tracks = tracks)
                if (value == null) readFileChapters(metrics)
                releaseSeekTargetIfCaughtUp(metrics)
                metricsTickCount += 1
                if (AppLog.active && metricsTickCount % 10 == 0L) {
                    val transport = value?.stats?.value
                    AppLog.fileOnly(
                        'I',
                        "telem",
                        "pos=%.1fs %s/%s hwdec=%s drops=%d/%d av=%.1fms cache=%dms queue=%dMB rx=%.0fMbps rebuf=%s".format(
                            metrics.positionSeconds,
                            mutableUi.value.sessionState,
                            mutableUi.value.playerState,
                            metrics.hardwareDecoder.ifEmpty { "-" },
                            metrics.decoderDroppedFrames,
                            metrics.outputDroppedFrames,
                            metrics.avSyncSeconds * 1000,
                            metrics.cacheDurationMillis,
                            (transport?.queuedBytes ?: 0) / (1024 * 1024),
                            transport?.averageMegabitsPerSecond ?: 0.0,
                            metrics.pausedForCache,
                        ),
                    )
                }
                updateMediaSession(metrics)
                maybeSaveProgress(metrics)
                restorePausedPosition()
                if (value != null) handleWatchdogs(value.stats.value, metrics)
                // Catches a change that came while a load was under way.
                reloadIfHdrStale()
                writeDiagnostics(value?.stats?.value ?: TransportStats(), metrics)
                delay(1_000)
            }
        }
    }

    /** The chapters of a file that plays without a session to name them. */
    private suspend fun readFileChapters(metrics: MpvMetrics) {
        val state = mutableUi.value
        if (state.session != null || state.fileChapters.isNotEmpty() || metrics.durationSeconds <= 0) return
        val chapters = withContext(Dispatchers.IO) { playerEngine.chapterSnapshot() }
        if (chapters.isEmpty()) return
        mutableUi.update {
            it.copy(fileChapters = chapters.map { mark -> ChapterInfo(mark.startSeconds, null, mark.title.ifBlank { null }) })
        }
    }

    /**
     * Publishes mpv's landed position and updates the buffer snapshot that the
     * 500 ms reporter sends next once an in-cache forward seek finishes
     * decoding, instead of waiting up to a second for the periodic metrics tick.
     */
    private fun refreshAfterCachedSeek() {
        val state = mutableUi.value
        if (state.playingPath == null || state.directLocalFallback || closingJob?.isActive == true) return
        val metrics = playerEngine.snapshot()
        controller?.updatePlayerBuffer(
            PlayerBufferSnapshot(
                metrics.cacheDurationMillis,
                metrics.bitrateBitsPerSecond,
                bufferTargetMillis = cacheTargetMillis(
                    state.cacheMib, metrics.cacheForwardBytes, metrics.cacheStateDurationMillis,
                ),
            ),
        )
        mutableUi.update { it.copy(mpvMetrics = metrics) }
        releaseSeekTargetIfCaughtUp(metrics)
        updateMediaSession(metrics)
    }

    /**
     * Hands the seek bar back to mpv once its reported position has caught up
     * with the committed seek target (or the reload clearly went elsewhere).
     */
    private fun releaseSeekTargetIfCaughtUp(mpv: MpvMetrics) {
        val target = mutableUi.value.seekTargetSeconds ?: return
        // Without a stream it waits for the next one (PlaybackControl.seekLater).
        if (!playback.ready || mutableUi.value.seeking || seekJob?.isActive == true) return
        val caughtUp = mutableUi.value.playerState == MpvPlaybackState.PLAYING &&
            !mpv.seeking &&
            !playerEngine.isCachedSeekPending() &&
            kotlin.math.abs(mpv.positionSeconds - target) < SEEK_TARGET_SNAP_SECONDS
        val expired = SystemClock.elapsedRealtime() - seekTargetSetAt > SEEK_TARGET_TIMEOUT_MILLIS
        if (caughtUp || (expired && controller?.seekProgressIdleMillis() == null)) {
            mutableUi.update { it.copy(seekTargetSeconds = null) }
        }
    }

    /**
     * Client-side stall detection plus capability/sustain warnings, evaluated
     * once per metrics tick during relay playback.
     */
    private fun handleWatchdogs(transport: TransportStats, mpv: MpvMetrics) {
        val now = SystemClock.elapsedRealtime()
        val state = mutableUi.value
        val seekIdleMillis = controller?.seekProgressIdleMillis()

        // Stalled connection: mpv is starved and the downlink byte counter has
        // not moved. A healthy watermark pause keeps mpv's cache full, so
        // requiring paused_for_cache avoids false positives. A resume in
        // progress bounds its own wait, and the window starts afresh once it
        // ends, so the server has time to refill a buffer the dropout drained.
        val resuming = controller?.resuming?.value == true
        if (transport.receivedBytes != lastReceivedBytes || resuming) {
            lastReceivedBytes = transport.receivedBytes
            lastReceiveChangeAt = now
        } else if (
            now - lastReceiveChangeAt > STALL_TIMEOUT_MILLIS &&
            state.sessionState == SessionState.PLAYING &&
            (seekIdleMillis == null || seekIdleMillis > 60_000) &&
            !state.paused && mpv.pausedForCache &&
            reconnectJob?.isActive != true && restartJob?.isActive != true
        ) {
            lastReceiveChangeAt = now
            AppLog.w(TAG, "stall watchdog: no media for ${STALL_TIMEOUT_MILLIS / 1000}s while PLAYING")
            val failure = FailureDetail(
                summary = "no media received for ${STALL_TIMEOUT_MILLIS / 1000} s",
                exceptionType = MediaStalledException::class.qualifiedName.orEmpty(),
                kind = FailureKind.MEDIA_STALLED,
            )
            if (!maybeAutoResume(failure)) {
                mutableUi.update { it.copy(error = failureMessage(failure)) }
            }
        }

        // A/V gap: MediaCodec cannot decode without its output Surface, so
        // anything that takes it away — Picture-in-Picture, backgrounding, a
        // Surface teardown — lets video run ahead of the audio clock while the
        // player is away. Measured at 24.9 s after twenty seconds in PiP. mpv
        // cannot close that by seeking, because the relay stream is a live
        // one-shot socket, so it converges by running a track off speed for
        // about as long as the gap itself: tens of seconds of stutter and
        // dropped frames. A fresh epoch at the audio position — what the user
        // actually heard, so nothing is skipped — costs about a second.
        //
        // This lives here rather than on a lifecycle callback because PiP
        // never stops the Activity, so onStart/onStop do not see it at all.
        //
        // The measure is mpv's own A/V synchronisation error, not the distance
        // between the position and audio readouts: a user-set audio delay
        // separates those two permanently, and comparing them directly would
        // read a standing delay as a fault and reload the epoch on a loop
        // forever. mpv applies the delay and reports the residual error, which
        // stays microscopic whether or not one is set.
        //
        // Leaving the app takes the Surface a moment before the pause comes.
        // The picture then runs ahead, and a reload would wait for a Surface.
        //
        // Session warm-up (empty cache before the first rendered frame, cold
        // pipeline right after a restart) is excluded, here and by the
        // rebuffer warning below.
        val steadyState = state.sessionState == SessionState.PLAYING &&
            now - metricsStartedAt > 15_000
        if (
            steadyState && !state.paused && !state.directLocalFallback &&
            state.reconnecting == null && reconnectJob?.isActive != true && !resuming &&
            restartJob?.isActive != true && seekJob?.isActive != true &&
            !mpv.seeking && !playerEngine.isCachedSeekPending() && playerEngine.hasSurface() &&
            mpv.audioPtsSeconds > 0.0 && mpv.positionSeconds > 0.0 &&
            now - lastDriftResyncAt > DRIFT_RESYNC_COOLDOWN_MILLIS
        ) {
            val error = kotlin.math.abs(mpv.avSyncSeconds)
            if (error >= DRIFT_RESYNC_MIN_SECONDS) {
                lastDriftResyncAt = now
                AppLog.i(TAG, "resyncing playback: %.1fs A/V error".format(error))
                seekTo(mpv.audioPtsSeconds, allowCache = false)
            }
        }

        // Server-sustain warning: repeated real rebuffers in a short window.
        if (steadyState && mpv.pausedForCache && !lastPausedForCache) {
            rebufferTimestamps = (rebufferTimestamps + now).filter { now - it < 90_000 }
            if (rebufferTimestamps.size >= 2 && state.performanceWarning == null && !warningDismissed) {
                val session = state.relaySession
                val sessionModel = session?.model ?: state.selectedModel
                val skippedByBounds = session?.modelSkippedByBounds == true
                val isAutoModel = state.capabilities?.models
                    ?.firstOrNull { it.name == sessionModel }?.auto == true
                AppLog.w(
                    TAG,
                    "sustain warning: repeated rebuffers with $sessionModel/${state.qualityTier}" +
                        if (skippedByBounds) " (model skipped by bounds)" else "",
                )
                mutableUi.update {
                    it.copy(
                        performanceWarning = sustainWarning(
                            sessionModel = sessionModel,
                            qualityTier = state.qualityTier,
                            modelSkippedByBounds = skippedByBounds,
                            isAutoModel = isAutoModel,
                        ),
                    )
                }
            }
        }
        lastPausedForCache = mpv.pausedForCache

        // Device-sustain warning: sustained hardware decoder drops.
        if (now - decoderDropsWindow.first >= 60_000) {
            decoderDropsWindow = now to mpv.decoderDroppedFrames
        } else if (
            mpv.decoderDroppedFrames - decoderDropsWindow.second >= 60 &&
            state.performanceWarning == null && !warningDismissed
        ) {
            AppLog.w(TAG, "sustain warning: decoder drops at ${state.qualityTier}")
            mutableUi.update {
                it.copy(
                    performanceWarning =
                        "This tablet's decoder is dropping frames at ${state.qualityTier}. " +
                            "A lower-bandwidth quality should play more smoothly.",
                )
            }
        }
    }

    private suspend fun writeDiagnostics(transport: TransportStats, mpv: MpvMetrics) =
        withContext(Dispatchers.IO) {
            val state = mutableUi.value
            val report = buildJsonObject {
                put("generated_at", Instant.now().toString())
                put("session_started_at", sessionStartedAt?.toString() ?: "")
                put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("android_sdk", Build.VERSION.SDK_INT)
                put("build_fingerprint", Build.FINGERPRINT)
                put("mpv_version", playerVersions["mpv"].orEmpty())
                put("ffmpeg_version", playerVersions["ffmpeg"].orEmpty())
                put("server", state.playingDownload?.let { "${it.host}:${it.port}" } ?: "${state.host}:${state.port}")
                put("file", state.playingPath ?: "")
                put(
                    "source",
                    if (state.playingDownload != null) "download" else if (state.localPlayback) "local" else "server_file",
                )
                // The settings further down are those of now. A download has its own.
                put("download_request", state.playingDownload?.request ?: JsonNull)
                put("direct_local_fallback", state.directLocalFallback)
                put("session_state", state.sessionState.name)
                put("player_state", state.playerState.name)
                put("hwdec_current", mpv.hardwareDecoder)
                put("codec", mpv.codec)
                put("audio_codec", mpv.audioCodec)
                put("coded_width", mpv.codedWidth)
                put("coded_height", mpv.codedHeight)
                // What the server sent (PROTOCOL.md §3.5, §3.6) and what mpv reads it as.
                val session = state.relaySession
                put("downlink_bit_depth", session?.downlinkBitDepth)
                put("downlink_color", session?.downlinkColor?.toJson() ?: JsonNull)
                put("downlink_dolby_vision", session?.downlinkDolbyVision)
                put("downlink_mapping", session?.downlinkMapping?.toJson() ?: JsonNull)
                put("source_bit_depth", session?.sourceBitDepth)
                put("video_pixelformat", mpv.videoPixelFormat)
                put("video_hw_pixelformat", mpv.videoHwPixelFormat)
                put("video_gamma", mpv.videoGamma)
                put("video_primaries", mpv.videoPrimaries)
                put("video_sig_peak", mpv.videoSignalPeak)
                put("fps", mpv.framesPerSecond)
                put("bitrate_bps", mpv.bitrateBitsPerSecond)
                put("mpv_cache_ms", mpv.cacheDurationMillis)
                put("output_dropped_frames", mpv.outputDroppedFrames)
                put("decoder_dropped_frames", mpv.decoderDroppedFrames)
                put("paused_for_cache", mpv.pausedForCache)
                put("paused", mpv.paused)
                put("position_s", mpv.positionSeconds)
                put("duration_s", mpv.durationSeconds)
                put("source_duration_s", state.session?.durationSeconds ?: 0.0)
                put("audio_pts_s", mpv.audioPtsSeconds)
                put("avsync_s", mpv.avSyncSeconds)
                put("audio_delay_s", mpv.audioDelaySeconds)
                put("subtitle_delay_s", mpv.subtitleDelaySeconds)
                put("cache_buffering_percent", mpv.cacheBufferingPercent)
                put("seeking", mpv.seeking)
                put("core_idle", mpv.coreIdle)
                put("received_bytes", transport.receivedBytes)
                put("received_packets", transport.receivedPackets)
                put("average_mbps", transport.averageMegabitsPerSecond)
                put("queue_bytes", transport.queuedBytes)
                put("queue_packets", transport.queuedPackets)
                put("reported_buffer_ms", transport.reportedBufferMillis)
                put("cache_mib", state.cacheMib)
                put("buffer_target_ms", transport.bufferTargetMillis)
                put("server_buffer_target_ms", session?.bufferTargetMillis)
                put("cache_forward_bytes", state.mpvMetrics.cacheForwardBytes)
                put("session_resumable", session?.resumeToken != null)
                put("control_resuming", state.resumingConnection)
                put("selected_model", state.selectedModel)
                put("session_model", session?.model)
                put("model_skipped_by_bounds", session?.modelSkippedByBounds == true)
                put("source_width", session?.sourceSize?.width)
                put("source_height", session?.sourceSize?.height)
                put("quality_tier", state.qualityTier)
                put("fit_mode", state.fitMode)
                put("resize_algorithm", state.session?.resizeAlgorithm ?: "server-default")
                put("deband_enabled", state.debandEnabled)
                put("ten_bit_video", state.tenBitVideo)
                put("hdr_output_setting", state.hdrOutput)
                put("hdr_output_available", playerEngine.canPresentHdr())
                put("display_hdr", state.displayHdr.hdr)
                put("display_peak_nits", state.displayHdr.peakNits)
                put("power_save", state.powerSave)
                put("display_target", displayTarget(state, session?.hdrSource).toJson())
                put("video_output", state.videoOutput.describe())
                put("gestures_enabled", state.gesturesEnabled)
                put("auto_resume_count", resumeCount)
                put("auto_play_next_enabled", state.autoPlayNext)
                put("reconnecting", state.reconnecting != null)
                put("performance_warning", state.performanceWarning ?: "")
                put("audio_track_count", state.tracks.count { it.type == MpvTrack.Type.AUDIO })
                put("subtitle_track_count", state.tracks.count { it.type == MpvTrack.Type.SUBTITLE })
                put("external_track_count", state.tracks.count { it.external })
            }
            diagnosticsFile.write(report.toString())
        }

    private suspend fun stopPlayerForDisposal(preserveTrackChoices: Boolean = false) {
        try {
            if (preserveTrackChoices) playerEngine.prepareReload() else playerEngine.stop()
            playerEngine.awaitIdle()
        } catch (error: Throwable) {
            // A native timeout must not orphan the remote session. Retire all
            // controller owners, but never continue into a replacement load.
            try {
                disposeController()
            } catch (cleanupError: Throwable) {
                if (cleanupError !== error) cleanupError.addSuppressed(error)
                throw cleanupError
            }
            throw error
        }
    }

    /**
     * The release barrier for a session whose teardown went unacknowledged:
     * called on a live connection before every new session. Returns at once
     * when nothing is outstanding. Otherwise it waits, bounded, for the server
     * to report that session gone. If the server still holds it, or its
     * cleanup failed, this is the hard stop a missing acknowledgement always
     * was, and no replacement is opened behind it. A connection that drops
     * while asking leaves the question open for the next one.
     */
    private suspend fun confirmPriorRelease(active: RelaySessionController) {
        val pending = unconfirmedRelease ?: return
        val sessionId = pending.sessionId
        val issuingAddress = active.host == pending.host && active.port == pending.port
        try {
            active.awaitReleased(
                sessionId,
                // Another name for the server cannot take a held session over
                // (the token stays with its address), so /status alone has to
                // outlast the hold there.
                timeoutMillis = RelaySessionController.RELEASE_CONFIRM_TIMEOUT_MILLIS +
                    if (issuingAddress || pending.resumeToken == null) 0 else pending.graceMillis,
                // Only to the host and port that issued it, never to another
                // name for the server (PROTOCOL.md §1.1 step 0).
                resumeToken = pending.resumeToken.takeIf { issuingAddress },
                issuerServerId = pending.serverId,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val refused = error is RelayServerException && error !is PairingRequiredException
            if (refused || error is TeardownUnconfirmedException) {
                AppLog.e(TAG, "server did not confirm the release of session $sessionId: ${error.message}")
                cleanupFailure = error
            }
            throw error
        }
        // Whichever server this is gets asked, since one server can be reached
        // under two addresses. Only the address the session was opened on
        // settles it, though: a different server not holding it says nothing.
        if (active.host != pending.host || active.port != pending.port) return
        unconfirmedRelease = null
        AppLog.i(TAG, "server confirmed the release of session $sessionId")
    }

    private suspend fun disposeController() = withContext(NonCancellable + Dispatchers.IO) {
        disposalMutex.withLock {
            // A cancelled collector can still publish one last value until its
            // cancellation is observed.  Wait for it before installing a new
            // controller so an old FAILED state cannot overwrite a successful
            // retry's BROWSING state.
            controllerCollectors?.cancelAndJoin()
            controllerCollectors = null
            val current = controller
            controller = null
            if (current != null) {
                val sessionId = current.sessionId
                try {
                    current.teardown()
                } catch (error: Throwable) {
                    if (error is TeardownUnconfirmedException && sessionId != null) {
                        // Not a failure yet: the next connection asks the
                        // server whether this session is gone before it opens
                        // another. Without an id there is nothing to ask about.
                        AppLog.i(TAG, "session $sessionId closed without the server's acknowledgement (${error.cause?.message}); it will be confirmed before the next session")
                        unconfirmedRelease = UnconfirmedRelease(
                            sessionId, current.host, current.port, current.resumeToken, current.sessionServerId,
                            current.sessionGraceMillis,
                        )
                    } else {
                        cleanupFailure = error
                        throw error
                    }
                } finally {
                    current.close()
                }
            }
            mutableUi.update { it.copy(seekProgress = null, openingProgress = null) }
        }
    }

    override fun onCleared() {
        playerEngine.cachedSeekCompletedListener = null
        stopSystemMediaIntegration()
        // The app may have been opened again before this one was cleared, and
        // the newer view model has then taken them over.
        if (PlaybackBridge.controls === bridgeControls) PlaybackBridge.controls = null
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        discovery.stop()
        saves.close()
        connectivityCallback?.let { callback ->
            val connectivity =
                getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            runPlaybackCatching { connectivity.unregisterNetworkCallback(callback) }
        }
        powerSaveReceiver?.let { receiver ->
            runPlaybackCatching { getApplication<Application>().unregisterReceiver(receiver) }
        }
        // Native/network owners may take seconds to stop. Keep the main
        // thread responsive while cleanup outlives the cancelled ViewModel scope.
        CoroutineScope(Dispatchers.IO).launch {
            try {
                settingsJob?.cancelAndJoin()
                closingJob?.cancelAndJoin()
                openingJob?.cancelAndJoin()
                quietConnectJob?.cancelAndJoin()
                autoAdvanceJob?.cancelAndJoin()
                reconnectJob?.cancelAndJoin()
                restartJob?.cancelAndJoin()
                metricsJob?.cancelAndJoin()
                seekJob?.cancelAndJoin()
            } catch (error: Throwable) {
                AppLog.w(TAG, "final action retirement failed: ${error.message}")
            } finally {
                runPlaybackCatching {
                    playerEngine.stop()
                    playerEngine.awaitIdle()
                }.onFailure { AppLog.w(TAG, "final player stop failed: ${it.message}") }
                runPlaybackCatching { disposeController() }
                    .onFailure { AppLog.w(TAG, "final session cleanup failed: ${it.message}") }
                try {
                    localDocumentServer?.close()
                } finally {
                    playerEngine.close()
                }
            }
        }
        super.onCleared()
    }

    companion object {
        private const val TAG = "RelayAndroid"
        private const val STALL_TIMEOUT_MILLIS = 15_000L
        private const val PROGRESS_SAVE_INTERVAL_MILLIS = 5_000L
        private const val RESUME_MIN_SECONDS = 10.0
        private const val RESUME_END_WINDOW_SECONDS = 90.0
        private const val PREVIOUS_FILE_REPEAT_MILLIS = 4_000L
        private const val SEEK_TARGET_SNAP_SECONDS = 8.0

        /**
         * Below this an A/V gap costs less to let mpv absorb than a reload
         * does. A rotation or a glance at the shade never reaches it.
         */
        private const val DRIFT_RESYNC_MIN_SECONDS = 2.0

        /** Keeps a gap that survives one reload from reloading on a loop. */
        private const val DRIFT_RESYNC_COOLDOWN_MILLIS = 15_000L

        /** How long the player keeps a new size before the stream is made anew for it. */
        private const val PLAYER_RESIZE_SETTLE_MILLIS = 1_500L

        /** Keeps a display that flips back and forth (or a reload that fails) from reloading on a loop. */
        private const val HDR_RELOAD_COOLDOWN_MILLIS = 10_000L
        private const val SEEK_TARGET_TIMEOUT_MILLIS = 15_000L
        private const val AUTO_ADVANCE_END_WINDOW_SECONDS = 60.0
        private const val AUTO_ADVANCE_MAX_PAGES = 20
        private const val RESTORE_MAX_EXTRA_PAGES = 10
        private const val NETWORK_WAIT_MILLIS = 10_000L
        private const val LIBRARY_CACHE_WRITE_DELAY_MILLIS = 500L

        /** The deep colour to ask for at the player's size (downlinkDepthFor). */
        private fun downlinkDepth(state: RelayUiState): HighBitDepth? =
            downlinkDepthFor(state.tenBitVideo, decodesHevcMain10(state.display))
    }

    /** Every save goes through here: in order, and never fatal (SaveQueue). */
    private fun persist(block: suspend () -> Unit) = saves.save(block)

    /**
     * Storage that takes no writes costs the user their changes, not their
     * video: a note that goes away by itself, never the error screen.
     */
    private fun reportFailedSave(error: Throwable, first: Boolean) {
        if (!first) return
        AppLog.e(TAG, "settings and progress are not being saved: ${error.message}")
        viewModelScope.launch {
            Toast.makeText(
                getApplication(),
                "Settings and progress could not be saved. Check the free storage.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}

enum class TabletDestination { SERVER, LOCAL, DOWNLOADS, RECENT, SETTINGS }

/** File-picker ordering: alphabetical, or newest first by modification time. */
enum class LibrarySort { NAME, DATE }

data class RelayUiState(
    val host: String = "",
    val port: String = "8590",
    /** The size the server makes the video for: the window's, or the last one before Picture-in-Picture. */
    val display: DisplaySize = DisplaySize(2960, 1848),
    val playerWindow: PlayerWindow = PlayerWindow.FULL_SCREEN,
    /** What [display] is in full screen; null until the Activity has said, which it does before it shows anything. */
    val fullScreen: DisplaySize? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val pairing: PairingRequest? = null,
    val sessionState: SessionState = SessionState.DISCONNECTED,
    val playerState: MpvPlaybackState = MpvPlaybackState.IDLE,
    val capabilities: Capabilities? = null,
    val libraryRoot: LibraryNode? = null,
    val currentDirectory: LibraryNode? = null,
    val directoryStack: List<LibraryNode> = emptyList(),
    val directoryCursorStack: List<String?> = emptyList(),
    val libraryNextCursor: String? = null,
    val libraryLoading: Boolean = false,
    val endpoint: String? = null,
    val session: SessionInfo? = null,
    val playingPath: String? = null,
    val sessionDescription: String = "",
    val transportStats: TransportStats = TransportStats(),
    val mpvMetrics: MpvMetrics = MpvMetrics(),
    val qualityTier: String = "lossless-hevc",
    val fitMode: String = "fit",
    val resizeAlgorithm: String = "",
    val debandEnabled: Boolean = false,
    val tenBitVideo: Boolean = false,
    // "Show HDR videos in HDR", and the two other things that decide it
    // (displayTargetFor): the Activity's display, the battery saver.
    val hdrOutput: Boolean = true,
    val displayHdr: DisplayHdr = DisplayHdr.SDR,
    val powerSave: Boolean = false,
    // How mpv presents the picture now.
    val videoOutput: VideoOutput = VideoOutput.Sdr,
    // "Cache size", in MiB: one of CACHE_CHOICES_MIB.
    val cacheMib: Int = CACHE_DEFAULT_MIB,
    // The control connection was lost and the session is being resumed on a
    // new one (PROTOCOL.md §1.2); playback goes on from the buffer meanwhile.
    val resumingConnection: Boolean = false,
    val paused: Boolean = false,
    val seeking: Boolean = false,
    val seekPreviewSeconds: Double? = null,
    // The last committed seek target. Keeps the seek bar at the user's chosen
    // position while the relay session restarts, instead of mirroring mpv's
    // transient 0:00 during the reload.
    val seekTargetSeconds: Double? = null,
    val tracks: List<MpvTrack> = emptyList(),
    val preferencesLoaded: Boolean = false,
    val destination: TabletDestination = TabletDestination.SERVER,
    val selectedLibraryNode: LibraryNode? = null,
    val selectedModel: String = "",
    val subtitlesEnabled: Boolean = true,
    val preferredSubtitle: String = "",
    val diagnosticsVisible: Boolean = false,
    val gesturesEnabled: Boolean = true,
    val librarySort: LibrarySort = LibrarySort.NAME,
    // The current server's recents, as library paths.
    val recentPaths: List<String> = emptyList(),
    val recentLocalUris: List<String> = emptyList(),
    val recentLocalRootUris: List<String> = emptyList(),
    // Saved watch state keyed like progressKey (serverHistoryKey/"local:<uri>"),
    // for the percentage + last-played labels in the file lists.
    val playbackProgress: Map<String, PlaybackProgress> = emptyMap(),
    // The server whose watch state and recents are shown (serverHistoryScope).
    val historyScope: String = "",
    val playbackHistoryLimit: Int = MAX_POSITIONS,
    val skipSeconds: Int = DEFAULT_SKIP_SECONDS,
    val localDirectoryName: String? = null,
    val localEntries: List<LocalDocumentEntry> = emptyList(),
    val localCanGoUp: Boolean = false,
    val localPlayback: Boolean = false,
    // mpv plays a whole file from this device: the original after its relay
    // failed, or playingDownload.
    val directLocalFallback: Boolean = false,
    val playingDownload: Download? = null,
    // What mpv found in such a file, when no session names its chapters.
    val fileChapters: List<ChapterInfo> = emptyList(),
    val downloads: List<Download> = emptyList(),
    // The picked folder's Uri; empty for the app's own.
    val downloadsFolder: String = "",
    val autoPlayNext: Boolean = true,
    val reconnecting: ReconnectStatus? = null,
    // Server loading text while open_session runs (TensorRT engine build).
    val openingProgress: String? = null,
    val seekProgress: SeekProgress? = null,
    val performanceWarning: String? = null,
    val backupStatus: BackupStatus? = null,
    val discoveredServers: List<DiscoveredServer> = emptyList(),
    val displayResampleSync: Boolean = false,
    val interpolationEnabled: Boolean = false,
    val interpolationScaler: String = "oversample",
    val fileLoggingEnabled: Boolean = false,
    val logFileName: String? = null,
)

/**
 * Where the user is in the file, for anything that moves relative to it or
 * resumes from it: skips, chapter steps, a reconnect, a settings restart, the
 * hand-over to the original file.
 *
 * Every seek reloads the stream, and from the reload until the new stream
 * starts playing mpv's reported position is zero. Reading that would turn a
 * second "back 1:25" into a jump to the start of the file and resume a
 * reconnect from 0:00. A committed seek target stands in for the gap, as it
 * already does on the seek bar.
 */
internal fun RelayUiState.userPositionSeconds(): Double =
    seekTargetSeconds ?: mpvMetrics.positionSeconds

internal val RelayUiState.chapters: List<ChapterInfo>
    get() = session?.chapters ?: fileChapters

/** Whether no relay stream carries what is played, nor will: there is nothing to reconnect or restart. */
internal val RelayUiState.playsWithoutRelay: Boolean
    get() = directLocalFallback || playingDownload != null

/** Whether the player can go on to another file: only the original after a failed relay has nothing to open one with. */
internal val RelayUiState.canChangeFile: Boolean
    get() = !directLocalFallback || playingDownload != null

/**
 * The state once the player is down. Taking it down lasts a second or so, and
 * the user can open the next video meanwhile. That one ([newerOpen]) waits for
 * the end of it with its own file and busy flag set, which stay.
 */
internal fun RelayUiState.closed(newerOpen: Boolean): RelayUiState = copy(
    busy = newerOpen && busy,
    playingPath = playingPath.takeIf { newerOpen },
    paused = newerOpen && paused,
    endpoint = null,
    session = null,
    seeking = false,
    seekPreviewSeconds = null,
    seekTargetSeconds = null,
    localPlayback = false,
    directLocalFallback = false,
    playingDownload = playingDownload.takeIf { newerOpen },
    fileChapters = emptyList(),
    reconnecting = null,
    performanceWarning = null,
)

/** What the player is re-establishing its session for, shown while it does. */
data class ReconnectStatus(val reason: String)

/** Outcome of the last backup export/import, shown in the Settings card. */
data class BackupStatus(val message: String, val failed: Boolean = false)

private val MpvTrack.preferenceKey: String get() = "$language\u001f$title"

/** Coroutine cancellation retires an action; it is never a UI failure callback. */
internal inline fun <T> runPlaybackCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (timeout: TimeoutCancellationException) {
    Result.failure(timeout)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}
