package org.upscalerelay.android

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

private val Context.phaseThreeDataStore by preferencesDataStore(
    name = "phase_three",
    corruptionHandler = emptyWhenCorrupt {
        Log.w("RelaySettings", "the settings file was corrupt; starting from defaults: ${it.message}")
    },
)

/**
 * Replaces a corrupt settings file with an empty one. Without it the file
 * reads as defaults but stays corrupt, and every later save fails.
 */
internal fun emptyWhenCorrupt(report: (CorruptionException) -> Unit): ReplaceFileCorruptionHandler<Preferences> =
    ReplaceFileCorruptionHandler { error ->
        report(error)
        emptyPreferences()
    }

data class AppPreferences(
    /** Empty until the user has given or picked a server: the app has none of its own. */
    val host: String = "",
    val port: Int = 8590,
    val autoPlayNext: Boolean = true,
    val model: String = "",
    val qualityTier: String = "lossless-hevc",
    val fitMode: String = "fit",
    val resizeAlgorithm: String = "",
    val debandEnabled: Boolean = false,
    // Every video at 10 bits, not only HDR (PROTOCOL.md §3.5 "all").
    val tenBitVideo: Boolean = false,
    // "Show HDR videos in HDR" (docs/HDR_OUTPUT.md); on wherever the display can.
    val hdrOutput: Boolean = true,
    // mpv's cache, which the server keeps filled (PROTOCOL.md §5): one of CACHE_CHOICES_MIB.
    val cacheMib: Int = CACHE_DEFAULT_MIB,
    val subtitlesEnabled: Boolean = true,
    val preferredSubtitle: String = "",
    val diagnosticsVisible: Boolean = false,
    val gesturesEnabled: Boolean = true,
    val displayResampleSync: Boolean = false,
    val interpolationEnabled: Boolean = false,
    val interpolationScaler: String = "oversample",
    val fileLoggingEnabled: Boolean = false,
    val librarySort: String = "NAME",
    val lastDestination: String = "",
    val lastLibraryPath: String = "",
    // The history scope last seen for the server at this "host:port", so the
    // cached listing shows its watch state before the connect confirms it.
    val historyScopeOrigin: String = "",
    val historyScope: String = "",
    // Server recents as history keys (serverHistoryKey), newest first, every
    // server's together; the UI shows the current server's.
    val recentServerKeys: List<String> = emptyList(),
    val recentLocalUris: List<String> = emptyList(),
    val recentLocalRootUris: List<String> = emptyList(),
    val playbackPositions: Map<String, PlaybackProgress> = emptyMap(),
    val playbackHistoryLimit: Int = MAX_POSITIONS,
    val skipSeconds: Int = DEFAULT_SKIP_SECONDS,
    // The picked folder's Uri; empty for the app's own. Not in a backup: the
    // access it stands for was given to this app on this device.
    val downloadsFolder: String = "",
)

/**
 * Saved watch state for one file. Completed playthroughs keep an entry with
 * position == duration (shown as 100%) rather than being deleted, so the
 * history survives; resume logic already ignores points inside the end
 * window. Duration/timestamp are 0 for entries written before they existed.
 */
data class PlaybackProgress(
    val positionSeconds: Double,
    val durationSeconds: Double = 0.0,
    val lastPlayedAtMillis: Long = 0L,
)

class AppPreferencesStore internal constructor(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.phaseThreeDataStore)

    val values: Flow<AppPreferences> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map(::decode)

    suspend fun setHost(value: String) = set(Keys.HOST, value)
    suspend fun setPort(value: Int) = set(Keys.PORT, value)
    suspend fun setAutoPlayNext(value: Boolean) = set(Keys.AUTO_PLAY_NEXT, value)
    suspend fun setModel(value: String) = set(Keys.MODEL, value)
    suspend fun setQualityTier(value: String) = set(Keys.QUALITY_TIER, value)
    suspend fun setFitMode(value: String) = set(Keys.FIT_MODE, value)
    suspend fun setResizeAlgorithm(value: String) = set(Keys.RESIZE_ALGORITHM, value)
    suspend fun setDebandEnabled(value: Boolean) = set(Keys.DEBAND_ENABLED, value)
    suspend fun setTenBitVideo(value: Boolean) = set(Keys.TEN_BIT_VIDEO, value)
    suspend fun setHdrOutput(value: Boolean) = set(Keys.HDR_OUTPUT, value)
    suspend fun setCacheMib(value: Int) = set(Keys.CACHE_MIB, validCacheMib(value))
    suspend fun setSubtitlesEnabled(value: Boolean) = set(Keys.SUBTITLES_ENABLED, value)
    suspend fun setPreferredSubtitle(value: String) = set(Keys.PREFERRED_SUBTITLE, value)
    suspend fun setDiagnosticsVisible(value: Boolean) = set(Keys.DIAGNOSTICS_VISIBLE, value)
    suspend fun setGesturesEnabled(value: Boolean) = set(Keys.GESTURES_ENABLED, value)
    suspend fun setDisplayResampleSync(value: Boolean) = set(Keys.DISPLAY_RESAMPLE_SYNC, value)
    suspend fun setInterpolationEnabled(value: Boolean) = set(Keys.INTERPOLATION_ENABLED, value)
    suspend fun setInterpolationScaler(value: String) = set(Keys.INTERPOLATION_SCALER, value)
    suspend fun setFileLoggingEnabled(value: Boolean) = set(Keys.FILE_LOGGING, value)
    suspend fun setLibrarySort(value: String) = set(Keys.LIBRARY_SORT, value)
    suspend fun setPlaybackHistoryLimit(value: Int) =
        set(Keys.PLAYBACK_HISTORY_LIMIT, value.coerceIn(1, MAX_POSITIONS_LIMIT))
    suspend fun setSkipSeconds(value: Int) =
        set(Keys.SKIP_SECONDS, value.coerceIn(1, MAX_SKIP_SECONDS))
    suspend fun setDownloadsFolder(value: String) = set(Keys.DOWNLOADS_FOLDER, value)
    suspend fun setLastDestination(value: String) = set(Keys.LAST_DESTINATION, value)
    suspend fun setLastLibraryPath(value: String) = set(Keys.LAST_LIBRARY_PATH, value)

    /** One-shot read for the backup export. */
    suspend fun snapshot(): AppPreferences = values.first()

    /**
     * Writes a whole [AppPreferences] in one transaction, for a backup
     * restore. Every key is set, so the caller decides what "absent from the
     * file" means by passing the current value through (see [BackupCodec]).
     */
    suspend fun importAll(value: AppPreferences) {
        dataStore.edit { preferences ->
            preferences[Keys.HOST] = value.host
            preferences[Keys.PORT] = value.port
            preferences[Keys.AUTO_PLAY_NEXT] = value.autoPlayNext
            preferences[Keys.MODEL] = value.model
            preferences[Keys.QUALITY_TIER] = value.qualityTier
            preferences[Keys.FIT_MODE] = value.fitMode
            preferences[Keys.RESIZE_ALGORITHM] = value.resizeAlgorithm
            preferences[Keys.DEBAND_ENABLED] = value.debandEnabled
            preferences[Keys.TEN_BIT_VIDEO] = value.tenBitVideo
            preferences[Keys.HDR_OUTPUT] = value.hdrOutput
            preferences[Keys.CACHE_MIB] = validCacheMib(value.cacheMib)
            preferences[Keys.SUBTITLES_ENABLED] = value.subtitlesEnabled
            preferences[Keys.PREFERRED_SUBTITLE] = value.preferredSubtitle
            preferences[Keys.DIAGNOSTICS_VISIBLE] = value.diagnosticsVisible
            preferences[Keys.GESTURES_ENABLED] = value.gesturesEnabled
            preferences[Keys.DISPLAY_RESAMPLE_SYNC] = value.displayResampleSync
            preferences[Keys.INTERPOLATION_ENABLED] = value.interpolationEnabled
            preferences[Keys.INTERPOLATION_SCALER] = value.interpolationScaler
            preferences[Keys.FILE_LOGGING] = value.fileLoggingEnabled
            preferences[Keys.LIBRARY_SORT] = value.librarySort
            preferences[Keys.LAST_DESTINATION] = value.lastDestination
            preferences[Keys.LAST_LIBRARY_PATH] = value.lastLibraryPath
            preferences[Keys.PLAYBACK_HISTORY_LIMIT] =
                value.playbackHistoryLimit.coerceIn(1, MAX_POSITIONS_LIMIT)
            preferences[Keys.SKIP_SECONDS] =
                value.skipSeconds.coerceIn(1, MAX_SKIP_SECONDS)
            preferences[Keys.DOWNLOADS_FOLDER] = value.downloadsFolder
            preferences[Keys.RECENTS] =
                value.recentServerKeys.filter(::isServerHistoryKey).take(MAX_RECENTS).joinToString("\n")
            preferences[Keys.LOCAL_RECENTS] =
                value.recentLocalUris.take(MAX_RECENTS).joinToString("\n")
            preferences[Keys.LOCAL_ROOT_RECENTS] =
                value.recentLocalRootUris.take(MAX_RECENTS).joinToString("\n")
            preferences[Keys.PLAYBACK_POSITIONS] = encodePositions(value.playbackPositions)
        }
    }

    /** [key] is a [serverHistoryKey]. */
    suspend fun addRecent(key: String) {
        if (!isServerHistoryKey(key)) return
        dataStore.edit { preferences ->
            val current = decodeServerRecents(preferences[Keys.RECENTS].orEmpty())
            preferences[Keys.RECENTS] = updateRecentPaths(current, key).joinToString("\n")
        }
    }

    suspend fun addRecentLocalUri(uri: String) {
        dataStore.edit { preferences ->
            val current = decodeRecents(preferences[Keys.LOCAL_RECENTS].orEmpty())
            preferences[Keys.LOCAL_RECENTS] = updateRecentPaths(current, uri).joinToString("\n")
        }
    }

    suspend fun addRecentLocalRootUri(uri: String) {
        dataStore.edit { preferences ->
            val current = decodeRecents(preferences[Keys.LOCAL_ROOT_RECENTS].orEmpty())
            preferences[Keys.LOCAL_ROOT_RECENTS] = updateRecentPaths(current, uri).joinToString("\n")
        }
    }

    /** Forgets the recents of the server [scope] names; other servers keep theirs. */
    suspend fun clearRecents(scope: String) {
        dataStore.edit { preferences ->
            val kept = decodeServerRecents(preferences[Keys.RECENTS].orEmpty())
                .filter { serverHistoryPath(it, scope) == null }
            if (kept.isEmpty()) {
                preferences.remove(Keys.RECENTS)
            } else {
                preferences[Keys.RECENTS] = kept.joinToString("\n")
            }
        }
    }

    suspend fun setHistoryScope(origin: String, scope: String) {
        dataStore.edit { preferences ->
            preferences[Keys.HISTORY_SCOPE_ORIGIN] = origin
            preferences[Keys.HISTORY_SCOPE] = scope
        }
    }

    /** Stores the resume point for a file; most recent first, bounded. */
    suspend fun setPlaybackPosition(key: String, seconds: Double, durationSeconds: Double) {
        if (!validHistoryKey(key) || !seconds.isFinite() || seconds < 0) return
        dataStore.edit { preferences ->
            val limit = historyLimit(preferences)
            val current = decodePositions(preferences[Keys.PLAYBACK_POSITIONS].orEmpty(), limit)
            val next = linkedMapOf(
                key to PlaybackProgress(seconds, durationSeconds.takeIf { it.isFinite() && it >= 0 } ?: 0.0,
                    System.currentTimeMillis()),
            )
            current.forEach { (k, v) -> if (k != key && next.size < limit) next[k] = v }
            preferences[Keys.PLAYBACK_POSITIONS] = encodePositions(next)
        }
    }

    suspend fun clearPlaybackPosition(key: String) {
        dataStore.edit { preferences ->
            val current = decodePositions(
                preferences[Keys.PLAYBACK_POSITIONS].orEmpty(),
                historyLimit(preferences),
            )
            if (key in current) {
                preferences[Keys.PLAYBACK_POSITIONS] = encodePositions(current - key)
            }
        }
    }

    private fun historyLimit(preferences: Preferences): Int =
        (preferences[Keys.PLAYBACK_HISTORY_LIMIT] ?: MAX_POSITIONS).coerceIn(1, MAX_POSITIONS_LIMIT)

    private suspend fun <T> set(key: Preferences.Key<T>, value: T) {
        dataStore.edit { it[key] = value }
    }

    private fun decode(preferences: Preferences) = AppPreferences(
        // Up to 1.4 the app had a built-in address, which it saved only once it
        // was edited. Whoever used it keeps it through the record of the last
        // connection ("host:port"). A changed port was always saved.
        host = preferences[Keys.HOST]
            ?: preferences[Keys.HISTORY_SCOPE_ORIGIN].orEmpty().substringBeforeLast(':', ""),
        port = preferences[Keys.PORT] ?: 8590,
        autoPlayNext = preferences[Keys.AUTO_PLAY_NEXT] ?: true,
        model = preferences[Keys.MODEL].orEmpty(),
        qualityTier = when (val tier = preferences[Keys.QUALITY_TIER] ?: "lossless-hevc") {
            "visually-lossless" -> "hevc-qp18"
            else -> tier
        },
        fitMode = preferences[Keys.FIT_MODE] ?: "fit",
        resizeAlgorithm = preferences[Keys.RESIZE_ALGORITHM].orEmpty(),
        debandEnabled = preferences[Keys.DEBAND_ENABLED] ?: false,
        tenBitVideo = preferences[Keys.TEN_BIT_VIDEO] ?: false,
        hdrOutput = preferences[Keys.HDR_OUTPUT] ?: true,
        cacheMib = validCacheMib(preferences[Keys.CACHE_MIB] ?: CACHE_DEFAULT_MIB),
        subtitlesEnabled = preferences[Keys.SUBTITLES_ENABLED] ?: true,
        preferredSubtitle = preferences[Keys.PREFERRED_SUBTITLE].orEmpty(),
        diagnosticsVisible = preferences[Keys.DIAGNOSTICS_VISIBLE] ?: false,
        gesturesEnabled = preferences[Keys.GESTURES_ENABLED] ?: true,
        displayResampleSync = preferences[Keys.DISPLAY_RESAMPLE_SYNC] ?: false,
        interpolationEnabled = preferences[Keys.INTERPOLATION_ENABLED] ?: false,
        interpolationScaler = preferences[Keys.INTERPOLATION_SCALER] ?: "oversample",
        fileLoggingEnabled = preferences[Keys.FILE_LOGGING] ?: false,
        librarySort = preferences[Keys.LIBRARY_SORT] ?: "NAME",
        lastDestination = preferences[Keys.LAST_DESTINATION].orEmpty(),
        lastLibraryPath = preferences[Keys.LAST_LIBRARY_PATH].orEmpty(),
        historyScopeOrigin = preferences[Keys.HISTORY_SCOPE_ORIGIN].orEmpty(),
        historyScope = preferences[Keys.HISTORY_SCOPE].orEmpty(),
        recentServerKeys = decodeServerRecents(preferences[Keys.RECENTS].orEmpty()),
        recentLocalUris = decodeRecents(preferences[Keys.LOCAL_RECENTS].orEmpty()),
        recentLocalRootUris = decodeRecents(preferences[Keys.LOCAL_ROOT_RECENTS].orEmpty()),
        playbackPositions = decodePositions(
            preferences[Keys.PLAYBACK_POSITIONS].orEmpty(),
            historyLimit(preferences),
        ),
        playbackHistoryLimit = historyLimit(preferences),
        skipSeconds = (preferences[Keys.SKIP_SECONDS] ?: DEFAULT_SKIP_SECONDS)
            .coerceIn(1, MAX_SKIP_SECONDS),
        downloadsFolder = preferences[Keys.DOWNLOADS_FOLDER].orEmpty(),
    )

    private object Keys {
        val HOST = stringPreferencesKey("host")
        val PORT = intPreferencesKey("port")
        val AUTO_PLAY_NEXT = booleanPreferencesKey("auto_play_next")
        val MODEL = stringPreferencesKey("model")
        val QUALITY_TIER = stringPreferencesKey("quality_tier")
        val FIT_MODE = stringPreferencesKey("fit_mode")
        val RESIZE_ALGORITHM = stringPreferencesKey("resize_algorithm")
        val DEBAND_ENABLED = booleanPreferencesKey("deband_enabled")
        val TEN_BIT_VIDEO = booleanPreferencesKey("ten_bit_video")
        val HDR_OUTPUT = booleanPreferencesKey("hdr_output")
        val CACHE_MIB = intPreferencesKey("cache_mib")
        val SUBTITLES_ENABLED = booleanPreferencesKey("subtitles_enabled")
        val PREFERRED_SUBTITLE = stringPreferencesKey("preferred_subtitle")
        val DIAGNOSTICS_VISIBLE = booleanPreferencesKey("diagnostics_visible")
        val GESTURES_ENABLED = booleanPreferencesKey("gestures_enabled")
        val DISPLAY_RESAMPLE_SYNC = booleanPreferencesKey("display_resample_sync")
        val INTERPOLATION_ENABLED = booleanPreferencesKey("interpolation_enabled")
        val INTERPOLATION_SCALER = stringPreferencesKey("interpolation_scaler")
        val FILE_LOGGING = booleanPreferencesKey("file_logging_enabled")
        val LIBRARY_SORT = stringPreferencesKey("library_sort")
        val LAST_DESTINATION = stringPreferencesKey("last_destination")
        val LAST_LIBRARY_PATH = stringPreferencesKey("last_library_path")
        val HISTORY_SCOPE_ORIGIN = stringPreferencesKey("history_scope_origin")
        val HISTORY_SCOPE = stringPreferencesKey("history_scope")
        val RECENTS = stringPreferencesKey("recent_paths")
        val LOCAL_RECENTS = stringPreferencesKey("recent_local_uris")
        val LOCAL_ROOT_RECENTS = stringPreferencesKey("recent_local_root_uris")
        val PLAYBACK_POSITIONS = stringPreferencesKey("playback_positions")
        val PLAYBACK_HISTORY_LIMIT = intPreferencesKey("playback_history_limit")
        val SKIP_SECONDS = intPreferencesKey("skip_seconds")
        val DOWNLOADS_FOLDER = stringPreferencesKey("downloads_folder")
    }
}

internal fun decodeRecents(value: String): List<String> =
    value.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().take(MAX_RECENTS).toList()

/** Server recents; bare paths saved before recents were scoped by server are dropped. */
internal fun decodeServerRecents(value: String): List<String> =
    decodeRecents(value).filter(::isServerHistoryKey)

internal fun updateRecentPaths(current: List<String>, path: String): List<String> =
    (listOf(path) + current.filterNot { it == path })
        .filter { it.isNotEmpty() && '\n' !in it && '\r' !in it }.take(MAX_RECENTS)

/**
 * One "key<US>seconds<US>duration<US>lastPlayedMillis" entry per line,
 * insertion order = most recent first. Legacy lines carry only the seconds
 * field; keys never contain the separator.
 */
internal fun decodePositions(
    value: String,
    limit: Int = MAX_POSITIONS,
): Map<String, PlaybackProgress> = buildMap {
    value.lineSequence().forEach { line ->
        val parts = line.split('\u001F')
        if (parts.size < 2 || parts[0].isEmpty()) return@forEach
        // Server history from before it was scoped by server could belong
        // to any server; it is not carried over.
        if (isUnscopedServerKey(parts[0])) return@forEach
        val seconds = parts[1].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
            ?: return@forEach
        val duration = parts.getOrNull(2)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0 } ?: 0.0
        val playedAt = parts.getOrNull(3)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        if (size < limit) put(parts[0], PlaybackProgress(seconds, duration, playedAt))
    }
}

internal fun encodePositions(value: Map<String, PlaybackProgress>) =
    value.entries.filter { validHistoryKey(it.key) }.joinToString("\n") { (k, v) ->
        "$k\u001F${v.positionSeconds}\u001F${v.durationSeconds}\u001F${v.lastPlayedAtMillis}"
    }

internal fun validHistoryKey(key: String): Boolean =
    key.isNotEmpty() && key.none { it == '\r' || it == '\n' || it == '\u001F' }

/**
 * Which server's library a history entry belongs to. Two servers can hold
 * different media at the same path, so a path alone does not identify a
 * file. The server's own stable server_id is preferred, so history follows it
 * across address changes; a server without one is known by its address.
 */
internal fun serverHistoryScope(serverId: String?, host: String, port: Int): String =
    // Capabilities only carries an id within its [A-Za-z0-9_-]{1,64} guarantee,
    // so it cannot collide with the key's own punctuation.
    if (serverId != null) "id:$serverId" else "addr:${normalizedHost(host)}:$port"

/** Lower-case, without IPv6 brackets or a DNS root dot, so one address has one spelling. */
internal fun normalizedHost(host: String): String =
    host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)

/** The history and recents key of [path] in the library [scope] names. */
internal fun serverHistoryKey(scope: String, path: String): String = "server[$scope]:$path"

/** The library path [key] names under [scope], or null when it is another server's or not a server key. */
internal fun serverHistoryPath(key: String, scope: String): String? {
    val prefix = "server[$scope]:"
    return if (key.startsWith(prefix)) key.substring(prefix.length) else null
}

internal fun isServerHistoryKey(key: String): Boolean = key.startsWith("server[") && validHistoryKey(key)

/** "server:<path>", from before history was scoped by server. */
internal fun isUnscopedServerKey(key: String): Boolean = key.startsWith("server:")

/** Whether this reads as watched to the end: anything the UI would round to 100% does. */
internal val PlaybackProgress?.isWatched: Boolean
    get() = this != null && durationSeconds > 0 && (positionSeconds / durationSeconds * 100).roundToInt() >= 100

internal const val MAX_RECENTS = 20

/** Default watch-history size; the setting can raise it to the hard cap. */
internal const val MAX_POSITIONS = 50
internal const val MAX_POSITIONS_LIMIT = 1000

/** Default jump for the player's skip buttons, keys and media controls: 1:25. */
internal const val DEFAULT_SKIP_SECONDS = 85
internal const val MAX_SKIP_SECONDS = 3600

/**
 * Parses a skip amount typed as plain seconds ("85") or minutes:seconds
 * ("1:25"). Returns null for anything else or outside 1..[MAX_SKIP_SECONDS].
 */
internal fun parseSkipDuration(text: String): Int? {
    val parts = text.trim().split(':')
    val seconds = when (parts.size) {
        1 -> parts[0].toIntOrNull()
        2 -> {
            val minutes = parts[0].toIntOrNull()
            val rest = parts[1].takeIf { it.length == 2 }?.toIntOrNull()?.takeIf { it in 0..59 }
            if (minutes == null || rest == null || minutes < 0) null else minutes * 60 + rest
        }
        else -> null
    }
    return seconds?.takeIf { it in 1..MAX_SKIP_SECONDS }
}

/** "1:25" for 85; the form [parseSkipDuration] reads back. */
internal fun formatSkipDuration(seconds: Int): String =
    "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
