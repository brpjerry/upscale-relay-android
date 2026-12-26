package org.upscalerelay.player.mpv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class MpvPlayerEngine(context: Context) : MPVLib.EventObserver, MPVLib.LogObserver, AutoCloseable {
    private val applicationContext = context.applicationContext

    /** Optional mirror for forwarded (already URL-redacted) mpv log lines. */
    @Volatile
    var logSink: ((level: Int, line: String) -> Unit)? = null
    private val lock = Any()
    // load/stop/add/destroy must never overtake a blocking external demuxer
    // command. Keep HTTP work off both the main and mpv event threads.
    private val commands = Executors.newSingleThreadExecutor { task ->
        Thread(task, "relay-mpv-commands").apply { isDaemon = true }
    }
    private val mutableState = MutableStateFlow(MpvPlaybackState.CREATED)
    val state: StateFlow<MpvPlaybackState> = mutableState.asStateFlow()
    private var initialized = false

    /** mpv's demuxer cache (setCacheSize); 768 MiB, the "Cache size" default, until the app sets it. */
    private var cacheBytes = DEFAULT_CACHE_BYTES
    private var initializationStarted = false
    private var closed = false
    private var attachedSurface: Surface? = null
    private var pendingLoad: MpvLoadRequest? = null
    private var reloading = false
    private var metrics = MpvMetrics()
    /** Original media still waiting to be attached to the running epoch. */
    private var pendingExternalMedia: ExternalMedia? = null
    /** Relay branch still waiting for its first PLAYBACK_RESTART. */
    private var pendingRelayMode: RelayAuxMode? = null
    /** True from the attach being dispatched until its commands have run. */
    private var attachInFlight = false
    /** True while the active load is a relay loopback epoch (not direct local). */
    private var activeRelayLoad = false
    /** True once the current relay epoch's initial pause hold has been released. */
    private var epochReleased = false
    /** Last finite `time-pos` observed for the current stream; null before the first report. */
    private var observedTimePos: Double? = null
    /** Latest `demuxer-cache-state` node reported for the current stream. */
    private var demuxerCacheState: DemuxerCacheState? = null
    private val cachedSeek = CachedSeekCoordinator(lock = lock)
    private val pausedPosition = PausedPosition()
    private var outputBackAtNanos = 0L
    /** Bumped by every load/stop so a late attach cannot target a retired one. */
    private var loadGeneration = 0L
    private var nativeGeneration = -1L
    private var awaitingStart = true
    /** The caller's pause intent, applied once the attach releases the hold. */
    private var callerPaused = false
    // Track choices the caller made for the current file. Re-applied whenever
    // the original media is re-attached, so a seek does not silently revert to
    // whichever track mpv would pick on its own.
    private var chosenAudio: RememberedTrack? = null
    private var audioChoiceMade = false
    private var chosenSubtitle: RememberedTrack? = null
    private var subtitleChoiceMade = false
    private var defaultSubtitleFontsDirectory = ""

    // HDR output (VideoOutput). The surface view gives mpv the Surface for
    // the output a load asks for; a load whose output the attached Surface
    // does not carry waits for that, as a load waits for any Surface.
    /** What the current or pending load asks for. */
    private var requested: VideoOutput = VideoOutput.Sdr
    /** What the attached Surface carries, and mpv's options are set for. */
    private var attachedOutput: VideoOutput = VideoOutput.Sdr
    /**
     * False while mpv draws at less than its view's size: an HDR relay made
     * in a small window (PiP, split screen) and kept through the resize. The
     * next load asks the view for one at the view's size.
     */
    private var attachedCoversView = true
    /**
     * A PQ load had to play on the SDR surface: no HDR relay could be made.
     * Until a new Surface, the app names an SDR display again, so the server
     * maps Dolby Vision and HDR10+ for what is really shown.
     */
    private var hdrUnavailable = false
    /** mpv's start-up `sub-use-margins`, and whether it is switched off now. */
    private var subUseMarginsDefault = "yes"
    private var subtitlesInPicture = false
    /** mpv's start-up values of the options the outputs change. */
    private var outputDefaults: Map<String, String> = emptyMap()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mutablePresentedOutput = MutableStateFlow<VideoOutput>(VideoOutput.Sdr)

    /**
     * The output mpv's VO is set up for: Pq while it is on an HDR relay. That
     * stays so after [stop] (the relay stays attached until a load asks for
     * the SDR surface), so idle it says what the next HDR load reuses, not
     * that a picture is shown.
     */
    val presentedOutput: StateFlow<VideoOutput> = mutablePresentedOutput.asStateFlow()

    /**
     * Called on the main thread when a load asks for an output the attached
     * Surface does not carry, or the Surface is smaller than the view. The
     * surface view answers with [attachSurface].
     */
    @Volatile
    var outputRequestListener: (() -> Unit)? = null

    /**
     * Called on the main thread once a load's picture is on screen
     * (PLAYBACK_RESTART), when [pictureBounds] describes it: the surface view
     * fits an HDR relay's layer to it again.
     */
    @Volatile
    var pictureListener: (() -> Unit)? = null

    /**
     * Called on the main thread once a cached forward seek finishes landing
     * within the active epoch, so the app can publish the new position and
     * updated buffer level without waiting for the next periodic metrics tick.
     */
    @Volatile
    var cachedSeekCompletedListener: (() -> Unit)? = null

    /** Blocking: callers initialize on IO while the preceding owner retires. */
    fun initialize() {
        synchronized(lock) {
            check(!closed) { "player is closed" }
            if (initialized) return
            check(!initializationStarted) { "player initialization already started" }
            initializationStarted = true
        }
        // The pinned JNI owns a process-global g_mpv and aborts the process on
        // duplicate create. Never hold this engine's UI lock while waiting for
        // the previous Activity's asynchronous native cleanup.
        nativeInstance.acquire()
        var created = false
        try {
            synchronized(lock) {
                check(!closed) { "player is closed" }
                MPVLib.create(applicationContext)
                created = true
                setInitialOptions()
                MPVLib.init()
                defaultSubtitleFontsDirectory = MPVLib.getPropertyString("sub-fonts-dir").orEmpty()
                subUseMarginsDefault = MPVLib.getPropertyString("sub-use-margins") ?: subUseMarginsDefault
                outputDefaults = OUTPUT_OPTIONS.mapNotNull { name ->
                    MPVLib.getPropertyString(name)?.let { name to it }
                }.toMap()
                observeMetrics()
                MPVLib.addObserver(this)
                MPVLib.addLogObserver(this)
                initialized = true
                mutableState.value = MpvPlaybackState.IDLE
            }
        } catch (error: Throwable) {
            try {
                if (created) {
                    MPVLib.removeLogObserver(this)
                    MPVLib.removeObserver(this)
                    MPVLib.destroy()
                }
            } finally {
                nativeInstance.release()
            }
            throw error
        }
    }

    fun load(request: RelayLoad) = synchronized(lock) {
        check(initialized && !closed) { "The video player is not running." }
        require(request.streamUrl.startsWith("tcp://127.0.0.1:")) {
            "mpv input must be the private loopback stream"
        }
        when (request.auxMode) {
            RelayAuxMode.EXTERNAL, RelayAuxMode.EXTERNAL_SUBTITLES -> require(
                request.externalMedia?.url?.startsWith("http://") == true ||
                    request.externalMedia?.url?.startsWith("https://") == true,
            ) { "external relay media must be served over HTTP" }
            RelayAuxMode.MUXED, RelayAuxMode.NONE -> require(request.externalMedia == null) {
                "this relay load must not attach external media"
            }
        }
        val load = MpvLoadRequest(request.streamUrl, request, null)
        mutableState.value = MpvPlaybackState.LOADING
        loadOn(request.output, load)
    }

    /**
     * Plays a complete file on this device. [output] is PQ only for a file
     * that is HDR, on a display that shows it. After [prepareReload] it is the
     * same file once more: the tracks chosen for it stay.
     */
    fun loadDirect(
        url: String,
        startSeconds: Double = 0.0,
        output: VideoOutput = VideoOutput.Sdr,
    ) = synchronized(lock) {
        check(initialized && !closed) { "The video player is not running." }
        require(url.startsWith("http://127.0.0.1:")) { "direct local input must use the private HTTP bridge" }
        val request = MpvLoadRequest(url, null, startSeconds.coerceAtLeast(0.0))
        mutableState.value = MpvPlaybackState.LOADING
        loadOn(output, request)
    }

    /**
     * Loads now if the attached Surface carries [output] at the view's size.
     * Otherwise the load waits, and the surface view is asked for the Surface
     * that does: the output and an HDR relay's size change between loads
     * only, with mpv stopped, and each relay seek is a load.
     */
    private fun loadOn(output: VideoOutput, load: MpvLoadRequest) {
        requested = output
        if (attachedSurface != null && attachedOutput == output && attachedCoversView) {
            loadNow(load)
            return
        }
        loadGeneration += 1
        epochReleased = false
        activeRelayLoad = false
        cachedSeek.cancelLocked()
        pendingLoad = load
        if (attachedSurface != null) mainHandler.post { outputRequestListener?.invoke() }
    }

    /** Whether mpv has somewhere to draw: false once the app is out of sight. */
    fun hasSurface(): Boolean = synchronized(lock) { attachedSurface != null }

    /** The output the current or pending load asks for. */
    fun requestedOutput(): VideoOutput = synchronized(lock) { requested }

    /** False once a PQ load had to play on the SDR surface, until [resetHdrAvailability]. */
    fun canPresentHdr(): Boolean = synchronized(lock) { !hdrUnavailable }

    /** A new Surface: the next PQ load may try an HDR relay again. */
    fun resetHdrAvailability() = synchronized(lock) { hdrUnavailable = false }

    /**
     * Where mpv draws the picture inside the attached Surface of
     * [width]x[height], as left, top, right and bottom in its pixels
     * (`osd-dimensions` less mpv's own bars). Null before mpv knows: no
     * Surface, no picture yet, or one last drawn at another size.
     * `osd-dimensions` changes only once a VO draws, so right after a new
     * Surface it still describes the old one ([pictureListener] follows).
     */
    fun pictureBounds(width: Int, height: Int): IntArray? = synchronized(lock) {
        if (!initialized || closed || attachedSurface == null) return@synchronized null
        val values = listOf("w", "h", "ml", "mt", "mr", "mb").map {
            MPVLib.getPropertyInt("osd-dimensions/$it") ?: return@synchronized null
        }
        val (drawnWidth, drawnHeight, left, top) = values
        val (right, bottom) = values.drop(4)
        intArrayOf(left, top, drawnWidth - right, drawnHeight - bottom)
            .takeIf { drawnWidth == width && drawnHeight == height }
    }

    /**
     * While an HDR relay's layer is cropped to the picture (PiP in "fit"
     * framing), mpv's bars are off screen, and plain-text subtitles, which
     * mpv places in them (`sub-use-margins`), would go with them. So they
     * stay inside the picture meanwhile, as they do on the SDR surface, whose
     * PiP window has no bars. Back to mpv's own placement otherwise.
     */
    fun keepSubtitlesInPicture(keep: Boolean) = synchronized(lock) {
        if (!initialized || closed || keep == subtitlesInPicture) return@synchronized
        subtitlesInPicture = keep
        MPVLib.setPropertyString("sub-use-margins", if (keep) "no" else subUseMarginsDefault)
    }

    /**
     * Whether a load waits for a Surface: mpv is stopped, so the view may
     * give it a new one (a relay at the view's size) without cutting into
     * an epoch.
     */
    fun awaitsSurface(): Boolean = synchronized(lock) { pendingLoad != null }

    /**
     * Runs [action] once every command queued so far has run: how an owner
     * of something mpv used (the HDR relay) waits before it lets go. Right
     * away once the player is closed, since mpv is gone by then.
     */
    fun afterPendingCommands(action: () -> Unit) {
        val queued = synchronized(lock) {
            !closed && runCatching { commands.execute(action) }.isSuccess
        }
        if (!queued) action()
    }

    /** Stop the old live Matroska demuxer before its localhost socket closes. */
    fun prepareReload() {
        synchronized(lock) {
            check(initialized && !closed) { "The video player is not running." }
            reloading = true
            pendingLoad = null
            pendingExternalMedia = null
            pendingRelayMode = null
            attachInFlight = false
            activeRelayLoad = false
            epochReleased = false
            loadGeneration += 1
            resetStreamMetricsLocked()
            commands.execute { MPVLib.command(arrayOf("stop")) }
            mutableState.value = MpvPlaybackState.LOADING
        }
    }

    /** Wait before retiring the old loopback socket or its external HTTP source. */
    suspend fun awaitIdle() = withContext(Dispatchers.IO) {
        val barrier = synchronized(lock) {
            check(!closed) { "player is closed" }
            commands.submit { }
        }
        barrier.get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        Unit
    }

    fun setPaused(paused: Boolean) = synchronized(lock) {
        callerPaused = paused
        if (paused) {
            holdPausedPositionLocked()
        } else {
            pausedPosition.played(metrics.audioPtsSeconds, hasOutput = attachedSurface != null)
            observedTimePos?.let { metrics = metrics.copy(positionSeconds = it) }
        }
        // While an epoch is still waiting for its audio, mpv is held paused on
        // purpose; the attach applies this intent when it releases the hold.
        if (initialized && !closed && !holdingForExternalMediaLocked()) {
            MPVLib.setPropertyBoolean("pause", paused)
        }
    }

    private fun holdingForExternalMediaLocked(): Boolean =
        pendingRelayMode != null || attachInFlight

    fun seekDirect(seconds: Double) = synchronized(lock) {
        if (initialized && !closed) {
            val target = seconds.coerceAtLeast(0.0)
            soughtLocked(target)
            MPVLib.setPropertyDouble("time-pos", target)
        }
    }

    /**
     * Where a paused video belongs, once it has its picture back and that
     * picture is another one (PausedPosition); null while nothing is wrong.
     * [beforePlaying], a picture still on its way counts as another one.
     */
    fun misplacedPause(beforePlaying: Boolean = false): Double? = synchronized(lock) {
        if (attachedSurface == null) return null
        // A seek still landing has yet to say where the picture is.
        val landing = metrics.seeking || cachedSeek.isPendingLocked(metrics.seeking, observedTimePos)
        // Nor has mpv right after it got its output: it first repeats the old position.
        val settling = beforePlaying && System.nanoTime() - outputBackAtNanos < PICTURE_SETTLES_NANOS
        pausedPosition.leftBehind(observedTimePos.takeUnless { landing || settling }, beforePlaying)
    }

    private fun soughtLocked(targetSeconds: Double) {
        pausedPosition.sought(targetSeconds, callerPaused, hasOutput = attachedSurface != null)
        // Still that of the old position: unknown until mpv reports it anew.
        metrics = metrics.copy(audioPtsSeconds = 0.0)
    }

    private fun holdPausedPositionLocked() {
        if (observedTimePos == null) return
        pausedPosition.paused(metrics.positionSeconds, metrics.audioPtsSeconds)
        metrics = metrics.copy(positionSeconds = pausedPosition.orElse(metrics.positionSeconds))
    }

    /** True while an in-cache forward seek is awaiting confirmation or still landing. */
    fun isCachedSeekPending(): Boolean = synchronized(lock) {
        cachedSeek.isPendingLocked(metrics.seeking, observedTimePos)
    }

    /**
     * Seeks forward inside mpv's demuxer cache without retiring the active
     * relay epoch. Returns `true` once mpv confirms the seek (`MPV_EVENT_SEEK`),
     * or `false` to fall back to a relay-protocol seek.
     */
    suspend fun seekCachedForward(targetSeconds: Double): Boolean = cachedSeek.seek(
        targetSeconds = targetSeconds,
        snapshotLocked = {
            CachedSeekSnapshot(
                eligible = isCachedSeekEligibleLocked(),
                generation = loadGeneration,
                observedTimePos = observedTimePos,
                cacheState = demuxerCacheState,
            )
        },
        submitCommandLocked = { generation, waiter, onDispatchedLocked ->
            if (closed || !initialized || generation != loadGeneration || reloading) {
                false
            } else {
                runCatching {
                    commands.execute {
                        val shouldSend = synchronized(lock) {
                            if (closed || !initialized || generation != loadGeneration || reloading ||
                                !cachedSeek.isWaiterActiveLocked(waiter)
                            ) {
                                false
                            } else {
                                onDispatchedLocked()
                                soughtLocked(targetSeconds)
                                true
                            }
                        }
                        if (!shouldSend) {
                            waiter.complete(false)
                            return@execute
                        }
                        try {
                            MPVLib.command(arrayOf("seek", targetSeconds.toString(), "absolute+exact"))
                        } catch (_: Throwable) {
                            waiter.complete(false)
                        }
                    }
                }.isSuccess
            }
        },
    )

    private fun isCachedSeekEligibleLocked(): Boolean =
        initialized && !closed && activeRelayLoad && epochReleased &&
            attachedCoversView && !reloading && pendingLoad == null &&
            !awaitingStart && !holdingForExternalMediaLocked()

    fun setPanscan(value: Double) = synchronized(lock) {
        if (initialized && !closed) MPVLib.setPropertyDouble("panscan", value.coerceIn(0.0, 1.0))
    }

    /**
     * mpv's demuxer cache: how much is held in memory ahead of playback, for
     * relay and local playback alike. mpv applies it to the file playing as
     * soon as it reads on; a relay stream's server buffer follows at the
     * next buffer report (the app sizes it from [MpvMetrics.cacheForwardBytes]).
     */
    fun setCacheSize(bytes: Long) = synchronized(lock) {
        require(bytes > 0)
        cacheBytes = bytes
        if (initialized && !closed) MPVLib.setPropertyString("demuxer-max-bytes", bytes.toString())
    }

    fun setDeband(enabled: Boolean) = synchronized(lock) {
        if (initialized && !closed) MPVLib.setPropertyString("deband", if (enabled) "yes" else "no")
    }

    /**
     * User playback preferences equivalent to mpv.conf's video-sync /
     * interpolation / tscale. These never touch relay-owned plumbing
     * (vo, rebase-start-time, hwdec, per-epoch reload behavior).
     */
    fun setVideoSyncPreferences(displayResample: Boolean, interpolation: Boolean, scaler: String): Unit =
        synchronized(lock) {
            if (!initialized || closed) return
            MPVLib.setPropertyString("video-sync", if (displayResample) "display-resample" else "audio")
            // Interpolation is only meaningful under a display-* sync mode.
            MPVLib.setPropertyString(
                "interpolation",
                if (displayResample && interpolation) "yes" else "no",
            )
            if (scaler in INTERPOLATION_SCALERS) MPVLib.setPropertyString("tscale", scaler)
        }

    fun setAudioDelay(seconds: Double) = synchronized(lock) {
        if (initialized && !closed) MPVLib.setPropertyDouble("audio-delay", seconds)
    }

    fun setSubtitleDelay(seconds: Double) = synchronized(lock) {
        if (initialized && !closed) MPVLib.setPropertyDouble("sub-delay", seconds)
    }

    fun selectAudioTrack(id: Int): Unit = synchronized(lock) {
        chosenAudio = rememberTrack(trackSnapshotLocked(), MpvTrack.Type.AUDIO, id) ?: return
        audioChoiceMade = true
        if (initialized && !closed) MPVLib.setPropertyString("aid", id.toString())
    }

    fun selectSubtitleTrack(id: Int?): Unit = synchronized(lock) {
        chosenSubtitle = if (id == null) null else {
            rememberTrack(trackSnapshotLocked(), MpvTrack.Type.SUBTITLE, id) ?: return
        }
        subtitleChoiceMade = true
        if (initialized && !closed) MPVLib.setPropertyString("sid", id?.toString() ?: "no")
    }

    fun trackSnapshot(): List<MpvTrack> = synchronized(lock) { trackSnapshotLocked() }

    /** The chapters mpv found in the file: those of a direct load, as an epoch carries none. */
    fun chapterSnapshot(): List<MpvChapter> = synchronized(lock) {
        if (!initialized || closed) return@synchronized emptyList()
        val count = MPVLib.getPropertyInt("chapter-list/count") ?: return@synchronized emptyList()
        (0 until count).mapNotNull { index ->
            val start = MPVLib.getPropertyDouble("chapter-list/$index/time") ?: return@mapNotNull null
            MpvChapter(start, MPVLib.getPropertyString("chapter-list/$index/title").orEmpty())
        }
    }

    private fun trackSnapshotLocked(): List<MpvTrack> {
        if (!initialized || closed) return emptyList()
        val count = MPVLib.getPropertyInt("track-list/count") ?: return emptyList()
        return (0 until count).mapNotNull { index ->
            val prefix = "track-list/$index"
            val type = when (MPVLib.getPropertyString("$prefix/type")) {
                "audio" -> MpvTrack.Type.AUDIO
                "sub" -> MpvTrack.Type.SUBTITLE
                else -> return@mapNotNull null
            }
            val id = MPVLib.getPropertyInt("$prefix/id") ?: return@mapNotNull null
            MpvTrack(
                id = id,
                type = type,
                language = MPVLib.getPropertyString("$prefix/lang").orEmpty(),
                title = MPVLib.getPropertyString("$prefix/title").orEmpty(),
                codec = MPVLib.getPropertyString("$prefix/codec").orEmpty(),
                selected = MPVLib.getPropertyBoolean("$prefix/selected") == true,
                external = MPVLib.getPropertyBoolean("$prefix/external") == true,
            )
        }
    }

    fun stop(): Unit = synchronized(lock) {
        if (!initialized || closed) return
        pendingLoad = null
        pendingExternalMedia = null
        pendingRelayMode = null
        attachInFlight = false
        activeRelayLoad = false
        epochReleased = false
        observedTimePos = null
        pausedPosition.reset()
        demuxerCacheState = null
        cachedSeek.cancelLocked()
        loadGeneration += 1
        reloading = false
        callerPaused = false
        chosenAudio = null
        audioChoiceMade = false
        chosenSubtitle = null
        subtitleChoiceMade = false
        // Idle, nothing needs HDR. The Surface stays as it is: the next load
        // says what it needs.
        requested = VideoOutput.Sdr
        MPVLib.setPropertyString("sub-fonts-dir", defaultSubtitleFontsDirectory)
        MPVLib.setPropertyBoolean("pause", false)
        commands.execute { MPVLib.command(arrayOf("stop")) }
        metrics = MpvMetrics()
        mutableState.value = MpvPlaybackState.IDLE
    }

    /**
     * Gives mpv [surface], which carries [output]: the `SurfaceView`'s own for
     * SDR, an HDR relay's for PQ. A load waiting for a Surface runs on it,
     * also when it asked for another output the view could not provide (mpv
     * then tone-maps). [coversView] is false for a relay smaller than its
     * view, which the next load replaces.
     */
    fun attachSurface(
        surface: Surface,
        width: Int,
        height: Int,
        output: VideoOutput = VideoOutput.Sdr,
        coversView: Boolean = true,
    ) = synchronized(lock) {
        check(initialized && !closed) { "The video player is not running." }
        // Loads and the view both run on the main thread: a PQ request
        // answered with the SDR surface is a relay that could not be made.
        if (requested is VideoOutput.Pq && output == VideoOutput.Sdr) hdrUnavailable = true
        attachedCoversView = coversView
        if (attachedSurface === surface && attachedOutput == output) {
            resize(width, height)
        } else {
            if (attachedSurface != null) detachSurfaceLocked(attachedSurface)
            MPVLib.attachSurface(surface)
            attachedSurface = surface
            attachedOutput = output
            MPVLib.setPropertyString("android-surface-size", "${width}x$height")
            // The options take effect as the VO is created, just below.
            mpvOutputOptions(output, outputDefaults).forEach { (name, value) ->
                MPVLib.setPropertyString(name, value)
            }
            MPVLib.setPropertyString("force-window", "yes")
            MPVLib.setPropertyString("vo", mpvVideoOutput(output))
            mutablePresentedOutput.value = output
            pausedPosition.outputBack()
            outputBackAtNanos = System.nanoTime()
            Log.i(TAG, "video output ${describeOutputLocked()}")
        }
        pendingLoad?.let {
            pendingLoad = null
            loadNow(it)
        }
    }

    /** What mpv reads back for the output options, for the log: what it really took. */
    private fun describeOutputLocked(): String =
        (listOf("vo") + OUTPUT_OPTIONS).joinToString(" ") { name ->
            "$name=${MPVLib.getPropertyString(name) ?: "?"}"
        }

    fun resize(width: Int, height: Int) = synchronized(lock) {
        if (initialized && !closed && attachedSurface != null && width > 0 && height > 0) {
            MPVLib.setPropertyString("android-surface-size", "${width}x$height")
        }
    }

    fun detachSurface(surface: Surface) = synchronized(lock) {
        // A destroyed old view must never detach a newer Surface.
        if (initialized && !closed && attachedSurface === surface) detachSurfaceLocked(surface)
    }

    fun snapshot(): MpvMetrics = synchronized(lock) {
        cachedSeek.onMetricsUpdatedLocked(metrics.seeking, observedTimePos)
        metrics
    }

    fun versionInfo(): Map<String, String> = synchronized(lock) {
        if (!initialized || closed) return emptyMap()
        mapOf(
            "mpv" to (MPVLib.getPropertyString("mpv-version") ?: "unknown"),
            "ffmpeg" to (MPVLib.getPropertyString("ffmpeg-version") ?: "unknown"),
        )
    }

    private fun setInitialOptions() {
        val options = mapOf(
            "config" to "no",
            "profile" to "fast",
            // The fast profile turns dithering off (dither=no, which no
            // dither-depth overrides). A 10-bit downlink then reaches the
            // 8-bit surface truncated and its gradients band. mpv's default
            // algorithm, to the depth the surface reports.
            "dither" to "fruit",
            "dither-depth" to "auto",
            "vo" to mpvVideoOutput(VideoOutput.Sdr),
            "gpu-context" to "android",
            "opengl-es" to "yes",
            "hwdec" to "mediacodec,mediacodec-copy",
            // The relay downlink is always HEVC, but direct local fallback
            // plays the original file's codec — keep the common hardware
            // MediaCodec families eligible or fallback drops to software.
            "hwdec-codecs" to "h264,hevc,vp8,vp9,av1",
            "audio" to "auto",
            "aid" to "auto",
            "sid" to "auto",
            "rebase-start-time" to "no",
            "video-sync" to "audio",
            // The relay already applies backpressure and MediaCodec reports
            // decoder losses separately. Preserve late-but-decoded frames
            // during Android Surface warmup instead of dropping them at VO.
            "osc" to "no",
            "input-default-bindings" to "no",
            "force-window" to "no",
            "idle" to "yes",
            "cache" to "yes",
            "cache-pause" to "yes",
            "demuxer-readahead-secs" to "20",
            // With the cache on, mpv reads ahead as far as this allows
            // (cache-secs, effectively unlimited, overrides the readahead).
            "demuxer-max-bytes" to cacheBytes.toString(),
            "demuxer-max-back-bytes" to "0",
            "network-timeout" to "10",
            "vd-lavc-dr" to "yes",
            "deband" to "no",
            "msg-level" to "all=warn,vd=info,vo=info",
        )
        options.forEach { (name, value) ->
            check(MPVLib.setOptionString(name, value) >= 0) { "libmpv rejected --$name=$value" }
        }
    }

    private fun loadNow(request: MpvLoadRequest) {
        resetStreamMetricsLocked()
        loadGeneration += 1
        val generation = loadGeneration
        pendingRelayMode = null
        pendingExternalMedia = null
        attachInFlight = false
        activeRelayLoad = request.relayLoad != null
        epochReleased = false
        // A reload is the same file at a new epoch, so its track choices carry
        // over. Anything else is a different file whose ids mean nothing here.
        if (!reloading) {
            chosenAudio = null
            audioChoiceMade = false
            chosenSubtitle = null
            subtitleChoiceMade = false
        }
        reloading = false
        commands.execute {
            val options = synchronized(lock) {
                if (closed || generation != loadGeneration) return@execute
                nativeGeneration = generation
                awaitingStart = true
                pendingRelayMode = request.relayLoad?.auxMode
                pendingExternalMedia = request.relayLoad?.externalMedia
                httpHeaderCommands(null).forEach(MPVLib::command)
                MPVLib.setPropertyString(
                    "sub-fonts-dir",
                    request.relayLoad?.subtitleFontsDirectory ?: defaultSubtitleFontsDirectory,
                )
                // Numeric IDs and per-file options from the retired input
                // must not select an unrelated track on the new input.
                MPVLib.setPropertyString("aid", "auto")
                MPVLib.setPropertyString("sid", "auto")
                if (request.relayLoad != null) relayLoadOptions()
                else directLoadOptions(
                    startSeconds = request.startSeconds ?: 0.0,
                    paused = callerPaused,
                    audio = if (audioChoiceMade) TrackChoice(chosenAudio?.priorId) else null,
                    subtitle = if (subtitleChoiceMade) TrackChoice(chosenSubtitle?.priorId) else null,
                )
            }
            MPVLib.command(arrayOf("loadfile", request.localUrl, "replace", "-1", options))
        }
    }

    /**
     * Adds the original file as mpv's external audio/subtitle source once the
     * epoch is actually playing.
     *
     * It cannot be passed to `loadfile`: mpv positions an external demuxer at
     * the current playback time when the track is selected, and during load
     * that time is still zero. The relay stream carries only the tail of the
     * file starting at the seek target, and it is a live one-shot socket that
     * mpv cannot seek ("Cannot seek in this stream"), so the `--start` seek
     * which would otherwise reposition the external demuxers is rejected. The
     * external tracks were therefore left parked at the beginning of the
     * original file and mpv reached the epoch by decoding everything before it
     * — tens of seconds of black screen after a far seek, scaling with the
     * seek target, while the epoch's own first frame was already decoded.
     *
     * Attaching after playback starts makes the same selection happen at a
     * known-good position, so each demuxer issues one HTTP range seek instead.
     */
    private fun attachExternalMedia(generation: Long, media: ExternalMedia, mode: RelayAuxMode) {
        synchronized(lock) {
            if (closed || loadGeneration != generation) return
            commands.execute {
                synchronized(lock) {
                    if (closed || !initialized || loadGeneration != generation) {
                        return@execute
                    }
                }
                try {
                    // One add, not two. mpv exposes *every* track of an external
                    // file, so `audio-add` already contributes this file's
                    // subtitle track — a second `sub-add` only opened a duplicate
                    // HTTP demuxer that re-parsed and re-seeked the same file
                    // (5+ seconds of it on a busy link), and left the track lists
                    // showing every audio and subtitle entry twice.
                    //
                    // mpv opens the URL synchronously here, so this must not run
                    // on the event-callback thread. Adding mid-playback needs
                    // "select": "auto" only marks the file as a candidate and
                    // leaves the track unselected.
                    httpHeaderCommands(media.authorization).forEach(MPVLib::command)
                    MPVLib.command(arrayOf(externalAttachCommand(mode), media.url, "select"))
                    synchronized(lock) {
                        if (closed || loadGeneration != generation) return@execute
                        val tracks = trackSnapshotLocked()
                        // Read current choices after the blocking command: a user
                        // can change tracks while the HTTP demuxer is opening.
                        if (audioChoiceMade) {
                            remapTrack(tracks, chosenAudio)?.let { MPVLib.setPropertyString("aid", it.toString()) }
                        }
                        selectAttachedSubtitle(tracks, chosenSubtitle, subtitleChoiceMade)
                    }
                    if (mode == RelayAuxMode.EXTERNAL) awaitAudioReady(generation)
                } finally {
                    // Release the load-time pause hold even if a command failed;
                    // leaving it set would strand playback on the first frame.
                    synchronized(lock) {
                        if (initialized && !closed && loadGeneration == generation) {
                            attachInFlight = false
                            epochReleased = true
                            MPVLib.setPropertyBoolean("pause", callerPaused)
                        }
                    }
                }
            }
        }
    }

    /**
     * Picks the subtitle track the attached file just contributed. The caller's
     * explicit choice wins — including "off" — and otherwise the file's first
     * subtitle track is selected, because mpv only auto-selects subtitles when
     * a file is loaded, not when tracks appear on an already-loaded one.
     */
    private fun selectAttachedSubtitle(
        tracks: List<MpvTrack>,
        subtitle: RememberedTrack?,
        subtitleChosen: Boolean,
    ) {
        if (subtitleChosen) {
            MPVLib.setPropertyString("sid", remapTrack(tracks, subtitle)?.toString() ?: "no")
            return
        }
        val first = tracks.firstOrNull { it.type == MpvTrack.Type.SUBTITLE } ?: return
        MPVLib.setPropertyString("sid", first.id.toString())
    }

    /** Reapply explicit muxed choices only after the fresh epoch exposes its track list. */
    private fun completeMuxedRestart(generation: Long) = synchronized(lock) {
        if (closed || !initialized || generation != loadGeneration) return@synchronized
        val tracks = trackSnapshotLocked()
        if (audioChoiceMade) {
            remapTrack(tracks, chosenAudio)?.let { MPVLib.setPropertyString("aid", it.toString()) }
        }
        if (subtitleChoiceMade) {
            MPVLib.setPropertyString(
                "sid",
                remapTrack(tracks, chosenSubtitle)?.toString() ?: "no",
            )
        }
        epochReleased = true
        MPVLib.setPropertyBoolean("pause", callerPaused)
    }

    /**
     * Blocks until mpv has audio decoded at the epoch's position.
     *
     * `audio-add` returning only means the file was opened; mpv still has to
     * seek that demuxer and decode. Releasing the pause hold on the command's
     * return let the picture run for the couple of seconds that took, which is
     * exactly the drift the hold exists to prevent — and the audio output,
     * primed but starved, then underran and dropped frames restarting.
     * `audio-pts` becoming valid is mpv's own signal that audio has caught up.
     */
    private fun awaitAudioReady(generation: Long) {
        val deadline = System.nanoTime() + AUDIO_READY_TIMEOUT_NANOS
        while (System.nanoTime() < deadline) {
            synchronized(lock) {
                if (closed || !initialized || loadGeneration != generation) return
                if (MPVLib.getPropertyDouble("audio-pts") != null) return
            }
            Thread.sleep(AUDIO_READY_POLL_MILLIS)
        }
        Log.w(TAG, "audio not ready before the hold timed out; releasing anyway")
    }

    /**
     * Clears the metrics that describe the stream being retired. mpv stops
     * emitting demuxer-cache-duration while the next file loads, so without
     * this the diagnostics keep reporting the previous epoch's cache — a
     * seek that has buffered nothing still reads as several seconds full,
     * and the buffer report hands the server that same stale number.
     *
     * Only stream-scoped progress is reset, with the picture's description:
     * each epoch can carry another colour, and the retired one's "unavailable"
     * reports arrive while the load is still dropping events. Track/codec
     * identity, cumulative drop counters, and user-owned delays survive the
     * reload.
     */
    private fun resetStreamMetricsLocked() {
        observedTimePos = null
        pausedPosition.reset()
        demuxerCacheState = null
        cachedSeek.cancelLocked()
        metrics = metrics.copy(
            bitrateBitsPerSecond = 0,
            cacheDurationMillis = 0,
            cacheForwardBytes = 0,
            cacheStateDurationMillis = 0,
            cacheBufferingPercent = 0,
            pausedForCache = false,
            positionSeconds = 0.0,
            avSyncSeconds = 0.0,
            audioPtsSeconds = 0.0,
        ).withoutVideoParams()
    }

    private fun observeMetrics() {
        val stringProperties = listOf(
            "hwdec-current",
            "video-codec",
            "audio-codec",
            "video-params/pixelformat",
            "video-params/hw-pixelformat",
            "video-params/gamma",
            "video-params/primaries",
            // A node, delivered as JSON: its bytes and duration from one
            // notification, since separate properties update apart.
            "demuxer-cache-state",
        )
        val integerProperties = listOf(
            "video-params/w",
            "video-params/h",
            "frame-drop-count",
            "decoder-frame-drop-count",
            "cache-buffering-state",
        )
        val doubleProperties = listOf(
            "estimated-vf-fps",
            "demuxer-cache-duration",
            "video-bitrate",
            "time-pos",
            "duration",
            "avsync",
            "audio-delay",
            "sub-delay",
            "audio-pts",
            "video-params/sig-peak",
        )
        stringProperties.forEach { MPVLib.observeProperty(it, MPVLib.MpvFormat.STRING) }
        integerProperties.forEach { MPVLib.observeProperty(it, MPVLib.MpvFormat.INT64) }
        doubleProperties.forEach { MPVLib.observeProperty(it, MPVLib.MpvFormat.DOUBLE) }
        MPVLib.observeProperty("paused-for-cache", MPVLib.MpvFormat.FLAG)
        MPVLib.observeProperty("pause", MPVLib.MpvFormat.FLAG)
        MPVLib.observeProperty("seeking", MPVLib.MpvFormat.FLAG)
        MPVLib.observeProperty("core-idle", MPVLib.MpvFormat.FLAG)
    }

    /** Synchronous: once `vo=null` returns, mpv's VO is gone and renders into [surface] no more. */
    private fun detachSurfaceLocked(surface: Surface?) {
        if (surface == null || attachedSurface !== surface) return
        MPVLib.setPropertyString("vo", "null")
        MPVLib.setPropertyString("force-window", "no")
        MPVLib.detachSurface()
        attachedSurface = null
        if (observedTimePos != null) pausedPosition.outputGone(metrics.positionSeconds, metrics.audioPtsSeconds)
        if (callerPaused) holdPausedPositionLocked()
        mutablePresentedOutput.value = VideoOutput.Sdr
    }

    /** A property that went unavailable: the picture's description must not outlive its frames. */
    override fun eventProperty(property: String): Unit = synchronized(lock) {
        if (closed || nativeGeneration != loadGeneration || awaitingStart) return
        when (property) {
            "time-pos" -> observedTimePos = null
            "demuxer-cache-state" -> demuxerCacheState = null
        }
        metrics = metrics.withoutVideoParam(property)
    }

    override fun eventProperty(property: String, value: Long): Unit = synchronized(lock) {
        if (closed || nativeGeneration != loadGeneration || awaitingStart) return
        metrics = when (property) {
            "video-params/w" -> metrics.copy(codedWidth = value.toInt())
            "video-params/h" -> metrics.copy(codedHeight = value.toInt())
            "frame-drop-count" -> metrics.copy(outputDroppedFrames = value)
            "decoder-frame-drop-count" -> metrics.copy(decoderDroppedFrames = value)
            "cache-buffering-state" -> metrics.copy(cacheBufferingPercent = value.toInt())
            else -> metrics
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        var notifyCachedSeekCompleted = false
        synchronized(lock) {
            if (closed || nativeGeneration != loadGeneration || awaitingStart) return
            metrics = when (property) {
                "paused-for-cache" -> metrics.copy(pausedForCache = value)
                "pause" -> metrics.copy(paused = value)
                "seeking" -> metrics.copy(seeking = value)
                "core-idle" -> metrics.copy(coreIdle = value)
                else -> metrics
            }
            if (property == "seeking") {
                notifyCachedSeekCompleted = cachedSeek.onMetricsUpdatedLocked(metrics.seeking, observedTimePos)
            }
        }
        if (notifyCachedSeekCompleted) mainHandler.post { cachedSeekCompletedListener?.invoke() }
    }

    override fun eventProperty(property: String, value: String): Unit = synchronized(lock) {
        if (closed || nativeGeneration != loadGeneration || awaitingStart) return
        if (property == "demuxer-cache-state") {
            val parsed = parseDemuxerCacheState(value)
            demuxerCacheState = parsed
            if (parsed?.forwardBytes != null && parsed.cacheDurationMillis != null) {
                metrics = metrics.copy(
                    cacheForwardBytes = parsed.forwardBytes,
                    cacheStateDurationMillis = parsed.cacheDurationMillis,
                )
            }
            return
        }
        metrics = when (property) {
            "hwdec-current" -> metrics.copy(hardwareDecoder = value)
            "video-codec" -> metrics.copy(codec = value)
            "audio-codec" -> metrics.copy(audioCodec = value)
            "video-params/pixelformat" -> metrics.copy(videoPixelFormat = value)
            "video-params/hw-pixelformat" -> metrics.copy(videoHwPixelFormat = value)
            "video-params/gamma" -> metrics.copy(videoGamma = value)
            "video-params/primaries" -> metrics.copy(videoPrimaries = value)
            else -> metrics
        }
    }

    override fun eventProperty(property: String, value: Double) {
        var notifyCachedSeekCompleted = false
        synchronized(lock) {
            if (closed || nativeGeneration != loadGeneration || awaitingStart) return
            metrics = when (property) {
                "estimated-vf-fps" -> metrics.copy(framesPerSecond = value)
                "demuxer-cache-duration" -> metrics.copy(cacheDurationMillis = (value * 1000).toLong())
                "video-bitrate" -> metrics.copy(bitrateBitsPerSecond = value.toLong())
                "time-pos" -> {
                    if (value.isFinite()) observedTimePos = value
                    metrics.copy(positionSeconds = pausedPosition.orElse(value))
                }
                "duration" -> metrics.copy(durationSeconds = value)
                "avsync" -> metrics.copy(avSyncSeconds = value)
                "audio-delay" -> metrics.copy(audioDelaySeconds = value)
                "sub-delay" -> metrics.copy(subtitleDelaySeconds = value)
                "audio-pts" -> metrics.copy(audioPtsSeconds = value)
                "video-params/sig-peak" -> metrics.copy(videoSignalPeak = value)
                else -> metrics
            }
            if (property == "time-pos") {
                notifyCachedSeekCompleted = cachedSeek.onMetricsUpdatedLocked(
                    seeking = metrics.seeking,
                    observedTimePos = observedTimePos,
                    timePosChanged = value.isFinite(),
                )
            }
        }
        if (notifyCachedSeekCompleted) mainHandler.post { cachedSeekCompletedListener?.invoke() }
    }

    override fun event(eventId: Int) {
        var attach: Triple<Long, ExternalMedia, RelayAuxMode>? = null
        var releaseMuxedGeneration: Long? = null
        var notifyCachedSeekCompleted = false
        synchronized(lock) {
            if (closed || nativeGeneration != loadGeneration) return
            if (eventId == MPVLib.MpvEvent.START_FILE) {
                awaitingStart = false
                return
            }
            if (awaitingStart) return
            if (eventId == MPVLib.MpvEvent.SEEK) {
                cachedSeek.onSeekEventLocked(loadGeneration)
                return
            }
            if (eventId == MPVLib.MpvEvent.END_FILE && reloading) return@synchronized
            if (eventId == MPVLib.MpvEvent.END_FILE || eventId == MPVLib.MpvEvent.SHUTDOWN) {
                activeRelayLoad = false
                epochReleased = false
                cachedSeek.cancelLocked()
            }
            if (eventId == MPVLib.MpvEvent.PLAYBACK_RESTART) {
                mainHandler.post { pictureListener?.invoke() }
                // Only the first restart owns auxiliary setup; later restarts
                // (underruns, track switches, cached seeks) cannot duplicate or release it.
                when (pendingRelayMode) {
                    RelayAuxMode.EXTERNAL, RelayAuxMode.EXTERNAL_SUBTITLES -> {
                        pendingExternalMedia?.let {
                            attach = Triple(loadGeneration, it, pendingRelayMode!!)
                            attachInFlight = true
                        }
                    }
                    RelayAuxMode.MUXED, RelayAuxMode.NONE -> releaseMuxedGeneration = loadGeneration
                    null -> if (epochReleased) {
                        notifyCachedSeekCompleted = cachedSeek.onPlaybackRestartLocked(
                            seeking = metrics.seeking,
                            observedTimePos = observedTimePos,
                        )
                    }
                }
                pendingRelayMode = null
                pendingExternalMedia = null
            }
            mutableState.value = when (eventId) {
                MPVLib.MpvEvent.FILE_LOADED -> MpvPlaybackState.LOADED
                MPVLib.MpvEvent.PLAYBACK_RESTART -> MpvPlaybackState.PLAYING
                MPVLib.MpvEvent.END_FILE -> MpvPlaybackState.ENDED
                MPVLib.MpvEvent.SHUTDOWN -> MpvPlaybackState.CLOSED
                else -> return@synchronized
            }
        }
        attach?.let { (generation, url, mode) -> attachExternalMedia(generation, url, mode) }
        releaseMuxedGeneration?.let(::completeMuxedRestart)
        if (notifyCachedSeekCompleted) mainHandler.post { cachedSeekCompletedListener?.invoke() }
    }

    override fun logMessage(prefix: String, level: Int, text: String) {
        // Media URLs embed the original file path; keep them out of logcat,
        // and a server's credential with them.
        val line = "[$prefix] ${redactSecrets(redactUrls(text.trimEnd()))}"
        when {
            level <= 20 -> Log.e(TAG, line)
            level <= 30 -> Log.w(TAG, line)
            else -> Log.i(TAG, line)
        }
        logSink?.invoke(level, line)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            loadGeneration += 1
            pendingLoad = null
            activeRelayLoad = false
            epochReleased = false
            observedTimePos = null
            demuxerCacheState = null
            cachedSeek.cancelLocked()
            if (initialized) {
                detachSurfaceLocked(attachedSurface)
                MPVLib.removeLogObserver(this)
                MPVLib.removeObserver(this)
                // destroy joins the native event thread. Never hold lock
                // while joining a callback which may already be waiting on it.
                commands.execute {
                    try {
                        MPVLib.destroy()
                    } finally {
                        nativeInstance.release()
                    }
                }
                initialized = false
            }
            commands.shutdown()
            mutableState.value = MpvPlaybackState.CLOSED
        }
        check(commands.awaitTermination(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            "player native cleanup is still pending"
        }
    }

    companion object {
        /** mpv's demuxer cache until the app sets the "Cache size" setting: its default. */
        const val DEFAULT_CACHE_BYTES = 768L * 1024 * 1024

        private const val TAG = "RelayMpv"

        /** Cap on the pause hold, so a silent file can never strand playback. */
        private const val AUDIO_READY_TIMEOUT_NANOS = 5_000_000_000L
        private const val AUDIO_READY_POLL_MILLIS = 20L
        /** By then mpv shows the picture its decoder restarted at (0.7 seconds on a busy emulator). */
        private const val PICTURE_SETTLES_NANOS = 2_000_000_000L
        private const val COMMAND_TIMEOUT_SECONDS = 20L
        private val nativeInstance = Semaphore(1, true)
        private val URL_PATTERN = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://\S+""")

        /** mpv tscale filters offered for motion interpolation. */
        val INTERPOLATION_SCALERS = listOf("oversample", "linear", "catmull_rom", "mitchell")

        internal fun redactUrls(text: String): String = URL_PATTERN.replace(text, "<url>")

        private val BEARER_PATTERN = Regex("""(Bearer\s+)[!-~]+""", RegexOption.IGNORE_CASE)

        internal fun redactSecrets(text: String): String = BEARER_PATTERN.replace(text, "$1<hidden>")
    }
}

private data class MpvLoadRequest(
    val localUrl: String,
    val relayLoad: RelayLoad?,
    val startSeconds: Double?,
)

enum class RelayAuxMode { EXTERNAL, EXTERNAL_SUBTITLES, NONE, MUXED }

internal fun externalAttachCommand(mode: RelayAuxMode): String = when (mode) {
    RelayAuxMode.EXTERNAL -> "audio-add"
    RelayAuxMode.EXTERNAL_SUBTITLES -> "sub-add"
    RelayAuxMode.MUXED, RelayAuxMode.NONE -> error("this relay mode has no external media")
}

/**
 * The original file, for the tracks a relay stream does not carry.
 * [authorization] is the value of the header its server asks for, if any: a
 * secret, so this has no text of its own to print.
 */
class ExternalMedia(internal val url: String, internal val authorization: String?)

/**
 * Has mpv send [authorization] with the HTTP requests it makes from now on,
 * or no header. The option is mpv's own and outlives a load, so every load
 * begins with null. Appended rather than set: setting splits at commas.
 */
internal fun httpHeaderCommands(authorization: String?): List<Array<String>> = listOfNotNull(
    arrayOf("change-list", "http-header-fields", "clr", ""),
    authorization?.let { arrayOf("change-list", "http-header-fields", "append", "Authorization: $it") },
)

data class RelayLoad(
    val streamUrl: String,
    val externalMedia: ExternalMedia?,
    val subtitleFontsDirectory: String?,
    val auxMode: RelayAuxMode,
    /** How this epoch is presented: PQ for an HDR epoch shown as HDR. */
    val output: VideoOutput = VideoOutput.Sdr,
)

/**
 * Options for the live relay input. A user pause also pauses the server, so
 * the private loopback TCP stream can legitimately be silent indefinitely.
 * The ordinary ten-second network timeout would make FFmpeg abandon that
 * video stream during a longer pause; external HTTP audio would then resume
 * alone while newly relayed video backed up before mpv. Relay transport
 * liveness is owned by the control/downlink sockets and playback watchdog.
 *
 * The original media is deliberately absent: see [MpvPlayerEngine]'s
 * attachExternalMedia for why audio and subtitles are added after playback
 * starts rather than through `audio-file` / `sub-files-append` here.
 *
 * The epoch starts paused for the same reason. mpv shows the first frame and
 * reports playback-restart either way, but without the hold the picture runs
 * on alone for the second the attach takes, and mpv then has to reconcile a
 * second of drift against a freshly started audio track — an audible A/V
 * desynchronisation warning and tens of dropped frames on every stream start.
 * attachExternalMedia lifts the pause once the tracks are in place.
 */
internal fun relayLoadOptions(): String = "network-timeout=0,pause=yes"

/** A track the user chose, or with a null [id] that they want none. */
internal data class TrackChoice(val id: Int?)

/**
 * The whole file is there, so mpv can be told everything up front. A reload
 * opens the same file, where a track keeps its number.
 */
internal fun directLoadOptions(
    startSeconds: Double,
    paused: Boolean,
    audio: TrackChoice? = null,
    subtitle: TrackChoice? = null,
): String = listOfNotNull(
    "start=$startSeconds",
    "pause=${if (paused) "yes" else "no"}",
    audio?.let { "aid=${it.id ?: "no"}" },
    subtitle?.let { "sid=${it.id ?: "no"}" },
).joinToString(",")

/** A chapter mark of the file playing. */
data class MpvChapter(val startSeconds: Double, val title: String)

data class MpvTrack(
    val id: Int,
    val type: Type,
    val language: String,
    val title: String,
    val codec: String,
    val selected: Boolean,
    val external: Boolean,
) {
    enum class Type { AUDIO, SUBTITLE }

    val label: String
        get() = listOf(language, title).filter { it.isNotBlank() }.joinToString(" · ")
            .ifBlank { "Track $id" }
}

internal data class TrackDescriptor(
    val type: MpvTrack.Type,
    val language: String,
    val title: String,
    val codec: String,
    val occurrence: Int,
)

internal data class RememberedTrack(val priorId: Int, val descriptor: TrackDescriptor)

internal fun rememberTrack(tracks: List<MpvTrack>, type: MpvTrack.Type, id: Int): RememberedTrack? {
    val occurrences = mutableMapOf<List<Any>, Int>()
    tracks.forEach { track ->
        if (track.type != type) return@forEach
        val key = listOf(track.type, track.language, track.title, track.codec)
        val occurrence = occurrences.getOrDefault(key, 0)
        occurrences[key] = occurrence + 1
        if (track.id == id) {
            return RememberedTrack(
                priorId = id,
                descriptor = TrackDescriptor(
                    track.type,
                    track.language,
                    track.title,
                    track.codec,
                    occurrence,
                ),
            )
        }
    }
    return null
}

internal fun remapTrack(tracks: List<MpvTrack>, remembered: RememberedTrack?): Int? {
    remembered ?: return null
    val descriptor = remembered.descriptor
    return tracks.asSequence().filter { track ->
        track.type == descriptor.type && track.language == descriptor.language &&
            track.title == descriptor.title && track.codec == descriptor.codec
    }.drop(descriptor.occurrence).firstOrNull()?.id
}

enum class MpvPlaybackState { CREATED, IDLE, LOADING, LOADED, PLAYING, ENDED, CLOSED }

data class MpvMetrics(
    val hardwareDecoder: String = "",
    val codec: String = "",
    val audioCodec: String = "",
    val codedWidth: Int = 0,
    val codedHeight: Int = 0,
    val framesPerSecond: Double = 0.0,
    val bitrateBitsPerSecond: Long = 0,
    val cacheDurationMillis: Long = 0,
    val outputDroppedFrames: Long = 0,
    val decoderDroppedFrames: Long = 0,
    val pausedForCache: Boolean = false,
    val paused: Boolean = false,
    val positionSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val avSyncSeconds: Double = 0.0,
    val audioDelaySeconds: Double = 0.0,
    val subtitleDelaySeconds: Double = 0.0,
    val audioPtsSeconds: Double = 0.0,
    val cacheBufferingPercent: Int = 0,
    /**
     * What mpv's cache holds ahead of playback, in bytes and in time, from
     * one demuxer-cache-state notification: together they give the bitrate
     * of what it holds, and so how long the whole cache lasts.
     */
    val cacheForwardBytes: Long = 0,
    val cacheStateDurationMillis: Long = 0,
    val seeking: Boolean = false,
    val coreIdle: Boolean = true,
    /**
     * What mpv decodes: the frame format ("mediacodec" for hardware frames,
     * whose own format is [videoHwPixelFormat] when mpv knows it), and the
     * colour it reads them as. [videoSignalPeak] is the peak relative to SDR
     * white that mpv tone-maps from (1 for SDR).
     */
    val videoPixelFormat: String = "",
    val videoHwPixelFormat: String = "",
    val videoGamma: String = "",
    val videoPrimaries: String = "",
    val videoSignalPeak: Double = 0.0,
)

/** The picture's description cleared, as before the first frame of a stream. */
internal fun MpvMetrics.withoutVideoParams(): MpvMetrics = copy(
    videoPixelFormat = "",
    videoHwPixelFormat = "",
    videoGamma = "",
    videoPrimaries = "",
    videoSignalPeak = 0.0,
)

/** One observed video-params property cleared, for mpv reporting it unavailable; anything else is kept. */
internal fun MpvMetrics.withoutVideoParam(property: String): MpvMetrics = when (property) {
    "video-params/pixelformat" -> copy(videoPixelFormat = "")
    "video-params/hw-pixelformat" -> copy(videoHwPixelFormat = "")
    "video-params/gamma" -> copy(videoGamma = "")
    "video-params/primaries" -> copy(videoPrimaries = "")
    "video-params/sig-peak" -> copy(videoSignalPeak = 0.0)
    else -> this
}
