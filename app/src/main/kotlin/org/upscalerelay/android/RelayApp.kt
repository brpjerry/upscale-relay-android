package org.upscalerelay.android

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.Build
import android.media.AudioManager
import android.content.Intent
import android.text.format.DateUtils
import android.view.View
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.automirrored.outlined.Toc
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SortByAlpha
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ripple
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.upscalerelay.client.RelaySessionController
import org.upscalerelay.client.SessionState
import org.upscalerelay.player.mpv.MpvPlaybackState
import org.upscalerelay.player.mpv.MpvSurfaceView
import org.upscalerelay.player.mpv.MpvTrack
import org.upscalerelay.protocol.ChapterInfo
import org.upscalerelay.protocol.LibraryNode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun RelayApp(viewModel: RelayViewModel, inPictureInPicture: Boolean = false) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val playing = state.playingPath != null
    LandscapePlaybackOrientation(active = playing && !inPictureInPicture)
    SystemBars(dark = dark, immersive = playing)

    // Material You on Android 12+: take the palette from the system so the
    // app matches the rest of the device. The static schemes below are the
    // pre-12 fallback; they only overrode four roles, which left every other
    // surface on Material's purple-tinted baseline — the source of the odd
    // near-white shades.
    val themeContext = LocalContext.current
    val colorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(themeContext) else dynamicLightColorScheme(themeContext)
        dark -> phaseThreeDarkColors()
        else -> phaseThreeLightColors()
    }
    MaterialTheme(colorScheme = colorScheme) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { size -> viewModel.updateDisplaySize(size.width, size.height) },
            color = MaterialTheme.colorScheme.background,
        ) {
            when {
                playing -> PlayerScreen(viewModel, state, inPictureInPicture)
                // Wait for persisted state before drawing any destination so
                // restoration never flashes an obsolete screen.
                !state.preferencesLoaded -> Box(Modifier.fillMaxSize())
                else -> Box(Modifier.fillMaxSize()) {
                    TabletShell(viewModel, state)
                    ShellLoadingOverlay(state)
                }
            }
        }
    }
}

private fun phaseThreeDarkColors(): ColorScheme = darkColorScheme(
    primary = Color(0xff9ecaff),
    secondary = Color(0xffb8c8dc),
    background = Color(0xff111418),
    surface = Color(0xff111418),
    surfaceVariant = Color(0xff252a31),
    surfaceContainerLowest = Color(0xff0c0f12),
    surfaceContainerLow = Color(0xff181c21),
    surfaceContainer = Color(0xff1c2127),
    surfaceContainerHigh = Color(0xff262b32),
    surfaceContainerHighest = Color(0xff30363e),
)

private fun phaseThreeLightColors() = lightColorScheme(
    primary = Color(0xff245f99),
    secondary = Color(0xff4f6072),
    background = Color(0xfff8f9fd),
    surface = Color(0xfff8f9fd),
    surfaceVariant = Color(0xffe8edf4),
    surfaceContainerLowest = Color(0xffffffff),
    surfaceContainerLow = Color(0xfff2f4f9),
    surfaceContainer = Color(0xffecEff6),
    surfaceContainerHigh = Color(0xffe6e9f0),
    surfaceContainerHighest = Color(0xffe0e4eb),
)

@Composable
private fun SystemBars(dark: Boolean, immersive: Boolean) {
    val activity = LocalContext.current.findActivity()
    val view = LocalView.current
    DisposableEffect(activity, view, dark, immersive) {
        if (activity == null) return@DisposableEffect onDispose { }
        val controller = WindowCompat.getInsetsController(activity.window, view)
        controller.isAppearanceLightStatusBars = !dark && !immersive
        controller.isAppearanceLightNavigationBars = !dark && !immersive
        if (immersive) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (immersive) controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun LandscapePlaybackOrientation(active: Boolean) {
    val activity = LocalContext.current.findActivity()
    DisposableEffect(activity, active) {
        if (!active || activity == null) return@DisposableEffect onDispose { }
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            if (!activity.isChangingConfigurations) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * A LazyListState whose scroll position outlives the composable: it is seeded
 * from and saved back to the view model, so opening the player (which removes
 * the browser from composition) or reconnecting does not reset the list.
 */
@Composable
internal fun rememberPersistedListState(viewModel: RelayViewModel, key: String): LazyListState {
    val listState = remember(key) {
        val (index, offset) = viewModel.savedListScroll(key)
        LazyListState(index, offset)
    }
    DisposableEffect(key) {
        onDispose {
            viewModel.saveListScroll(
                key,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
            )
        }
    }
    return listState
}

/** True for phone-sized windows; the shell swaps rail for a bottom bar. */
@Composable
private fun windowWidthDp(): Float =
    LocalWindowInfo.current.containerSize.width / LocalDensity.current.density

@Composable
private fun isCompactWidth(): Boolean = windowWidthDp() < 600

@Composable
internal fun contentPadding() = if (isCompactWidth()) 16.dp else 28.dp

@Composable
private fun TabletShell(viewModel: RelayViewModel, state: RelayUiState) {
    if (isCompactWidth()) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Box(Modifier.weight(1f).fillMaxWidth()) { DestinationContent(viewModel, state) }
            NavigationBar {
                TabletDestination.entries.forEach { destination ->
                    NavigationBarItem(
                        selected = state.destination == destination,
                        onClick = { viewModel.selectDestination(destination) },
                        icon = { Icon(destination.icon, contentDescription = destination.label) },
                        label = { Text(destination.label) },
                    )
                }
            }
        }
        return
    }
    Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        NavigationRail(
            // A phone on its side is not high enough for all of them.
            modifier = Modifier.fillMaxHeight().width(104.dp).verticalScroll(rememberScrollState()),
            header = {
                Text(
                    "UR",
                    modifier = Modifier.padding(vertical = 20.dp),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            },
        ) {
            TabletDestination.entries.forEach { destination ->
                NavigationRailItem(
                    selected = state.destination == destination,
                    onClick = { viewModel.selectDestination(destination) },
                    icon = { Icon(destination.icon, contentDescription = destination.label) },
                    label = { Text(destination.label) },
                    alwaysShowLabel = true,
                )
            }
        }
        VerticalDivider()
        Box(Modifier.weight(1f).fillMaxHeight()) { DestinationContent(viewModel, state) }
    }
}

/**
 * The browse shell's share of the single loading overlay. It appears only for
 * a wait the user asked for: a manual connect, opening a folder, paging or
 * re-sorting the library. Everything the app does on its own — reconnecting
 * after the tablet wakes, after leaving the player, or on a cold start with a
 * cached listing — runs behind the list without showing anything.
 */
@Composable
private fun ShellLoadingOverlay(state: RelayUiState) {
    // The overlay dims but does not swallow touches: every control underneath
    // already disables itself while busy, and a connect attempt can sit on a
    // 15-second timeout — long enough that the navigation rail has to stay
    // reachable.
    //
    // One call site for both flags, so a wait that hands over from one to the
    // other cannot blink the overlay off and restart its appearance delay.
    if (state.busy || state.libraryLoading) {
        LoadingOverlay(
            label = if (state.sessionState == SessionState.BROWSING) "Loading…" else "Connecting…",
        )
    }
}

@Composable
private fun DestinationContent(viewModel: RelayViewModel, state: RelayUiState) {
    when (state.destination) {
        TabletDestination.SERVER -> ServerDestination(viewModel, state)
        TabletDestination.LOCAL -> LocalDestination(viewModel, state)
        TabletDestination.DOWNLOADS -> DownloadsDestination(viewModel, state)
        TabletDestination.RECENT -> RecentDestination(viewModel, state)
        TabletDestination.SETTINGS -> SettingsDestination(viewModel, state)
    }
}

private val TabletDestination.label: String
    get() = when (this) {
        TabletDestination.SERVER -> "Server"
        TabletDestination.LOCAL -> "Local"
        TabletDestination.DOWNLOADS -> "Downloads"
        TabletDestination.RECENT -> "Recent"
        TabletDestination.SETTINGS -> "Settings"
    }

private val TabletDestination.icon
    get() = when (this) {
        TabletDestination.SERVER -> Icons.Outlined.Dns
        TabletDestination.LOCAL -> Icons.Outlined.Folder
        TabletDestination.DOWNLOADS -> Icons.Outlined.Download
        TabletDestination.RECENT -> Icons.Outlined.History
        TabletDestination.SETTINGS -> Icons.Outlined.Settings
    }

@Composable
private fun LocalDestination(viewModel: RelayViewModel, state: RelayUiState) {
    val context = LocalContext.current
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            viewModel.openLocalDocument(uri.toString())
        }
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            viewModel.openLocalTree(uri.toString())
        }
    }
    val needsServer = state.capabilities == null || state.pairingHere != null
    BackHandler(enabled = state.localCanGoUp && !needsServer) { viewModel.upLocalDirectory() }
    // The files scroll by themselves.
    val scrolling = if (needsServer) Modifier.verticalScroll(rememberScrollState()) else Modifier
    Column(Modifier.fillMaxSize().then(scrolling).padding(contentPadding())) {
        DestinationHeader("Local files", "Android document picker · persisted read access")
        state.errorBesidePairing?.let { InlineError(it, viewModel::dismissError) }
        Spacer(Modifier.height(24.dp))
        if (needsServer) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(24.dp)) {
                    Text("Connect to the upscale server first", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text("Local video stays on this tablet except for its encoded video packets, which are sent to the relay server.")
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = viewModel::connect, enabled = !state.busy) { Text("Connect") }
                    PairingForm(viewModel, state)
                }
            }
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = { filePicker.launch(arrayOf("video/*", "application/x-matroska")) },
                enabled = !state.busy,
            ) { Text("Choose video") }
            OutlinedButton(
                onClick = { folderPicker.launch(null) },
                enabled = !state.busy,
            ) { Text("Choose folder") }
        }
        Spacer(Modifier.height(20.dp))
        val localListState =
            rememberPersistedListState(viewModel, "local:${state.localDirectoryName.orEmpty()}")
        LazyColumn(state = localListState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.localDirectoryName?.let { directoryName ->
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (state.localCanGoUp) {
                            TextButton(onClick = viewModel::upLocalDirectory, enabled = !state.busy) {
                                Text("← Up")
                            }
                        }
                        Text(
                            directoryName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        SortToggle(
                            sort = state.librarySort,
                            enabled = !state.busy,
                            onChange = viewModel::setLibrarySort,
                        )
                    }
                }
                if (state.localEntries.isEmpty()) {
                    item {
                        Text("This folder is empty.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                // Keys are namespaced: the same document can legitimately
                // appear in the tree listing and in the recents below.
                items(state.localEntries, key = { "entry:${it.uri}" }) { entry ->
                    Card(
                        modifier = Modifier.fillMaxWidth().fileCardClicks(
                            enabled = !state.busy,
                            onLongClick = if (entry.isDirectory) null else {
                                { viewModel.markWatched("local:${entry.uri}") }
                            },
                        ) { viewModel.openLocalEntry(entry) },
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (entry.isDirectory) Icons.Outlined.Folder else Icons.Outlined.Movie,
                                contentDescription = if (entry.isDirectory) "Folder" else "Video",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(16.dp))
                            Column {
                                Text(entry.name, fontWeight = FontWeight.Medium)
                                if (!entry.isDirectory) {
                                    Text(
                                        entry.mimeType.ifEmpty { "Video file" },
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    PlaybackHistoryText(state.playbackProgress["local:${entry.uri}"])
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(12.dp)) }
            }
            item { Text("Recent folders", style = MaterialTheme.typography.titleMedium) }
            if (state.recentLocalRootUris.isEmpty()) {
                item { Text("No local folders opened yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            items(state.recentLocalRootUris, key = { "root:$it" }) { value ->
                Card(
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !state.busy) {
                        viewModel.openLocalTree(value)
                    },
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(localUriLabel(value), fontWeight = FontWeight.Medium)
                        Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item { Spacer(Modifier.height(12.dp)) }
            item { Text("Recent local files", style = MaterialTheme.typography.titleMedium) }
            if (state.recentLocalUris.isEmpty()) {
                item { Text("No local files opened yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            } else {
                items(state.recentLocalUris, key = { "file:$it" }) { value ->
                    Card(
                        modifier = Modifier.fillMaxWidth().fileCardClicks(
                            enabled = !state.busy,
                            onLongClick = { viewModel.markWatched("local:$value") },
                        ) { viewModel.openRecentLocal(value) },
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(localUriLabel(value), fontWeight = FontWeight.Medium)
                            Text(
                                value,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            PlaybackHistoryText(state.playbackProgress["local:$value"])
                        }
                    }
                }
            }
        }
    }
}

/** Preset watch-history sizes offered in Settings (bounded by MAX_POSITIONS_LIMIT). */
private val PLAYBACK_HISTORY_CHOICES = listOf(50, 100, 250, 500, 1000)

/** "72% watched · 2 hours ago" line for a file with saved playback history. */
private fun playbackHistoryLabel(progress: PlaybackProgress?): String? {
    progress ?: return null
    val percent = progress.durationSeconds.takeIf { it > 0 }?.let { duration ->
        (progress.positionSeconds / duration * 100).roundToInt().coerceIn(0, 100)
    }
    val playedAt = progress.lastPlayedAtMillis.takeIf { it > 0 }?.let {
        DateUtils.getRelativeTimeSpanString(it).toString()
    }
    return when {
        percent != null && playedAt != null -> "$percent% watched · $playedAt"
        percent != null -> "$percent% watched"
        playedAt != null -> "Played $playedAt"
        else -> null
    }
}

/**
 * Tap-to-open plus optional long-press (a menu, or mark as watched) for a
 * file card, with long-press haptics. Directories pass a null onLongClick.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.fileCardClicks(
    enabled: Boolean,
    onLongClick: (() -> Unit)?,
    onClick: () -> Unit,
): Modifier {
    val haptics = LocalHapticFeedback.current
    return combinedClickable(
        enabled = enabled,
        onLongClick = onLongClick?.let {
            { haptics.performHapticFeedback(HapticFeedbackType.LongPress); it() }
        },
        onClick = onClick,
    )
}

/** One entry of a file's long-press menu. */
internal data class FileAction(val label: String, val onClick: () -> Unit)

/** A file that opens on a tap and offers [actions] on a long press. */
@Composable
internal fun FileCard(
    actions: List<FileAction>,
    onClick: () -> Unit,
    enabled: Boolean = true,
    colors: CardColors = CardDefaults.cardColors(),
    content: @Composable ColumnScope.() -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        Card(
            modifier = Modifier.fillMaxWidth().fileCardClicks(
                enabled = enabled,
                onLongClick = if (actions.isEmpty()) null else ({ menuOpen = true }),
                onClick = onClick,
            ),
            colors = colors,
            content = content,
        )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            actions.forEach { action ->
                DropdownMenuItem(
                    text = { Text(action.label) },
                    onClick = {
                        menuOpen = false
                        action.onClick()
                    },
                )
            }
        }
    }
}

/** What a long press on a video of the server offers, in its library and in Recent. */
private fun serverFileActions(viewModel: RelayViewModel, state: RelayUiState, path: String): List<FileAction> =
    listOfNotNull(
        FileAction("Download upscaled") { viewModel.downloadUpscaled(path) }
            .takeIf { state.capabilities?.downloads == true },
        watchedAction(viewModel, state, serverHistoryKey(state.historyScope, path)),
    )

internal fun watchedAction(viewModel: RelayViewModel, state: RelayUiState, key: String) =
    FileAction(if (state.playbackProgress[key].isWatched) "Mark unwatched" else "Mark watched") {
        viewModel.markWatched(key)
    }

/** Secondary-styled history line, rendered only when there is history. */
@Composable
internal fun PlaybackHistoryText(progress: PlaybackProgress?) {
    val label = playbackHistoryLabel(progress) ?: return
    Text(
        label,
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.bodySmall,
    )
}

private fun localUriLabel(value: String): String {
    val segment = value.toUri().lastPathSegment?.substringAfterLast('/') ?: return "Local video"
    // Providers like downloads use opaque document ids ("msf:12345") that
    // mean nothing to the user; show a human label instead.
    return if (':' in segment && segment.substringAfter(':').all(Char::isDigit)) {
        "Downloads video"
    } else {
        segment
    }
}

private val SessionState.userLabel: String
    get() = when (this) {
        SessionState.BROWSING -> "Connected"
        SessionState.FAILED -> "Connection lost"
        // In between, the app is connecting on its own behind a list that is
        // still usable; that is not something to announce.
        else -> ""
    }

@Composable
private fun ServerDestination(viewModel: RelayViewModel, state: RelayUiState) {
    // Nothing in the listing opens until the tablet is paired.
    if (state.currentDirectory == null || state.pairing != null) {
        ConnectPanel(viewModel, state)
        return
    }
    val compact = isCompactWidth()
    val detailShown = compact && state.selectedLibraryNode != null
    BackHandler(enabled = detailShown) { viewModel.clearLibrarySelection() }
    BackHandler(enabled = !detailShown && state.directoryStack.isNotEmpty()) {
        viewModel.upDirectory()
    }
    Column(Modifier.fillMaxSize().padding(contentPadding())) {
        DestinationHeader(
            title = state.capabilities?.serverName ?: "Server library",
            // "Connection lost" is the banner's companion, not its herald:
            // while the app is still reconnecting on its own, neither shows.
            subtitle = listOf(
                "${state.host}:${state.port}",
                state.sessionState.userLabel.takeIf {
                    state.sessionState != SessionState.FAILED || state.error != null
                }.orEmpty(),
            ).filter { it.isNotEmpty() }
                .joinToString("  ·  "),
            action = { OutlinedButton(onClick = viewModel::connect, enabled = !state.busy) { Text("Reconnect") } },
        )
        state.error?.let { InlineError(it, viewModel::dismissError) }
        Spacer(Modifier.height(if (compact) 12.dp else 20.dp))
        when {
            detailShown -> Column(Modifier.fillMaxSize()) {
                TextButton(onClick = viewModel::clearLibrarySelection) { Text("← All videos") }
                LibraryDetail(
                    viewModel = viewModel,
                    state = state,
                    node = state.selectedLibraryNode,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            compact -> LibraryList(viewModel, state, Modifier.fillMaxSize())
            else -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                LibraryList(viewModel, state, Modifier.weight(1.15f).fillMaxHeight())
                VerticalDivider()
                LibraryDetail(
                    viewModel = viewModel,
                    state = state,
                    node = state.selectedLibraryNode,
                    modifier = Modifier.weight(0.85f).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun LibraryList(viewModel: RelayViewModel, state: RelayUiState, modifier: Modifier) {
    val directory = state.currentDirectory ?: return
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state.directoryStack.isNotEmpty()) {
                TextButton(onClick = viewModel::upDirectory) { Text("← Up") }
            }
            Text(
                directory.path.ifEmpty { "Library" },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // Date order needs server-side support; old servers only sort by
            // name, so the toggle is hidden rather than silently wrong.
            if ("mtime" in state.capabilities?.librarySortKeys.orEmpty()) {
                SortToggle(
                    sort = state.librarySort,
                    enabled = !state.busy && !state.libraryLoading,
                    onChange = viewModel::setLibrarySort,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        val listState = rememberPersistedListState(viewModel, "server:${directory.path}")
        LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(directory.children, key = { it.path }) { node ->
                LibraryItem(
                    node = node,
                    progress = state.playbackProgress[serverHistoryKey(state.historyScope, node.path)],
                    selected = state.selectedLibraryNode?.path == node.path,
                    enabled = !state.busy && !state.libraryLoading,
                    actions = if (node.type == LibraryNode.Type.FILE) {
                        serverFileActions(viewModel, state, node.path)
                    } else {
                        emptyList()
                    },
                ) {
                    if (node.type == LibraryNode.Type.DIRECTORY) viewModel.openDirectory(node)
                    else viewModel.selectLibraryNode(node)
                }
            }
            if (state.libraryNextCursor != null) {
                // Paging shows the shared loading overlay, not a second
                // spinner down here.
                item(key = "library-page-footer") {
                    Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                        TextButton(
                            onClick = viewModel::loadMoreLibrary,
                            enabled = !state.libraryLoading,
                        ) { Text("Load more") }
                    }
                }
            }
        }
    }
}

/** Two-way switch between alphabetical and newest-first file ordering. */
@Composable
private fun SortToggle(sort: LibrarySort, enabled: Boolean, onChange: (LibrarySort) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = sort == LibrarySort.NAME,
            onClick = { onChange(LibrarySort.NAME) },
            enabled = enabled,
            label = { Text("A–Z") },
            leadingIcon = {
                Icon(Icons.Outlined.SortByAlpha, contentDescription = null, Modifier.size(18.dp))
            },
        )
        FilterChip(
            selected = sort == LibrarySort.DATE,
            onClick = { onChange(LibrarySort.DATE) },
            enabled = enabled,
            label = { Text("Newest") },
            leadingIcon = {
                Icon(Icons.Outlined.Schedule, contentDescription = null, Modifier.size(18.dp))
            },
        )
    }
}

@Composable
private fun ConnectPanel(viewModel: RelayViewModel, state: RelayUiState) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Card(
            Modifier.fillMaxWidth(if (isCompactWidth()) 1f else 0.72f),
            colors = CardDefaults.cardColors(),
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Connect to your relay", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Browse and play the server library from this tablet.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(24.dp))
                ServerAddressFields(viewModel, state)
                PairingForm(viewModel, state)
                state.errorBesidePairing?.let {
                    Spacer(Modifier.height(16.dp))
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(24.dp))
                Button(onClick = viewModel::connect, enabled = !state.busy && state.preferencesLoaded) {
                    Text(if (state.busy) "Connecting" else "Connect")
                }
                if (state.discoveredServers.isNotEmpty()) {
                    Spacer(Modifier.height(28.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "Discovered on this network",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(Modifier.height(8.dp))
                    state.discoveredServers.forEach { server ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clickable(enabled = !state.busy) { viewModel.connectTo(server) },
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(server.serviceName, fontWeight = FontWeight.Medium)
                                    Text(
                                        "${server.host}:${server.port}",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Text("Connect", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DestinationHeader(
    title: String,
    subtitle: String,
    action: @Composable () -> Unit = {},
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        action()
    }
}

/**
 * The server address fields shared by the connect panel and Settings. A value
 * that cannot be connected to is marked on its own field as it is typed, so a
 * Connect that will fail says why where it was pressed.
 */
@Composable
private fun ServerAddressFields(
    viewModel: RelayViewModel,
    state: RelayUiState,
    trailing: @Composable () -> Unit = {},
) {
    // Empty is how a fresh install starts: a mistake only once it was typed in.
    var hostEdited by rememberSaveable { mutableStateOf(false) }
    val hostMissing = state.host.isBlank()
    val portInvalid = state.port.toIntOrNull()?.takeIf { it in 1..65535 } == null
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = state.host,
            onValueChange = {
                hostEdited = true
                viewModel.setHost(it)
            },
            label = { Text("Server host") },
            singleLine = true,
            isError = hostMissing && hostEdited,
            supportingText = if (hostMissing) {
                { Text("Enter the server's address") }
            } else {
                null
            },
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = state.port,
            onValueChange = viewModel::setPort,
            label = { Text("Port") },
            singleLine = true,
            isError = portInvalid,
            supportingText = if (portInvalid) {
                { Text("1 to 65535") }
            } else {
                null
            },
            modifier = Modifier.width(150.dp),
        )
        trailing()
    }
}

/**
 * Asks for the code of a server that lets in paired devices only, once a
 * connect found that out. The answer to a wrong code stands in the same
 * place, and the field stays for the next one.
 */
@Composable
private fun PairingForm(viewModel: RelayViewModel, state: RelayUiState) {
    val request = state.pairingHere ?: return
    // Not saved with the screen: a code is a secret while it lasts.
    var code by remember(request.host, request.port) { mutableStateOf("") }
    val complete = code.length == PAIRING_CODE_DIGITS && !state.busy
    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Text(
            request.message,
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = if (request.codeRefused) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
        Text(
            "The server shows a six-digit code when you run relay-server --pair on it.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Row(
            Modifier.padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = code,
                onValueChange = { typed -> code = typed.filter { it in '0'..'9' }.take(PAIRING_CODE_DIGITS) },
                label = { Text("Pairing code") },
                singleLine = true,
                isError = request.codeRefused,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { if (complete) viewModel.pair(code) }),
                modifier = Modifier.weight(1f, fill = false).widthIn(max = 200.dp),
            )
            Button(onClick = { viewModel.pair(code) }, enabled = complete) { Text("Pair") }
        }
    }
}

@Composable
internal fun InlineError(message: String, onDismiss: () -> Unit) {
    Card(
        // Announced when it appears: it is usually the answer to something
        // the user just pressed.
        Modifier.fillMaxWidth().padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer)
            TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
}

@Composable
private fun LibraryItem(
    node: LibraryNode,
    progress: PlaybackProgress?,
    selected: Boolean,
    enabled: Boolean,
    actions: List<FileAction>,
    onClick: () -> Unit,
) {
    FileCard(
        actions = actions,
        enabled = enabled,
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (node.type == LibraryNode.Type.DIRECTORY) Icons.Outlined.Folder else Icons.Outlined.Movie,
                contentDescription = if (node.type == LibraryNode.Type.DIRECTORY) "Folder" else "Video",
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(16.dp))
            Column {
                Text(node.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                PlaybackHistoryText(progress)
            }
        }
    }
}

@Composable
private fun LibraryDetail(
    viewModel: RelayViewModel,
    state: RelayUiState,
    node: LibraryNode?,
    modifier: Modifier = Modifier,
) {
    Box(modifier.padding(12.dp), contentAlignment = Alignment.Center) {
        if (node == null) {
            Text("Select a video to see playback details.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Box
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(
                Modifier.size(180.dp),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Filled.PlayArrow,
                        contentDescription = "Play",
                        modifier = Modifier.size(96.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
            Text(node.name, style = MaterialTheme.typography.titleLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(10.dp))
            Text(
                "${state.selectedModel.ifEmpty { "Default model" }}  ·  ${state.qualityTier}  ·  " +
                    "${state.fitMode}  ·  ${state.resizeAlgorithm.ifEmpty { "Server resize" }}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))
            Button(onClick = { viewModel.openFile(node) }, enabled = !state.busy) {
                Text(if (state.busy) "Opening" else "Play")
            }
        }
    }
}

@Composable
private fun RecentDestination(viewModel: RelayViewModel, state: RelayUiState) {
    Column(Modifier.fillMaxSize().padding(contentPadding())) {
        DestinationHeader(
            title = "Recent",
            subtitle = "Your latest server-library videos",
            action = {
                if (state.recentPaths.isNotEmpty()) {
                    TextButton(onClick = viewModel::clearRecents) { Text("Clear") }
                }
            },
        )
        state.error?.let { InlineError(it, viewModel::dismissError) }
        Spacer(Modifier.height(20.dp))
        if (state.recentPaths.isEmpty()) {
            PlaceholderCard("Videos you open will appear here.")
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.recentPaths, key = { it }) { path ->
                    FileCard(
                        actions = serverFileActions(viewModel, state, path),
                        onClick = { viewModel.openRecent(path) },
                    ) {
                        Column(Modifier.padding(18.dp)) {
                            Text(path.substringAfterLast('/'), style = MaterialTheme.typography.titleMedium)
                            Text(path, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            PlaybackHistoryText(state.playbackProgress[serverHistoryKey(state.historyScope, path)])
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsDestination(viewModel: RelayViewModel, state: RelayUiState) {
    // A server can publish twenty or more models; listed inline they pushed
    // every other setting off the screen, so they get a page of their own.
    var modelPageOpen by rememberSaveable { mutableStateOf(false) }
    if (modelPageOpen) {
        ModelSettingsPage(viewModel, state) { modelPageOpen = false }
        return
    }
    Column(Modifier.fillMaxSize().padding(contentPadding()).imePadding()) {
        DestinationHeader("Settings", "Tablet and relay preferences")
        // Settings has its own Connect button, so what that connect (or
        // anything else here) ran into belongs on this screen too, above the
        // list so it stays in view wherever the list is scrolled.
        state.errorBesidePairing?.let { InlineError(it, viewModel::dismissError) }
        Spacer(Modifier.height(20.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            item {
                SettingsSection("Connection") {
                    ServerAddressFields(viewModel, state) {
                        Button(onClick = viewModel::connect, enabled = !state.busy) { Text("Connect") }
                    }
                    PairingForm(viewModel, state)
                    if (state.discoveredServers.isNotEmpty()) {
                        Text("Discovered servers", style = MaterialTheme.typography.labelLarge)
                        state.discoveredServers.forEach { server ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !state.busy) { viewModel.connectTo(server) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(server.serviceName)
                                    Text(
                                        "${server.host}:${server.port}",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Text("Connect", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
            item {
                SettingsSection("Playback defaults") {
                    Text("Model", style = MaterialTheme.typography.labelLarge)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { modelPageOpen = true }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            state.selectedModel.ifEmpty { "Server default" },
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text("Change", color = MaterialTheme.colorScheme.primary)
                    }
                    Text("Quality", style = MaterialTheme.typography.labelLarge)
                    state.capabilities?.qualityOptions.orEmpty()
                        .filter { it.androidSupported && it.id in RelaySessionController.ANDROID_HEVC_TIERS }
                        .forEach { option ->
                            RadioSetting(option.label, state.qualityTier == option.id) {
                                viewModel.setQualityTier(option.id)
                            }
                        }
                    TenBitVideoToggle(viewModel, state)
                    HdrOutputToggle(viewModel, state)
                    CacheSizeSetting(viewModel, state, MaterialTheme.typography.labelLarge)
                    Text("Framing", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RelaySessionController.FIT_MODES.forEach { mode ->
                            FilterChip(
                                selected = state.fitMode == mode,
                                onClick = { viewModel.setFitMode(mode) },
                                label = { Text(mode.replaceFirstChar(Char::uppercase)) },
                            )
                        }
                    }
                    Text("Downscale filter", style = MaterialTheme.typography.labelLarge)
                    RadioSetting("Server default", state.resizeAlgorithm.isEmpty()) {
                        viewModel.setResizeAlgorithm("")
                    }
                    state.capabilities?.resizeAlgorithms.orEmpty().forEach { algorithm ->
                        RadioSetting(algorithm, state.resizeAlgorithm == algorithm) {
                            viewModel.setResizeAlgorithm(algorithm)
                        }
                    }
                    SettingToggle("Enable subtitles by default", state.subtitlesEnabled, viewModel::setSubtitlesEnabled)
                    SettingToggle("GPU deband", state.debandEnabled, viewModel::setDebandEnabled)
                }
            }
            item {
                SettingsSection("Player") {
                    SettingToggle(
                        "Play the next video automatically",
                        state.autoPlayNext,
                        viewModel::setAutoPlayNext,
                    )
                    Text(
                        if (state.autoPlayNext) {
                            "When a video ends, the next unwatched file in the same folder starts."
                        } else {
                            "When a video ends, the player closes and returns to the library."
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    SettingToggle("Touch gestures", state.gesturesEnabled, viewModel::setGesturesEnabled)
                    SettingToggle("Diagnostic overlay", state.diagnosticsVisible, viewModel::setDiagnosticsVisible)
                    SettingToggle(
                        "Save diagnostic log to Documents",
                        state.fileLoggingEnabled,
                        viewModel::setFileLoggingEnabled,
                    )
                    state.logFileName?.let { name ->
                        Text(
                            "Logging to Documents/UpscaleRelay/$name",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text("Watch history size", style = MaterialTheme.typography.labelLarge)
                    Text(
                        "How many files keep a saved position and watched label.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PLAYBACK_HISTORY_CHOICES.forEach { choice ->
                            FilterChip(
                                selected = state.playbackHistoryLimit == choice,
                                onClick = { viewModel.setPlaybackHistoryLimit(choice) },
                                label = { Text(choice.toString()) },
                            )
                        }
                    }
                    SkipSetting(state.skipSeconds, viewModel::setSkipSeconds)
                    VideoSyncPreferenceControls(viewModel, state)
                }
            }
            item { SettingsSection("Downloads") { DownloadsFolderSetting(viewModel, state) } }
            item { BackupSection(viewModel, state) }
        }
    }
}

/**
 * Amount for the player's skip buttons, arrow/J/L keys and notification
 * fast forward/rewind, typed as "1:25" or "85". The
 * field keeps whatever is typed; only a valid amount is saved.
 */
@Composable
private fun SkipSetting(seconds: Int, onChange: (Int) -> Unit) {
    var text by remember { mutableStateOf(formatSkipDuration(seconds)) }
    // Follow external changes (a backup import) unless they match what is typed.
    LaunchedEffect(seconds) {
        if (parseSkipDuration(text) != seconds) text = formatSkipDuration(seconds)
    }
    val valid = parseSkipDuration(text) != null
    Text("Skip amount", style = MaterialTheme.typography.labelLarge)
    OutlinedTextField(
        value = text,
        onValueChange = { value ->
            text = value
            parseSkipDuration(value)?.let(onChange)
        },
        label = { Text("Minutes:seconds") },
        supportingText = {
            Text(
                if (valid) {
                    "The player's skip buttons, arrow keys and notification controls jump this far."
                } else {
                    "Enter m:ss or seconds, up to 60:00."
                },
            )
        },
        isError = !valid,
        singleLine = true,
        modifier = Modifier.width(220.dp),
    )
}

/**
 * Export/import of everything the app persists. The document picker handles
 * the destination, so the file can land in Downloads or anywhere else the
 * user keeps backups, and import reads it from wherever it ended up.
 */
@Composable
private fun BackupSection(viewModel: RelayViewModel, state: RelayUiState) {
    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri -> if (uri != null) viewModel.exportData(uri) }
    // Anything goes on the way in: a backup copied from a PC often arrives
    // as octet-stream, and the contents are validated on read anyway.
    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) viewModel.importData(uri) }

    SettingsSection("Backup") {
        Text(
            "Save the connection details, playback and player settings, recent " +
                "files, and watch history to a JSON file you can read, edit, and " +
                "restore — here or on another tablet. Downloads and their folder " +
                "stay with this device.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { exportPicker.launch(viewModel.suggestedBackupFileName()) }) {
                Text("Export data")
            }
            OutlinedButton(onClick = { importPicker.launch(arrayOf("*/*")) }) {
                Text("Import data")
            }
        }
        state.backupStatus?.let { status ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    status.message,
                    modifier = Modifier.weight(1f),
                    color = if (status.failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = viewModel::dismissBackupStatus) { Text("Dismiss") }
            }
        }
    }
}

/**
 * Typed equivalents of the mpv.conf video-sync/interpolation/tscale
 * preferences. Relay plumbing (vo, rebase-start-time, hwdec, epoch reloads)
 * is not user-configurable.
 */
@Composable
private fun VideoSyncPreferenceControls(viewModel: RelayViewModel, state: RelayUiState) {
    Column {
        SettingToggle(
            "Display-resample video sync",
            state.displayResampleSync,
            viewModel::setDisplayResampleSync,
        )
        if (state.displayResampleSync) {
            SettingToggle(
                "Motion interpolation",
                state.interpolationEnabled,
                viewModel::setInterpolationEnabled,
            )
        }
        if (state.displayResampleSync && state.interpolationEnabled) {
            Text("Interpolation scaler", style = MaterialTheme.typography.labelLarge)
            org.upscalerelay.player.mpv.MpvPlayerEngine.INTERPOLATION_SCALERS.forEach { scaler ->
                RadioSetting(scaler, state.interpolationScaler == scaler) {
                    viewModel.setInterpolationScaler(scaler)
                }
            }
        }
    }
}

/**
 * The default upscaling model, on a page of its own inside Settings. Opens
 * scrolled to the current choice; Back (system or the arrow) returns to the
 * settings list.
 */
@Composable
private fun ModelSettingsPage(viewModel: RelayViewModel, state: RelayUiState, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val models = state.capabilities?.models.orEmpty()
    val listState = rememberLazyListState()
    // Once per list: re-running it on every selection would yank the list
    // back to the top of the row the user just tapped. Keyed on the list
    // being there at all, because the page can open before the connect that
    // delivers it has finished.
    LaunchedEffect(models.isNotEmpty()) {
        val index = models.indexOfFirst { it.name == state.selectedModel }
        if (index > 0) listState.scrollToItem(index)
    }
    Column(Modifier.fillMaxSize().padding(contentPadding())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to settings")
            }
            Spacer(Modifier.width(8.dp))
            Column {
                Text("Model", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Used for the next video you start",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(20.dp))
        if (models.isEmpty()) {
            PlaceholderCard("The model list comes from the server and appears once it is connected.")
        } else {
            LazyColumn(state = listState) {
                items(models, key = { it.name }) { model ->
                    RadioSetting(
                        label = model.name,
                        selected = state.selectedModel == model.name,
                        supporting = model.supportingLabel(),
                    ) {
                        viewModel.setModel(model.name)
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            HorizontalDivider()
            content()
        }
    }
}

@Composable
private fun SettingToggle(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    supporting: String? = null,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label)
            supporting?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** "Use 10 bit video" (PROTOCOL.md §3.5 high_bit_depth "all"), in Settings and the player's sheet. */
@Composable
private fun TenBitVideoToggle(viewModel: RelayViewModel, state: RelayUiState) {
    SettingToggle(
        "Use 10 bit video",
        state.tenBitVideo,
        viewModel::setTenBitVideo,
        supporting = "Where the server and this device support it, HDR videos stream with 10-bit colour. " +
            "On, every other video does too: smoother gradients and a smaller stream, for more work on the server.",
    )
}

/**
 * "Cache size" (PROTOCOL.md §5), in Settings and the player's sheet, as on
 * the desktop. A change applies as playback goes on: nothing restarts.
 */
@Composable
private fun CacheSizeSetting(viewModel: RelayViewModel, state: RelayUiState, labelStyle: TextStyle) {
    Text("Cache size", style = labelStyle)
    Text(
        "How much video is held in memory ahead of playback. The server keeps it filled, so " +
            "lower-bitrate video is buffered further ahead and rides out longer network dropouts.",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CACHE_CHOICES_MIB.forEach { mib ->
            FilterChip(
                selected = state.cacheMib == mib,
                onClick = { viewModel.setCacheMib(mib) },
                label = { Text(formatCacheSize(mib) + if (mib == CACHE_DEFAULT_MIB) " (default)" else "") },
            )
        }
    }
    val session = state.relaySession
    val hint = cacheSizeHint(
        state.cacheMib,
        state.capabilities,
        state.qualityTier,
        // A session this server opened confirmed no target: it predates them.
        serverKeepsFixedBuffer = session != null && session.bufferTargetMillis == null,
    )
    if (hint.isNotEmpty()) {
        Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

/** "Show HDR videos in HDR" (docs/HDR_OUTPUT.md), in Settings and the player's sheet. */
@Composable
private fun HdrOutputToggle(viewModel: RelayViewModel, state: RelayUiState) {
    SettingToggle(
        "Show HDR videos in HDR",
        state.hdrOutput,
        viewModel::setHdrOutput,
        supporting = hdrOutputHint(state),
    )
}

/** What "Show HDR videos in HDR" does here and now (displayTargetFor's conditions). */
private fun hdrOutputHint(state: RelayUiState): String {
    val toneMapped = "HDR videos play tone-mapped to SDR"
    return when {
        Build.VERSION.SDK_INT < HDR_OUTPUT_MIN_SDK -> "Needs Android 13 or later. $toneMapped."
        !state.displayHdr.hdr -> "This display does not show HDR. $toneMapped."
        !state.hdrOutput -> "Off: $toneMapped."
        state.powerSave -> "The battery saver is on: $toneMapped until it is off."
        else -> "HDR videos play as HDR on this display" +
            (state.displayHdr.peakNits?.let { ", up to ${it.roundToInt()} nits" } ?: "") + "."
    }
}

@Composable
private fun RadioSetting(
    label: String,
    selected: Boolean,
    supporting: String? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        supporting?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun PlaceholderDestination(title: String, body: String) {
    Column(Modifier.fillMaxSize().padding(contentPadding())) {
        DestinationHeader(title, "Coming in a later phase")
        Spacer(Modifier.height(24.dp))
        PlaceholderCard(body)
    }
}

@Composable
internal fun PlaceholderCard(body: String) {
    Card(Modifier.fillMaxWidth()) {
        Text(body, Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerScreen(
    viewModel: RelayViewModel,
    state: RelayUiState,
    inPictureInPicture: Boolean = false,
) {
    var controlsVisible by remember { mutableStateOf(true) }
    var controlsLocked by remember { mutableStateOf(false) }
    var lockedButtonVisible by remember { mutableStateOf(false) }
    // Counts the presses that asked for the unlock button, so that each one
    // restarts the time it stays up.
    var lockedButtonRequests by remember { mutableIntStateOf(0) }
    val unlockInteractionSource = remember { MutableInteractionSource() }
    val unlockPressed by unlockInteractionSource.collectIsPressedAsState()
    var trackSheetVisible by remember { mutableStateOf(false) }
    var settingsSheetVisible by remember { mutableStateOf(false) }
    var chapterSheetVisible by remember { mutableStateOf(false) }
    var modelSheetVisible by remember { mutableStateOf(false) }
    var gestureMessage by remember { mutableStateOf<String?>(null) }
    // A drag on the seek bar in progress. Pressed buttons report through
    // chromeInteractionSource; a scrub can outlast the timeout and must not
    // have the bar it is dragging removed from under it.
    var scrubbing by remember { mutableStateOf(false) }
    val accessibilityManager = LocalAccessibilityManager.current
    val chromeInteractionSource = remember { MutableInteractionSource() }
    val chromePressed by chromeInteractionSource.collectIsPressedAsState()
    val duration = (state.session?.durationSeconds ?: state.mpvMetrics.durationSeconds).coerceAtLeast(0.0)
    // Show what the user asked for, not what the pipeline momentarily reports:
    // an active scrub wins, then a committed-but-still-restarting seek target,
    // and only then mpv's own clock.
    val position = (state.seekPreviewSeconds ?: state.seekTargetSeconds ?: state.mpvMetrics.positionSeconds)
        .coerceIn(0.0, duration.coerceAtLeast(0.001))

    // Back always returns to the library — including from the ENDED state,
    // which previously fell through and exited the application.
    BackHandler { viewModel.closePlayback() }

    LaunchedEffect(inPictureInPicture) {
        if (inPictureInPicture) {
            trackSheetVisible = false
            settingsSheetVisible = false
            chapterSheetVisible = false
            modelSheetVisible = false
        }
    }
    val sheetOpen = trackSheetVisible || settingsSheetVisible || chapterSheetVisible || modelSheetVisible

    // Space and the arrows belong to the player: the picture has the key focus
    // (MpvSurfaceView), and gets it back after a touch and when the control
    // that has it goes. Tab moves it to a button, which Space and Enter press.
    var picture by remember { mutableStateOf<View?>(null) }
    var controlsFocused by remember { mutableStateOf(false) }
    LaunchedEffect(picture) { picture?.requestFocus() }
    fun hideControls() {
        // Not from a button that stays, such as "Play original" on an error.
        if (controlsFocused) picture?.requestFocus()
        controlsVisible = false
    }
    LaunchedEffect(
        controlsVisible,
        controlsLocked,
        state.paused,
        state.seeking,
        sheetOpen,
        chromePressed,
        scrubbing,
    ) {
        if (
            controlsVisible && !controlsLocked && !state.paused && !state.seeking &&
            !sheetOpen && !chromePressed && !scrubbing
        ) {
            delay(
                accessibilityManager?.calculateRecommendedTimeoutMillis(
                    4_000, containsIcons = true, containsText = true, containsControls = true,
                ) ?: 4_000,
            )
            hideControls()
        }
    }
    LaunchedEffect(lockedButtonVisible, controlsLocked, lockedButtonRequests, unlockPressed) {
        // Not from under a finger: a press held across the timeout would
        // otherwise lose the button it is on and unlock nothing.
        if (controlsLocked && lockedButtonVisible && !unlockPressed) {
            delay(
                accessibilityManager?.calculateRecommendedTimeoutMillis(
                    4_000, containsIcons = true, containsControls = true,
                ) ?: 4_000,
            )
            lockedButtonVisible = false
        }
    }
    LaunchedEffect(gestureMessage) {
        if (gestureMessage != null) {
            delay(1_200)
            gestureMessage = null
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    picture?.requestFocus()
                }
            },
    ) {
        AndroidView(
            factory = { context ->
                MpvSurfaceView(context).apply { engine = viewModel.playerEngine }.also { picture = it }
            },
            update = { it.engine = viewModel.playerEngine },
            // The engine lives in the ViewModel: let go of the view, and with
            // it the Activity, when the player leaves.
            onRelease = { it.engine = null },
            modifier = Modifier.fillMaxSize(),
        )
        // Keep this AndroidView at the same composition position in PiP.
        // Replacing it discards the MediaCodec output Surface on every entry
        // and exit, causing black frames and unnecessary decoder recovery.
        if (!inPictureInPicture) {
            PlayerTouchLayer(
                viewModel = viewModel,
                state = state,
                duration = duration,
                enabled = state.gesturesEnabled && !controlsLocked,
                onToggleControls = {
                    if (controlsLocked) {
                        // Locked, a press on the picture can only be asking
                        // for the way out. It used to toggle the button, so a
                        // press that just missed the button took it away.
                        lockedButtonVisible = true
                        lockedButtonRequests += 1
                    } else {
                        controlsVisible = !controlsVisible
                    }
                },
                onShowControls = { controlsVisible = true },
                onMessage = { gestureMessage = it },
            )
            if (controlsVisible && !controlsLocked) {
                PlayerChrome(
                    viewModel = viewModel,
                    state = state,
                    position = position,
                    duration = duration,
                    onTracks = { trackSheetVisible = true },
                    onSettings = { settingsSheetVisible = true },
                    onChapters = { chapterSheetVisible = true },
                    onModels = { modelSheetVisible = true },
                    interactionSource = chromeInteractionSource,
                    onScrubbingChange = { scrubbing = it },
                    onFocusChange = { controlsFocused = it },
                    onLock = {
                        controlsLocked = true
                        hideControls()
                        lockedButtonVisible = true
                        gestureMessage = null
                    },
                )
            }
            if (controlsLocked && lockedButtonVisible) {
                LockButton(
                    description = "Unlock player controls",
                    reach = PaddingValues(16.dp),
                    interactionSource = unlockInteractionSource,
                    onClick = {
                        controlsLocked = false
                        lockedButtonVisible = false
                        controlsVisible = true
                    },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .windowInsetsPadding(playerControlInsets()),
                    plate = true,
                )
            }
            gestureMessage?.let { message ->
                Surface(
                    modifier = Modifier.align(Alignment.Center),
                    color = Color(0xcc111111),
                    shape = MaterialTheme.shapes.large,
                ) {
                    Text(message, Modifier.padding(horizontal = 28.dp, vertical = 18.dp), color = Color.White)
                }
            }
            state.performanceWarning?.let { warning ->
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = if (controlsVisible && !controlsLocked) 92.dp else 24.dp),
                    color = Color(0xdd3a2f12),
                    shape = MaterialTheme.shapes.large,
                ) {
                    Row(
                        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            warning,
                            color = Color(0xffffdf9e),
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TextButton(onClick = viewModel::dismissPerformanceWarning) {
                            Text("Dismiss", color = Color.White)
                        }
                    }
                }
            }
            // One waiting affordance for the whole player, in priority order:
            // recovery, then failure, then the pre-endpoint prepare, then seeks,
            // then mid-play rebuffers. It sits outside the controls layer so a
            // stall stays visible with the chrome hidden.
            val buffering = !state.paused && (
                state.mpvMetrics.pausedForCache ||
                    state.playerState == MpvPlaybackState.LOADING ||
                    state.playerState == MpvPlaybackState.LOADED
                )
            when {
                state.reconnecting != null -> ReconnectOverlay(
                    status = state.reconnecting,
                    canFallback = state.localPlayback && !state.directLocalFallback,
                    onFallback = viewModel::playLocalFallback,
                )
                state.error != null -> PlayerError(
                    message = state.error,
                    onBack = viewModel::closePlayback,
                    // A download has no connection to make again.
                    onRetry = if (state.playingDownload == null) viewModel::retry else null,
                    canFallback = state.localPlayback && !state.directLocalFallback,
                    onFallback = viewModel::playLocalFallback,
                )
                state.endpoint == null && !state.directLocalFallback -> LoadingOverlay(
                    label = if (state.playingDownload != null) "Opening…" else "Preparing ${state.qualityTier}…",
                    // session_progress keepalive text, e.g. a first-use TensorRT
                    // engine build that runs for minutes.
                    detail = seekProgressDetail(state) ?: state.openingProgress,
                    appearAfterMillis = 0,
                )
                state.seeking -> LoadingOverlay("Seeking…", detail = seekProgressDetail(state))
                buffering -> LoadingOverlay(
                    "Buffering…",
                    detail = if (state.resumingConnection) "Reconnecting to the server" else null,
                )
                // The control connection is being resumed (PROTOCOL.md §1.2)
                // while playback goes on from the buffer: said quietly, in a
                // corner, and never as an error.
                state.resumingConnection -> Box(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(playerControlInsets())
                        .padding(16.dp),
                    contentAlignment = Alignment.TopStart,
                ) {
                    Text(
                        "Reconnecting to the server…",
                        Modifier
                            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }

    if (trackSheetVisible && !inPictureInPicture) {
        TrackSheet(viewModel, state) { trackSheetVisible = false }
    }
    if (settingsSheetVisible && !inPictureInPicture) {
        PlaybackSettingsSheet(viewModel, state) { settingsSheetVisible = false }
    }
    if (chapterSheetVisible && !inPictureInPicture) {
        ChapterSheet(viewModel, state) { chapterSheetVisible = false }
    }
    if (modelSheetVisible && !inPictureInPicture) {
        ModelSheet(viewModel, state) { modelSheetVisible = false }
    }
}

/**
 * The control a player drag has claimed. One drag drives one control from the
 * moment it is claimed until the finger lifts; the others stay masked.
 */
private enum class PlayerDrag { UNDECIDED, SEEK, BRIGHTNESS, VOLUME }

/** Travel a drag must cover before it claims a control. */
private const val GESTURE_LATCH_DP = 24

@Composable
private fun PlayerTouchLayer(
    viewModel: RelayViewModel,
    state: RelayUiState,
    duration: Double,
    enabled: Boolean,
    onToggleControls: () -> Unit,
    onShowControls: () -> Unit,
    onMessage: (String?) -> Unit,
) {
    val context = LocalContext.current
    val activity = context.findActivity()
    val audio = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val currentPosition by rememberUpdatedState(state.userPositionSeconds())
    var size by remember { mutableStateOf(IntSize.Zero) }
    var totalDrag by remember { mutableStateOf(Offset.Zero) }
    var dragStart by remember { mutableStateOf(Offset.Zero) }
    var startPosition by remember { mutableDoubleStateOf(0.0) }
    var startBrightness by remember { mutableFloatStateOf(0.5f) }
    var startVolume by remember { mutableIntStateOf(0) }
    // The control this drag has claimed, and the travel already spent
    // claiming it. A drag owns one control until the finger lifts: a swipe
    // that started vertical must not seek because it drifted sideways on the
    // way up, and vice versa.
    var dragMode by remember { mutableStateOf(PlayerDrag.UNDECIDED) }
    var latchOffset by remember { mutableStateOf(Offset.Zero) }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(Unit) { detectTapGestures(onTap = { onToggleControls() }) }
            .then(
                if (!enabled) Modifier else Modifier.pointerInput(duration, size) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            onShowControls()
                            dragStart = offset
                            totalDrag = Offset.Zero
                            startPosition = currentPosition
                            startBrightness = activity?.window?.attributes?.screenBrightness
                                ?.takeIf { it >= 0f } ?: 0.5f
                            startVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                            dragMode = PlayerDrag.UNDECIDED
                            latchOffset = Offset.Zero
                        },
                        onDrag = { change, amount ->
                            change.consume()
                            totalDrag += amount
                            if (dragMode == PlayerDrag.UNDECIDED) {
                                // Ignore the first few millimetres: the axis of
                                // a fresh touch is noisy, and claiming on it is
                                // what produced the accidental seeks.
                                val latch = GESTURE_LATCH_DP.dp.toPx()
                                if (abs(totalDrag.x) >= latch || abs(totalDrag.y) >= latch) {
                                    dragMode = when {
                                        abs(totalDrag.x) > abs(totalDrag.y) -> PlayerDrag.SEEK
                                        dragStart.x < size.width / 2f -> PlayerDrag.BRIGHTNESS
                                        else -> PlayerDrag.VOLUME
                                    }
                                    // Measure from where the claim was made, so
                                    // the control does not jump by the latch
                                    // distance the moment it takes over.
                                    latchOffset = totalDrag
                                }
                            }
                            val travel = totalDrag - latchOffset
                            when (dragMode) {
                                PlayerDrag.UNDECIDED -> Unit
                                PlayerDrag.SEEK -> {
                                    val seconds = (startPosition + travel.x / size.width.coerceAtLeast(1) * 600.0)
                                        .coerceIn(0.0, duration.coerceAtLeast(0.0))
                                    viewModel.previewSeek(seconds)
                                    onMessage("${formatTime(seconds)}  (${formatDelta(seconds - startPosition)})")
                                }
                                PlayerDrag.BRIGHTNESS -> if (size.height > 0) {
                                    val next = (startBrightness - travel.y / size.height).coerceIn(0.02f, 1f)
                                    activity?.window?.let { window ->
                                        val attributes = window.attributes
                                        attributes.screenBrightness = next
                                        window.attributes = attributes
                                    }
                                    onMessage("Brightness  ${(next * 100).roundToInt()}%")
                                }
                                PlayerDrag.VOLUME -> if (size.height > 0) {
                                    val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                    val next = (startVolume - travel.y / size.height * maximum)
                                        .roundToInt().coerceIn(0, maximum)
                                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                    onMessage("Volume  ${(next * 100f / maximum).roundToInt()}%")
                                }
                            }
                        },
                        onDragEnd = {
                            if (dragMode == PlayerDrag.SEEK) viewModel.commitSeek()
                            dragMode = PlayerDrag.UNDECIDED
                        },
                        onDragCancel = {
                            viewModel.cancelSeekPreview()
                            dragMode = PlayerDrag.UNDECIDED
                        },
                    )
                },
            ),
    )
}

/**
 * Insets for the player's controls.
 *
 * The picture runs full size under a display cutout, and so does the top
 * bar: its title and buttons sit at the two ends, and padding the whole bar
 * down by the cutout's height left it hanging below a strip of bare picture.
 * So a cutout in the top edge is not avoided. Neither the picture nor the
 * size negotiated with the server is ever reduced for one. A cutout in the
 * bottom edge still is avoided, since the transport controls are centred
 * where it would sit, and so are the sides.
 */
@Composable
private fun playerControlInsets(): WindowInsets =
    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
        .union(WindowInsets.systemBars.only(WindowInsetsSides.Top))

@Composable
private fun PlayerChrome(
    viewModel: RelayViewModel,
    state: RelayUiState,
    position: Double,
    duration: Double,
    onTracks: () -> Unit,
    onSettings: () -> Unit,
    onChapters: () -> Unit,
    onModels: () -> Unit,
    interactionSource: MutableInteractionSource,
    onScrubbingChange: (Boolean) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    onLock: () -> Unit,
) {
    val chapters = state.chapters
    val currentChapter = chapters.lastOrNull { it.startSeconds <= position }
    val compactActions = windowWidthDp() < 900
    val barSide = if (compactActions) 8.dp else 24.dp
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(playerControlInsets())
            .onFocusChanged { onFocusChange(it.hasFocus) },
    ) {
        // The lock at the end brings the bar's end and vertical padding with
        // it, as part of its touch target (LockButton).
        Row(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color(0xdd000000), Color.Transparent)))
                .absorbMissedPresses()
                .padding(start = barSide),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = viewModel::closePlayback,
                interactionSource = rememberPressReporting(interactionSource),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to library",
                    tint = Color.White,
                )
            }
            Column(Modifier.weight(1f).padding(horizontal = if (compactActions) 8.dp else 18.dp)) {
                Text(
                    state.playingPath?.substringAfterLast('/').orEmpty(),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    state.playerDescription(),
                    color = Color.LightGray,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (chapters.isNotEmpty()) {
                PlayerAction(Icons.AutoMirrored.Outlined.Toc, "Chapters", compactActions, interactionSource, onChapters)
            }
            PlayerAction(Icons.Outlined.Subtitles, "Audio & subtitles", compactActions, interactionSource, onTracks)
            // The model list has its own sheet: a server can offer dozens, far
            // more than the playback sheet can show without swallowing the rest.
            if (!state.directLocalFallback && state.capabilities?.models.orEmpty().isNotEmpty()) {
                PlayerAction(Icons.Outlined.AutoAwesome, "Model", compactActions, interactionSource, onModels)
            }
            PlayerAction(Icons.Outlined.Tune, "Playback settings", compactActions, interactionSource, onSettings)
            LockButton(
                description = "Lock player controls",
                reach = PaddingValues(end = barSide, top = 12.dp, bottom = 12.dp),
                interactionSource = rememberPressReporting(interactionSource),
                onClick = onLock,
            )
        }
        Spacer(Modifier.weight(1f))
        Column(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xee000000))))
                .absorbMissedPresses()
                .padding(horizontal = if (compactActions) 16.dp else 36.dp, vertical = 12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(position), color = Color.White, style = MaterialTheme.typography.labelLarge)
                PlayerSeekBar(
                    position = position,
                    duration = duration,
                    chapters = chapters,
                    enabled = duration > 0,
                    onScrub = { viewModel.previewSeek(it) },
                    onScrubFinished = viewModel::commitSeek,
                    onScrubCancelled = viewModel::cancelSeekPreview,
                    onScrubbingChange = onScrubbingChange,
                    modifier = Modifier.weight(1f).padding(horizontal = 16.dp),
                )
                Text(formatTime(duration), color = Color.White, style = MaterialTheme.typography.labelLarge)
            }
            Spacer(Modifier.height(4.dp))
            // A Box keeps the transport cluster truly centered: with weight
            // spacers, uneven side content pushed it off-center.
            Box(Modifier.fillMaxWidth()) {
                currentChapter?.let { chapter ->
                    Row(
                        Modifier.align(Alignment.CenterStart).fillMaxWidth(0.26f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.Toc,
                            contentDescription = null,
                            tint = Color.LightGray,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            chapter.title ?: "Chapter ${chapters.indexOf(chapter) + 1}",
                            color = Color.LightGray,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // Always present. Without chapters — and at the first and
                    // last one — they restart and finish the file.
                    PlayerRoundButton(
                        Icons.Filled.SkipPrevious,
                        if (chapters.isEmpty()) "Restart" else "Previous chapter",
                        interactionSource,
                    ) {
                        viewModel.chapterStep(-1)
                    }
                    PlayerRoundButton(
                        Icons.Filled.FastRewind,
                        "Back ${formatSkipDuration(state.skipSeconds)}",
                        interactionSource,
                    ) {
                        viewModel.skip(-1)
                    }
                    FilledIconButton(
                        onClick = viewModel::togglePaused,
                        enabled = state.error == null,
                        interactionSource = rememberPressReporting(interactionSource),
                        modifier = Modifier.size(64.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = Color.White,
                            contentColor = Color.Black,
                            disabledContainerColor = Color.White.copy(alpha = 0.7f),
                            disabledContentColor = Color.Black,
                        ),
                    ) {
                        // Pause remains an intent change during a seek; the
                        // new epoch applies it when its load hold is released.
                        Icon(
                            if (state.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                            contentDescription = if (state.paused) "Play" else "Pause",
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    PlayerRoundButton(
                        Icons.Filled.FastForward,
                        "Forward ${formatSkipDuration(state.skipSeconds)}",
                        interactionSource,
                    ) {
                        viewModel.skip(1)
                    }
                    PlayerRoundButton(
                        Icons.Filled.SkipNext,
                        if (chapters.isEmpty()) "Finish" else "Next chapter",
                        interactionSource,
                    ) {
                        viewModel.chapterStep(1)
                    }
                }
            }
            if (state.diagnosticsVisible) {
                Text(
                    diagnosticsLine(state),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    color = Color.White.copy(alpha = 0.55f),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * A control's own interaction source that also reports into [shared].
 *
 * The auto-hide timer has to know while any player control is pressed, and
 * the controls used to share one source for that. But a source also drives
 * the pressed look of everything it is given to, so touching one button lit
 * all of them. Each control now shows only its own press and forwards it.
 */
@Composable
private fun rememberPressReporting(shared: MutableInteractionSource): MutableInteractionSource {
    val own = remember { MutableInteractionSource() }
    LaunchedEffect(own, shared) {
        own.interactions.collect { shared.emit(it) }
    }
    return own
}

@Composable
private fun PlayerAction(
    icon: ImageVector,
    label: String,
    compact: Boolean,
    pressReports: MutableInteractionSource,
    onClick: () -> Unit,
) {
    val interactionSource = rememberPressReporting(pressReports)
    if (compact) {
        IconButton(onClick = onClick, interactionSource = interactionSource) {
            Icon(icon, contentDescription = label, tint = Color.White)
        }
    } else {
        TextButton(onClick = onClick, interactionSource = interactionSource) {
            Icon(icon, contentDescription = null, tint = Color.White)
            Spacer(Modifier.width(8.dp))
            Text(label, color = Color.White)
        }
    }
}

@Composable
private fun PlayerRoundButton(
    icon: ImageVector,
    description: String,
    pressReports: MutableInteractionSource,
    onClick: () -> Unit,
) {
    FilledTonalIconButton(
        onClick = onClick,
        interactionSource = rememberPressReporting(pressReports),
        modifier = Modifier.size(48.dp),
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = Color.White.copy(alpha = 0.14f),
            contentColor = Color.White,
        ),
    ) {
        Icon(icon, contentDescription = description)
    }
}

/**
 * Intent-first scrub bar: a rounded track with an accent-gradient elapsed
 * segment, chapter dots, and a grow-on-touch thumb with a time bubble. All
 * values render from the caller's `position`, which already prefers the
 * user's scrub/seek target over raw player state.
 */
@Composable
private fun PlayerSeekBar(
    position: Double,
    duration: Double,
    chapters: List<ChapterInfo>,
    enabled: Boolean,
    onScrub: (Double) -> Unit,
    onScrubFinished: () -> Unit,
    onScrubCancelled: () -> Unit,
    onScrubbingChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragging by remember { mutableStateOf(false) }
    val scrubbingChanged by rememberUpdatedState(onScrubbingChange)
    // A bar removed mid-drag (Picture-in-Picture) gets no end or cancel
    // callback; without this the controls would never hide again.
    DisposableEffect(Unit) {
        onDispose { if (dragging) scrubbingChanged(false) }
    }
    var scrubStart by remember { mutableDoubleStateOf(0.0) }
    var barWidthPx by remember { mutableIntStateOf(0) }
    var bubbleWidthPx by remember { mutableIntStateOf(0) }
    val latestPosition by rememberUpdatedState(position)
    val accent = MaterialTheme.colorScheme.primary
    val accentBright = lerp(accent, Color.White, 0.4f)
    val trackHeight by animateDpAsState(if (dragging) 6.dp else 4.dp, label = "seekTrackHeight")
    val thumbRadius by animateDpAsState(if (dragging) 9.dp else 6.dp, label = "seekThumbRadius")
    val fraction = if (duration > 0) (position / duration).toFloat().coerceIn(0f, 1f) else 0f

    fun secondsAt(x: Float): Double {
        if (duration <= 0 || barWidthPx <= 0) return 0.0
        return (x / barWidthPx).coerceIn(0f, 1f) * duration
    }

    Box(
        modifier
            .height(48.dp)
            .semantics {
                contentDescription = "Playback position"
                stateDescription = "${formatTime(position)} of ${formatTime(duration)}"
                progressBarRangeInfo = ProgressBarRangeInfo(
                    position.toFloat().coerceIn(0f, duration.toFloat().coerceAtLeast(0f)),
                    0f..duration.toFloat().coerceAtLeast(0f),
                )
                if (enabled) {
                    setProgress { target ->
                        onScrub(target.toDouble().coerceIn(0.0, duration))
                        onScrubFinished()
                        true
                    }
                } else disabled()
            }
            .onSizeChanged { barWidthPx = it.width }
            .pointerInput(enabled, duration) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    onScrub(secondsAt(offset.x))
                    onScrubFinished()
                }
            }
            .pointerInput(enabled, duration) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        scrubStart = latestPosition
                        dragging = true
                        scrubbingChanged(true)
                        onScrub(secondsAt(offset.x))
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        onScrub(secondsAt(change.position.x))
                    },
                    onDragEnd = {
                        dragging = false
                        scrubbingChanged(false)
                        onScrubFinished()
                    },
                    onDragCancel = {
                        dragging = false
                        scrubbingChanged(false)
                        onScrubCancelled()
                    },
                )
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cy = size.height / 2f
            val stroke = trackHeight.toPx()
            val thumbX = fraction * size.width
            drawLine(
                color = Color.White.copy(alpha = 0.22f),
                start = Offset(0f, cy),
                end = Offset(size.width, cy),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            if (thumbX > 0f) {
                drawLine(
                    brush = Brush.horizontalGradient(listOf(accent, accentBright)),
                    start = Offset(0f, cy),
                    end = Offset(thumbX, cy),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
            if (duration > 0) {
                chapters.forEach { chapter ->
                    val chapterFraction = (chapter.startSeconds / duration).toFloat()
                    if (chapterFraction <= 0f || chapterFraction >= 1f) return@forEach
                    val x = chapterFraction * size.width
                    drawCircle(
                        color = if (x <= thumbX) Color.Black.copy(alpha = 0.45f)
                        else Color.White.copy(alpha = 0.85f),
                        radius = 1.6.dp.toPx(),
                        center = Offset(x, cy),
                    )
                }
            }
            val radius = thumbRadius.toPx()
            if (dragging) {
                drawCircle(Color.White.copy(alpha = 0.25f), radius * 2f, Offset(thumbX, cy))
            }
            drawCircle(Color.White, radius, Offset(thumbX, cy))
        }
        if (dragging) {
            val bubbleX = (fraction * barWidthPx - bubbleWidthPx / 2f)
                .coerceIn(0f, (barWidthPx - bubbleWidthPx).coerceAtLeast(0).toFloat())
                .roundToInt()
            Surface(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset { IntOffset(bubbleX, -36.dp.roundToPx()) }
                    .onSizeChanged { bubbleWidthPx = it.width },
                color = Color(0xee1c1e22),
                shape = MaterialTheme.shapes.small,
            ) {
                Text(
                    "${formatTime(position)}  (${formatDelta(position - scrubStart)})",
                    Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/**
 * Keeps a press on a control bar's own background from reaching the picture
 * underneath, where it counts as a tap on the picture and hides the controls.
 *
 * That is what a press just off a button used to do. An icon button is hit
 * directly only inside its 40dp circle; the 48dp minimum target around it
 * loses to anything else that is hit directly, and the full-screen gesture
 * layer under the controls always was. So a near miss took the whole bar
 * away and the button then needed two more presses, one to bring the bar
 * back. With the bar taking the press, the button's minimum target applies,
 * and a press that misses even that does nothing.
 */
private fun Modifier.absorbMissedPresses(): Modifier = pointerInput(Unit) {}

/**
 * The lock, in either state, with a touch target larger than what it draws:
 * [reach] is added around the 48dp button and belongs to the target, which
 * therefore runs out to the corner of the screen the button sits in. A corner
 * is the easiest place on a tablet to reach and the hardest to press exactly.
 * [plate] draws the dark backing the button needs when it is alone on the
 * picture.
 */
@Composable
private fun LockButton(
    description: String,
    reach: PaddingValues,
    interactionSource: MutableInteractionSource,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    plate: Boolean = false,
) {
    Box(
        modifier
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(reach),
    ) {
        // The ripple belongs to the button that is drawn, not to its reach.
        // Unbounded ripples start from the centre, wherever the press landed.
        Box(
            Modifier
                .size(48.dp)
                .then(
                    if (plate) {
                        Modifier.clip(MaterialTheme.shapes.large).background(Color(0xcc111111))
                    } else {
                        Modifier
                    },
                )
                .indication(interactionSource, ripple(bounded = false, radius = if (plate) 34.dp else 20.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Lock, contentDescription = description, tint = Color.White)
        }
    }
}

/**
 * A bottom sheet over the player. A sheet is a window of its own, and the
 * system bars follow whichever window has focus, so a plain one brought the
 * status and navigation bars back over the picture for as long as it was
 * open. This one asks for them hidden in its own window too.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerSheet(
    onDismiss: () -> Unit,
    sheetState: SheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden),
    content: @Composable ColumnScope.() -> Unit,
) {
    var sheetHeight by remember { mutableIntStateOf(0) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.onSizeChanged { sheetHeight = it.height },
        sheetState = sheetState,
    ) {
        // Half open and fully open are the same place for a sheet no taller
        // than half the window. A sheet that is fully open there, after a
        // resize, would answer Back by going half open first, which looks like
        // a press that did nothing.
        val halfWindow = LocalWindowInfo.current.containerSize.height / 2
        LaunchedEffect(sheetState.currentValue, sheetHeight, halfWindow) {
            if (sheetState.currentValue == SheetValue.Expanded && sheetState.targetValue == SheetValue.Expanded &&
                sheetState.hasPartiallyExpandedState && sheetHeight in 1..halfWindow
            ) {
                sheetState.partialExpand()
            }
        }
        val view = LocalView.current
        DisposableEffect(view) {
            view.dialogWindow()?.let { window ->
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose { }
        }
        content()
    }
}

/** The window of the dialog this view is in, when it is in one. */
private fun View.dialogWindow(): Window? {
    var current: Any? = this
    while (current != null) {
        if (current is DialogWindowProvider) return current.window
        current = (current as? View)?.parent
    }
    return null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TrackSheet(viewModel: RelayViewModel, state: RelayUiState, onDismiss: () -> Unit) {
    PlayerSheet(onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp)
                .navigationBarsPadding(),
        ) {
            Text("Audio & subtitles", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(16.dp))
            Text("Audio", style = MaterialTheme.typography.titleMedium)
            state.tracks.filter { it.type == MpvTrack.Type.AUDIO }.forEach { track ->
                RadioSetting(track.label, track.selected) { viewModel.selectAudioTrack(track.id) }
            }
            DelayControl("Audio delay", state.mpvMetrics.audioDelaySeconds) { viewModel.adjustAudioDelay(it) }
            HorizontalDivider(Modifier.padding(vertical = 14.dp))
            Text("Subtitles", style = MaterialTheme.typography.titleMedium)
            RadioSetting("Off", state.tracks.none { it.type == MpvTrack.Type.SUBTITLE && it.selected }) {
                viewModel.selectSubtitleTrack(null)
            }
            state.tracks.filter { it.type == MpvTrack.Type.SUBTITLE }.forEach { track ->
                RadioSetting(track.label, track.selected) { viewModel.selectSubtitleTrack(track.id) }
            }
            DelayControl("Subtitle delay", state.mpvMetrics.subtitleDelaySeconds) { viewModel.adjustSubtitleDelay(it) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChapterSheet(viewModel: RelayViewModel, state: RelayUiState, onDismiss: () -> Unit) {
    val chapters = state.chapters
    val position = state.seekPreviewSeconds ?: state.userPositionSeconds()
    val currentIndex = chapters.indexOfLast { it.startSeconds <= position }
    PlayerSheet(onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp)
                .navigationBarsPadding(),
        ) {
            Text("Chapters", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(16.dp))
            chapters.forEachIndexed { index, chapter ->
                val selected = index == currentIndex
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            viewModel.seekTo(chapter.startSeconds)
                            onDismiss()
                        }
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${index + 1}.",
                        Modifier.width(36.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        chapter.title ?: "Chapter ${index + 1}",
                        Modifier.weight(1f),
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        formatTime(chapter.startSeconds),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/**
 * The upscaling models the server offers, on their own sheet. A server can
 * publish a long list, so this scrolls the whole sheet rather than a capped
 * box inside a bigger one, and the selected entry is scrolled to on open.
 *
 * The sheet skips the partially-expanded state: half height fits six of twenty
 * models, and it also measures the list too short for the opening scroll to
 * reach the selection.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelSheet(viewModel: RelayViewModel, state: RelayUiState, onDismiss: () -> Unit) {
    val models = state.capabilities?.models.orEmpty()
    val listState = rememberLazyListState()
    // Once, on open: re-running it on every selection would yank the list back
    // to the top of the row the user just tapped.
    LaunchedEffect(Unit) {
        val index = models.indexOfFirst { it.name == state.selectedModel }
        if (index > 0) listState.scrollToItem(index)
    }
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    PlayerSheet(onDismiss, sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp)
                .navigationBarsPadding(),
        ) {
            Text("Model", style = MaterialTheme.typography.headlineSmall)
            Text(
                if (state.directLocalFallback) "The model applies to the next relay video."
                else "Changing the model restarts this video at the current position.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            LazyColumn(state = listState) {
                items(models, key = { it.name }) { model ->
                    RadioSetting(
                        label = model.name,
                        selected = state.selectedModel == model.name,
                        supporting = model.supportingLabel(),
                    ) {
                        viewModel.setModel(model.name)
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun DelayControl(label: String, value: Double, adjust: (Double) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        OutlinedButton(onClick = { adjust(-0.1) }) { Text("−") }
        Text("${format(value)} s", Modifier.padding(horizontal = 14.dp))
        OutlinedButton(onClick = { adjust(0.1) }) { Text("+") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaybackSettingsSheet(viewModel: RelayViewModel, state: RelayUiState, onDismiss: () -> Unit) {
    PlayerSheet(onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp)
                .navigationBarsPadding(),
        ) {
            Text("Playback settings", style = MaterialTheme.typography.headlineSmall)
            Text(
                when {
                    state.playingDownload != null ->
                        "This video was upscaled when it was downloaded. These preferences are the player's."
                    state.directLocalFallback -> "Player preferences apply to the original video."
                    else -> "Quality, framing, and filter changes restart this video at the current position."
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            if (!state.directLocalFallback) {
                Text("Quality", style = MaterialTheme.typography.titleMedium)
                state.capabilities?.qualityOptions.orEmpty()
                    .filter { it.androidSupported && it.id in RelaySessionController.ANDROID_HEVC_TIERS }
                    .forEach { option ->
                        RadioSetting(option.label, state.qualityTier == option.id) {
                            viewModel.setQualityTier(option.id)
                        }
                    }
                TenBitVideoToggle(viewModel, state)
                HdrOutputToggle(viewModel, state)
                CacheSizeSetting(viewModel, state, MaterialTheme.typography.titleMedium)
                Text("Framing", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RelaySessionController.FIT_MODES.forEach { mode ->
                        FilterChip(
                            selected = state.fitMode == mode,
                            onClick = { viewModel.setFitMode(mode) },
                            label = { Text(mode.replaceFirstChar(Char::uppercase)) },
                        )
                    }
                }
                Text("Downscale filter", style = MaterialTheme.typography.titleMedium)
                RadioSetting("Server default", state.resizeAlgorithm.isEmpty()) {
                    viewModel.setResizeAlgorithm("")
                }
                state.capabilities?.resizeAlgorithms.orEmpty().forEach { algorithm ->
                    RadioSetting(algorithm, state.resizeAlgorithm == algorithm) {
                        viewModel.setResizeAlgorithm(algorithm)
                    }
                }
            }
            if (state.playingDownload?.color?.isHdr == true) HdrOutputToggle(viewModel, state)
            SettingToggle("GPU deband", state.debandEnabled, viewModel::setDebandEnabled)
            SettingToggle("Touch gestures", state.gesturesEnabled, viewModel::setGesturesEnabled)
            SettingToggle("Diagnostic overlay", state.diagnosticsVisible, viewModel::setDiagnosticsVisible)
            VideoSyncPreferenceControls(viewModel, state)
            Spacer(Modifier.height(24.dp))
        }
    }
}

/**
 * The app's single loading affordance: a black semi-transparent scrim with a
 * spinner, a label, and optional detail line and actions. Everything that used
 * to grow its own spinner — the connect and play buttons, the library page
 * footer, the player's buffering puck and "Preparing" column, the seek button,
 * the reconnect card — renders through this, so waiting always looks the same.
 *
 * [appearAfterMillis] keeps short waits invisible: a directory that opens in
 * 80 ms or a rebuffer that clears immediately must not flash a full-screen
 * dim. Pass 0 where there is nothing else on screen to look at.
 */
@Composable
private fun LoadingOverlay(
    label: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    appearAfterMillis: Long = 250,
    actions: (@Composable FlowRowScope.() -> Unit)? = null,
) {
    var visible by remember { mutableStateOf(appearAfterMillis <= 0) }
    LaunchedEffect(Unit) {
        if (!visible) {
            delay(appearAfterMillis)
            visible = true
        }
    }
    if (!visible) return
    Box(
        modifier.fillMaxSize().background(Color(0x88000000))
            .windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        // The card wraps its content up to a cap: "Buffering…" gets a compact
        // card, while a reconnect paragraph wraps at a readable measure rather
        // than stretching across the display.
        Card {
            Column(
                Modifier
                    .widthIn(max = if (isCompactWidth()) 320.dp else 520.dp)
                    .verticalScroll(rememberScrollState()).padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator()
                Spacer(Modifier.height(16.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                detail?.let { text ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                actions?.let { content ->
                    Spacer(Modifier.height(24.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
                }
            }
        }
    }
}

@Composable
private fun ReconnectOverlay(
    status: ReconnectStatus,
    canFallback: Boolean,
    onFallback: () -> Unit,
) {
    // Work in progress, shown like any other wait in the player: no attempt
    // counter and nothing to cancel — Back leaves, as it does everywhere else.
    LoadingOverlay(
        label = status.reason,
        appearAfterMillis = 0,
        actions = if (canFallback) {
            { OutlinedButton(onClick = onFallback) { Text("Play original") } }
        } else {
            null
        },
    )
}

@Composable
private fun PlayerError(
    message: String,
    onBack: () -> Unit,
    onRetry: (() -> Unit)?,
    canFallback: Boolean,
    onFallback: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().background(Color(0xaa000000))
            .windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Card(Modifier.widthIn(max = 600.dp).fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Playback failed", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(12.dp))
                Text(message, textAlign = TextAlign.Center)
                Spacer(Modifier.height(24.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onBack) { Text(if (onRetry == null) "Back" else "Back to library") }
                    if (canFallback) {
                        OutlinedButton(onClick = onFallback) { Text("Play original") }
                    }
                    onRetry?.let { Button(onClick = it) { Text("Reconnect") } }
                }
            }
        }
    }
}

private fun seekProgressDetail(state: RelayUiState): String? {
    val progress = state.seekProgress ?: return null
    return when (progress.stage) {
        "subtitle_index" -> "Preparing subtitles for this part of the video. " +
            (progress.subtitleIndexedSeconds?.let { "Source scanned through ${formatTime(it)}. " } ?: "") +
            "The first seek here can take longer."
        "video_decode" -> "Finding the requested video frame…"
        else -> "The server is preparing the requested position…"
    }
}

/** Compact one-line diagnostics summary shown under the player controls. */
private fun diagnosticsLine(state: RelayUiState): String {
    val mpv = state.mpvMetrics
    val transport = state.transportStats
    return "${state.sessionState}/${state.playerState}" +
        " · hwdec ${mpv.hardwareDecoder.ifEmpty { "pending" }}" +
        " · ${mpv.codedWidth}×${mpv.codedHeight}" +
        (state.relaySession?.let { " · ${it.pictureDiagnostics()}" } ?: "") +
        (mpv.videoHwPixelFormat.ifEmpty { mpv.videoPixelFormat }.takeIf { it.isNotEmpty() }
            ?.let { format -> " · " + listOf(format, mpv.videoGamma).filter(String::isNotEmpty).joinToString(" ") }
            ?: "") +
        " · rx ${format(transport.averageMegabitsPerSecond)} Mbps" +
        " · cache ${mpv.cacheDurationMillis} ms" +
        " · drops ${mpv.outputDroppedFrames}/${mpv.decoderDroppedFrames}" +
        " · av ${format(mpv.avSyncSeconds * 1000)} ms"
}

private fun format(value: Double): String = String.format(Locale.US, "%.1f", value)

private fun formatTime(seconds: Double): String {
    val total = seconds.coerceAtLeast(0.0).toLong()
    val hours = total / 3600
    val minutes = total % 3600 / 60
    val remaining = total % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, remaining)
    else "%d:%02d".format(minutes, remaining)
}

/** Signed offset from a starting position, e.g. "+1:40" or "-3:20". */
private fun formatDelta(seconds: Double): String {
    val sign = if (seconds < 0) "-" else "+"
    return "$sign${formatTime(abs(seconds))}"
}
