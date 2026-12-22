package com.cascadiacollections.bauhaus

import android.Manifest
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.cascadiacollections.bauhaus.data.safeWebUrl
import com.cascadiacollections.bauhaus.tile.WallpaperTileService
import com.cascadiacollections.bauhaus.ui.BauhausViewModel
import com.cascadiacollections.bauhaus.ui.ConnectivityRegain
import com.cascadiacollections.bauhaus.ui.SettingsScreen
import com.cascadiacollections.bauhaus.ui.SettingsScreenTestTags
import com.cascadiacollections.bauhaus.ui.theme.BauhausTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Single-activity host for the bauhaus wallpaper app.
 *
 * Uses edge-to-edge rendering and Material 3 dynamic color. The entire UI is
 * a single [SettingsScreen] composable driven by [BauhausViewModel].
 *
 * Architecture is intentionally simple — no navigation graph, no fragments —
 * because this is a single-purpose utility app with one screen.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: BauhausViewModel by viewModels { BauhausViewModel.Factory }

    /**
     * The launcher-shortcut action this activity was (re)started with, or `null`.
     *
     * Held as Compose state rather than read straight off `intent`, because
     * [onNewIntent] can deliver a second shortcut tap while the activity is
     * already composed.
     */
    private var pendingShortcutAction by mutableStateOf<String?>(null)

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Denied is fine — updates just happen without a progress notification. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        observeRetryMoments()
        pendingShortcutAction = launchShortcutAction(intent, savedInstanceState)
        setContent {
            BauhausTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                val scope = rememberCoroutineScope()
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                var showArchivePicker by rememberSaveable { mutableStateOf(false) }

                CollectViewModelEvents(snackbarHostState)
                HandleLauncherShortcut(
                    action = pendingShortcutAction,
                    snackbarHostState = snackbarHostState,
                    onShowArchivePicker = { showArchivePicker = true },
                    onConsume = { pendingShortcutAction = null }
                )

                Scaffold(
                    topBar = {
                        BauhausTopBar(
                            isSavingImage = uiState.isSavingImage,
                            onShareClick = viewModel::shareCurrentArtwork,
                            onSaveClick = viewModel::saveImageToGallery
                        )
                    },
                    snackbarHost = { SnackbarHost(snackbarHostState) }
                ) { innerPadding ->
                    SettingsScreen(
                        uiState = uiState,
                        onWallpaperTargetChange = viewModel::setWallpaperTarget,
                        onSchedulingToggle = viewModel::setSchedulingEnabled,
                        onSetWallpaperNow = viewModel::setWallpaperNow,
                        onSaveImage = viewModel::saveImageToGallery,
                        onArchivePageSelected = viewModel::onArchivePageSelected,
                        onRefresh = viewModel::refresh,
                        modifier = Modifier.padding(innerPadding),
                        onJumpToDate = viewModel::jumpToDate,
                        onFavoriteToggle = viewModel::toggleFavorite,
                        onFavoritesFilterToggle = viewModel::toggleFavoritesFilter,
                        onOpenUrl = { url -> openExternalUrl(url, snackbarHostState, scope) },
                        onAddQuickSettingsTile = {
                            // Asked for here rather than at cold start: this is
                            // the moment a background progress notification
                            // starts being useful, and it is the user's own
                            // action that makes it so. minSdk 35, so the runtime
                            // permission always exists.
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            requestAddQuickSettingsTile { messageRes ->
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        message = getString(messageRes),
                                        duration = SnackbarDuration.Short
                                    )
                                }
                            }
                        },
                        showDatePicker = showArchivePicker,
                        onDatePickerVisibilityChange = { showArchivePicker = it },
                        onDatePickerOpen = viewModel::loadArchiveStart
                    )
                }
            }
        }
    }

    /**
     * A failed load is retried when the user comes back to the app, and when the
     * connection comes back while they are looking at it.
     */
    private fun observeRetryMoments() {
        lifecycle.addObserver(viewModel.retryOnReturn)
        lifecycle.addObserver(
            ConnectivityRegain(
                getSystemService(ConnectivityManager::class.java),
                viewModel.retryOnReturn::onConnectionRegained
            )
        )
    }

    @Composable
    private fun CollectViewModelEvents(snackbarHostState: SnackbarHostState) {
        // repeatOnLifecycle, not a bare LaunchedEffect: composition outlives the
        // Activity being stopped, so a plain collect would consume events into a
        // SnackbarHost nobody can see, and would call startActivity from the
        // background — which the system blocks.
        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(lifecycleOwner) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.snackbarEvent.collect { (message, uri) ->
                        val result = snackbarHostState.showSnackbar(
                            message = message,
                            actionLabel = uri?.let { getString(R.string.action_open) },
                            duration = SnackbarDuration.Short
                        )
                        if (result == SnackbarResult.ActionPerformed && uri != null) {
                            openSavedImage(uri, snackbarHostState)
                        }
                    }
                }
                launch {
                    viewModel.shareArtworkEvent.collect { event ->
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, event.text)
                        }
                        val chooser = Intent.createChooser(intent, getString(R.string.share_artwork))
                        try {
                            startActivity(chooser)
                        } catch (_: ActivityNotFoundException) {
                            snackbarHostState.showSnackbar(
                                message = getString(R.string.error_share_unavailable),
                                duration = SnackbarDuration.Short
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * "Open" on the saved-image snackbar. A device with no image viewer (some
     * de-Googled ROMs ship none) threw [ActivityNotFoundException] here.
     */
    private suspend fun openSavedImage(uri: Uri, snackbarHostState: SnackbarHostState) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            snackbarHostState.showSnackbar(
                message = getString(R.string.error_open_image_unavailable),
                duration = SnackbarDuration.Short
            )
        }
    }

    @Composable
    private fun HandleLauncherShortcut(
        action: String?,
        snackbarHostState: SnackbarHostState,
        onShowArchivePicker: () -> Unit,
        onConsume: () -> Unit
    ) {
        val currentOnShowArchivePicker by rememberUpdatedState(onShowArchivePicker)
        val currentOnConsume by rememberUpdatedState(onConsume)
        // Launcher shortcuts. "Set today's" is deliberately routed through the
        // scheduler rather than a direct fetch, so it inherits the worker's
        // "already set today" skip and its unique-work collapse — a shortcut
        // tapped five times still costs one request at most.
        LaunchedEffect(action) {
            when (action) {
                ACTION_SET_TODAY -> {
                    (application as AppContainerProvider).container
                        .wallpaperScheduler.requestImmediateUpdate()
                    snackbarHostState.showSnackbar(
                        message = getString(R.string.shortcut_update_requested),
                        duration = SnackbarDuration.Short
                    )
                }

                ACTION_BROWSE_ARCHIVE -> currentOnShowArchivePicker()
            }
            if (action != null) currentOnConsume()
        }
    }

    private fun openExternalUrl(url: String, snackbarHostState: SnackbarHostState, scope: CoroutineScope) {
        // The metadata links are already filtered; this keeps any other caller
        // from handing a non-web URI to ACTION_VIEW.
        val webUrl = safeWebUrl(url).ifEmpty { return }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, webUrl.toUri()))
        } catch (_: ActivityNotFoundException) {
            scope.launch {
                snackbarHostState.showSnackbar(
                    message = getString(R.string.error_open_link_unavailable),
                    duration = SnackbarDuration.Short
                )
            }
        }
    }

    /** A shortcut tapped while the activity is already running arrives here. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingShortcutAction = intent.action
    }

    /**
     * Asks the system to offer the Quick Settings tile for placement (API 33+).
     *
     * There is no API to query whether a tile is already placed, so this is
     * always offered; the platform answers with `TILE_ALREADY_ADDED` in that
     * case and shows no dialog. A dismissed dialog is silent — the user
     * declining does not need a message about it.
     *
     * @param onResult Invoked with the string resource to surface, if any.
     */
    private fun requestAddQuickSettingsTile(onResult: (Int) -> Unit) {
        val statusBarManager = getSystemService(StatusBarManager::class.java)
        if (statusBarManager == null) {
            onResult(R.string.tile_not_added)
            return
        }
        val request = runCatching {
            statusBarManager.requestAddTileService(
                ComponentName(this, WallpaperTileService::class.java),
                getString(R.string.tile_label),
                Icon.createWithResource(this, R.drawable.ic_tile_bauhaus),
                mainExecutor
            ) { result ->
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                        onResult(R.string.tile_added)

                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                        onResult(R.string.tile_already_added)

                    // The user declining the dialog needs no confirmation of
                    // their own choice; only genuine errors are worth a message.
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit

                    else -> onResult(R.string.tile_not_added)
                }
            }
        }
        request.exceptionOrNull()?.let { e ->
            AppLogger.warn(
                TAG,
                AppLogger.Event("tile_add_request_failure"),
                "Could not request tile placement: ${e.message}"
            )
            onResult(R.string.tile_not_added)
        }
    }

    private companion object {
        const val TAG = "MainActivity"

        /** Launcher shortcut: set the newest artwork right now. */
        const val ACTION_SET_TODAY = "com.cascadiacollections.bauhaus.action.SET_TODAY"

        /** Launcher shortcut: open the archive date picker. */
        const val ACTION_BROWSE_ARCHIVE = "com.cascadiacollections.bauhaus.action.BROWSE_ARCHIVE"
    }
}

/**
 * The launcher-shortcut action to act on for the intent [MainActivity] was
 * created with, or `null`.
 *
 * Only a fresh launch counts. A rotation, a theme or font change, or a restore
 * after process death recreates the activity with the *same* intent; reading
 * its action again re-ran the shortcut each time. On a Pixel 10, dismissing the
 * picker that "Browse the archive" opened and then rotating opened it again.
 * "Set today's" would re-enqueue the wallpaper update the same way, which puts
 * today's artwork back over an archive day the user had just applied. Reopening
 * the app from Recents replays the original intent too, flagged
 * [Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY]; that is not a new tap either.
 */
internal fun launchShortcutAction(intent: Intent?, savedInstanceState: Bundle?): String? = intent
    ?.takeIf { savedInstanceState == null && it.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 }
    ?.action

/**
 * The app bar: title, share, and a save shortcut.
 *
 * The save icon is hidden from accessibility services. It does what the
 * "Save image" button below the artwork does, under the same label, so a screen
 * reader or switch user met the action twice. The button is the one kept: its
 * label is visible text, it shows progress while saving, and it sits with
 * "Set now". The icon stays for sighted users, who can reach it from anywhere on
 * the screen. The artwork card's long-press also saves, but it is an action on
 * the card, not a separate stop.
 */
@Composable
internal fun BauhausTopBar(isSavingImage: Boolean, onShareClick: () -> Unit, onSaveClick: () -> Unit) {
    CenterAlignedTopAppBar(
        // Material's top app bar does not mark its title as a heading.
        title = { Text(stringResource(R.string.app_name), modifier = Modifier.semantics { heading() }) },
        actions = {
            IconButton(
                onClick = onShareClick,
                enabled = !isSavingImage,
                modifier = Modifier.semantics {
                    testTag = SettingsScreenTestTags.SHARE_ICON
                }
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_share),
                    contentDescription = stringResource(R.string.share_artwork)
                )
            }
            IconButton(
                onClick = onSaveClick,
                enabled = !isSavingImage,
                modifier = Modifier.clearAndSetSemantics {
                    testTag = SettingsScreenTestTags.DOWNLOAD_ICON
                }
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_download),
                    contentDescription = null
                )
            }
        }
    )
}

@Preview(name = "Default", showBackground = true, widthDp = 411)
@Composable
private fun BauhausTopBarPreview() {
    BauhausTheme(darkTheme = false) {
        Surface {
            BauhausTopBar(isSavingImage = false, onShareClick = {}, onSaveClick = {})
        }
    }
}

@Preview(name = "Saving", showBackground = true, widthDp = 411)
@Composable
private fun BauhausTopBarSavingPreview() {
    BauhausTheme(darkTheme = false) {
        Surface {
            BauhausTopBar(isSavingImage = true, onShareClick = {}, onSaveClick = {})
        }
    }
}
