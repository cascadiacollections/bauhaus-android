package com.cascadiacollections.bauhaus.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.cascadiacollections.bauhaus.R
import com.cascadiacollections.bauhaus.data.ARCHIVE_START_FLOOR
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.ArtworkVariant
import com.cascadiacollections.bauhaus.data.WallpaperTarget
import com.cascadiacollections.bauhaus.ui.theme.BauhausTheme
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.LinkedHashMap
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Semantic test tags for nodes in [SettingsScreen].
 *
 * Keeping tags here (in main source) lets both the production composable and
 * the instrumented tests reference the same constants without duplicating
 * strings, and without a test-only dependency on the test sources.
 */
object SettingsScreenTestTags {
    const val ARTWORK_PREVIEW = "artwork_preview"
    const val ARTWORK_PAGER = "artwork_pager"
    const val DAILY_UPDATES_SWITCH = "daily_updates_switch"
    const val SET_NOW_BUTTON = "set_now_button"
    const val SAVE_IMAGE_BUTTON = "save_image_button"
    const val ADD_TILE_BUTTON = "add_tile_button"
    const val SHARE_ICON = "share_icon"
    const val DOWNLOAD_ICON = "download_icon"
    const val JUMP_TO_DATE_BUTTON = "jump_to_date_button"
    const val BACK_TO_NEWEST_BUTTON = "back_to_newest_button"
    const val FAVORITE_BUTTON = "favorite_button"
    const val FAVORITES_FILTER_CHIP = "favorites_filter_chip"
    const val VIEW_SOURCE_BUTTON = "view_source_button"
    const val VIEW_LICENSE_BUTTON = "view_license_button"
}

/**
 * How one page's image is requested.
 *
 * @property imagePath Service-relative URL path.
 * @property cacheKey Coil memory-cache key. It carries the refresh revision, so a
 *   refresh asks again for a page that failed or showed something stale.
 * @property diskCacheable Whether Coil may keep the image in its own disk cache.
 *   Coil 3's default cache strategy serves a disk-cache hit forever without
 *   consulting `Cache-Control`, so only immutable URLs may go there.
 */
internal data class ArchiveImageRequest(
    val imagePath: String,
    val cacheKey: String,
    val diskCacheable: Boolean = true
) {
    /**
     * Coil disk-cache key, or `null` when the image stays out of Coil's disk cache.
     *
     * The path alone, without the revision: only immutable `/api/<date>` URLs are
     * disk-cacheable, so every revision of a page names the same bytes. With the
     * revision in this key, each pull-to-refresh wrote every page viewed after it
     * to disk again under a new key (3–5 MB each, until Coil's size cap evicted
     * them), and a page whose copy had left OkHttp's 50 MB cache was downloaded
     * from the service again.
     */
    val diskCacheKey: String?
        get() = imagePath.takeIf { diskCacheable }
}

internal fun previewImageSizePx(size: IntSize): IntSize {
    val maxWidth = 1600
    val maxHeight = 1600
    return IntSize(
        width = size.width.coerceAtLeast(1).coerceAtMost(maxWidth),
        height = size.height.coerceAtLeast(1).coerceAtMost(maxHeight)
    )
}

/**
 * Aspect ratio to lay the preview card out at.
 *
 * The service publishes the stylized artwork's pixel dimensions in the metadata
 * `variants` array, so the real ratio is known without a decode or a second
 * request — the preview can frame the whole artwork instead of cropping it into a
 * guessed 4:3 box.
 *
 * Ratios outside a plausible range are ignored, so a malformed variant entry
 * cannot produce a sliver-thin or screen-swallowing card.
 */
internal fun resolvePreviewAspectRatio(metadata: ArtworkMetadata?): Float {
    val ratio = metadata?.aspectRatio ?: return FALLBACK_ASPECT_RATIO
    return if (ratio in MIN_PREVIEW_ASPECT_RATIO..MAX_PREVIEW_ASPECT_RATIO) ratio else FALLBACK_ASPECT_RATIO
}

/**
 * Widest the content column is allowed to measure.
 *
 * Beyond roughly this, line lengths and button widths stop reading as a
 * single control surface. Phones never reach it, so the cap only takes
 * effect on tablets, unfolded foldables, and free-form windows.
 */
internal val CONTENT_MAX_WIDTH = 640.dp

/**
 * Widest the preview card may be for the whole artwork to fit in a window
 * [viewportHeight] tall.
 *
 * The card is as wide as the column, and its height follows the artwork's
 * ratio, so a wide artwork on a phone held sideways (or a tall one upright)
 * came out taller than the window: the preview someone decides from could
 * only be seen a strip at a time. Narrowing the card instead keeps all of it
 * on screen, with the caption under it.
 *
 * Never narrower than [MIN_PREVIEW_WIDTH]: below that the artwork is too
 * small to judge, and scrolling is the lesser problem.
 */
internal fun previewMaxWidth(viewportHeight: Dp, aspectRatio: Float): Dp =
    ((viewportHeight - PREVIEW_CHROME_HEIGHT) * aspectRatio).coerceAtLeast(MIN_PREVIEW_WIDTH)

/** The column's padding above and below the card (16 dp each) plus the card's caption row. */
internal val PREVIEW_CHROME_HEIGHT = 72.dp

internal val MIN_PREVIEW_WIDTH = 200.dp

/** Upper bound on remembered prefetch keys; see the LRU in [SettingsScreen]. */
private const val MAX_TRACKED_PREFETCH_KEYS = 64

internal const val MIN_PREVIEW_ASPECT_RATIO = 0.4f
internal const val MAX_PREVIEW_ASPECT_RATIO = 2.5f

/**
 * Stateless settings screen — accepts [UiState] and event callbacks directly.
 *
 * Keeping state out of this composable makes it straightforward to test: callers
 * (and tests) supply a fixed [UiState] snapshot and capture callbacks to verify
 * interactions without standing up a real [BauhausViewModel].
 */
@Composable
fun SettingsScreen(
    uiState: UiState,
    onWallpaperTargetChange: (WallpaperTarget) -> Unit,
    onSchedulingToggle: (Boolean) -> Unit,
    onSetWallpaperNow: () -> Unit,
    onSaveImage: () -> Unit,
    onArchivePageSelected: (Int) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    onJumpToDate: (LocalDate) -> Unit = {},
    onFavoriteToggle: () -> Unit = {},
    onFavoritesFilterToggle: () -> Unit = {},
    onOpenUrl: (String) -> Unit = {},
    onAddQuickSettingsTile: () -> Unit = {},
    showDatePicker: Boolean = false,
    onDatePickerVisibilityChange: (Boolean) -> Unit = {},
    onDatePickerOpen: () -> Unit = {}
) {
    // Hoisted so a launcher shortcut can open the picker directly, but still
    // owned here for the ordinary in-app path, which no caller needs to know
    // about. The two are OR-ed rather than merged into one source of truth
    // because a caller-driven "open" must not survive the user dismissing it.
    var showLocalDatePicker by rememberSaveable { mutableStateOf(false) }
    val datePickerVisible = showDatePicker || showLocalDatePicker
    val dismissDatePicker = {
        showLocalDatePicker = false
        onDatePickerVisibilityChange(false)
    }
    if (datePickerVisible) {
        ArchiveDatePickerDialog(
            pickableDates = uiState.pickableDates,
            initialSelectedDate = uiState.visibleDate,
            onDateSelect = onJumpToDate,
            onDismiss = dismissDatePicker,
            onOpen = onDatePickerOpen
        )
    }

    var viewportHeightPx by remember { mutableIntStateOf(0) }
    val previewMaxWidth = with(LocalDensity.current) {
        // Not measured yet on the first frame: leave the card uncapped.
        if (viewportHeightPx == 0) {
            Dp.Infinity
        } else {
            previewMaxWidth(viewportHeightPx.toDp(), uiState.previewAspectRatio)
        }
    }

    PullToRefreshBox(
        isRefreshing = uiState.isRefreshing,
        onRefresh = onRefresh,
        // Measured here, outside the scrolling column, where the height is
        // still the window's: the preview card is sized from it below.
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { viewportHeightPx = it.height }
    ) {
        Column(
            modifier = Modifier
                // A single column stretched across a tablet or an unfolded
                // foldable gives full-width buttons a foot wide and a preview
                // card with nothing to relate to. Cap the measure and centre it;
                // phones are unaffected because they never reach the cap.
                //
                // widthIn precedes fillMaxSize deliberately: it narrows the
                // incoming constraint so the fill lands on the cap rather than on
                // the parent's full width.
                .align(Alignment.TopCenter)
                .widthIn(max = CONTENT_MAX_WIDTH)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            ArtworkPreviewCard(
                uiState = uiState,
                previewMaxWidth = previewMaxWidth,
                onArchivePageSelect = onArchivePageSelected,
                onSaveImage = onSaveImage,
                onRefresh = onRefresh,
                onJumpToNewest = onJumpToDate,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            Button(
                onClick = { showLocalDatePicker = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = SettingsScreenTestTags.JUMP_TO_DATE_BUTTON }
            ) {
                Text(stringResource(R.string.jump_to_date))
            }

            FavoritesBar(
                isFavorite = uiState.isFavorite,
                showFavoritesOnly = uiState.showFavoritesOnly,
                hasFavorites = uiState.favoriteDates.isNotEmpty(),
                onFavoritesFilterToggle = onFavoritesFilterToggle,
                onFavoriteToggle = onFavoriteToggle
            )

            ArtworkMetadataSection(
                metadata = uiState.metadata,
                isLoading = uiState.isMetadataLoading,
                loadFailed = uiState.metadataLoadFailed,
                onOpenUrl = onOpenUrl,
                onRefresh = onRefresh
            )

            WallpaperTargetSelector(
                selectedTarget = uiState.wallpaperTarget,
                onWallpaperTargetChange = onWallpaperTargetChange
            )

            // -- Daily updates toggle --
            ListItem(
                modifier = Modifier
                    .toggleable(
                        value = uiState.schedulingEnabled,
                        onValueChange = onSchedulingToggle,
                        role = Role.Switch
                    )
                    .semantics { testTag = SettingsScreenTestTags.DAILY_UPDATES_SWITCH },
                trailingContent = {
                    Switch(
                        checked = uiState.schedulingEnabled,
                        onCheckedChange = null
                    )
                }
            ) {
                Text(stringResource(R.string.daily_updates))
            }

            uiState.lastUpdated?.let { date ->
                Text(
                    text = stringResource(R.string.last_updated, rememberDisplayDate(date)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            WallpaperActionButtons(
                isSettingWallpaper = uiState.isSettingWallpaper,
                isSavingImage = uiState.isSavingImage,
                onSetWallpaperNow = onSetWallpaperNow,
                onSaveImage = onSaveImage,
                onAddQuickSettingsTile = onAddQuickSettingsTile
            )
        }
    }
}

@Composable
private fun ArchiveDatePickerDialog(
    pickableDates: DateSpan,
    initialSelectedDate: LocalDate,
    onDateSelect: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
    onOpen: () -> Unit
) {
    // Asks for the archive's first day if nothing has read it yet. The bounds
    // below follow when it arrives: the state takes the new SelectableDates on
    // every recomposition.
    val currentOnOpen by rememberUpdatedState(onOpen)
    LaunchedEffect(Unit) { currentOnOpen() }
    // Bound the picker by the days the archive has: from its first day to the
    // newest the service has published, not the device clock's day. Days outside
    // could only end in an error.
    val datePickerState = rememberDatePickerState(
        initialSelectedDateMillis = localDateToUtcMillis(pickableDates.clamp(initialSelectedDate)),
        // Fixed when the state is created, unlike selectableDates, so it starts at
        // the earliest start the service could report; isSelectableYear trims it.
        yearRange = pickerYearRange(pickableDates),
        selectableDates = remember(pickableDates) { archiveSelectableDates(pickableDates) }
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    datePickerState.selectedDateMillis?.let { onDateSelect(utcMillisToLocalDate(it)) }
                    onDismiss()
                }
            ) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    ) {
        DatePicker(state = datePickerState)
    }
}

@Composable
private fun ArtworkPreviewCard(
    uiState: UiState,
    previewMaxWidth: Dp,
    onArchivePageSelect: (Int) -> Unit,
    onSaveImage: () -> Unit,
    onRefresh: () -> Unit,
    onJumpToNewest: (LocalDate) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    var artworkCardSize by remember { mutableStateOf(IntSize.Zero) }
    val saveImageLabel = stringResource(R.string.save_image)
    val refreshLabel = stringResource(R.string.refresh)
    Card(
        modifier = modifier
            .widthIn(max = previewMaxWidth)
            .fillMaxWidth()
            .onSizeChanged { artworkCardSize = it }
            // Long-press to save, and nothing on tap. The previous
            // combinedClickable(onClick = {}) made this a focusable target
            // that TalkBack announced as actionable and that did nothing
            // when activated. detectTapGestures adds no click semantics,
            // so the long-press action is declared explicitly instead.
            .pointerInput(Unit) {
                detectTapGestures(
                    onLongPress = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onSaveImage()
                    }
                )
            }
            .semantics {
                onLongClick(label = saveImageLabel) {
                    onSaveImage()
                    true
                }
                // Pull to refresh is a drag that TalkBack and switch access cannot make,
                // so refreshing is an action on the artwork too.
                customActions = listOf(
                    CustomAccessibilityAction(refreshLabel) {
                        onRefresh()
                        true
                    }
                )
            }
    ) {
        val visiblePage = uiState.availableDates.indexOf(uiState.visibleDate).coerceAtLeast(0)
        val pagerState = rememberPagerState(initialPage = visiblePage) {
            uiState.availableDates.size
        }
        val latestDate = uiState.latestDate
        val aspectRatio = uiState.previewAspectRatio
        val artworkPreviewSize = remember(artworkCardSize) { previewImageSizePx(artworkCardSize) }

        ArtworkPagerEffects(
            pagerState = pagerState,
            visiblePage = visiblePage,
            uiState = uiState,
            artworkCardSize = artworkCardSize,
            onArchivePageSelect = onArchivePageSelect
        )

        HorizontalPager(
            state = pagerState,
            // Keyed by day, so a page added at the newest end after a refresh
            // keeps the page on screen where it is instead of shifting it by
            // one index for a frame before the scroll effect catches up.
            key = { page -> uiState.availableDates[page].toEpochDay() },
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .semantics { testTag = SettingsScreenTestTags.ARTWORK_PAGER }
        ) { page ->
            val date = uiState.availableDates[page]
            val request = archiveImageRequest(
                date = date,
                latestDate = latestDate,
                latestDateStatus = uiState.latestDateStatus,
                imageRevision = uiState.imageRevision
            )
            val contentDescription = if (date == latestDate) {
                stringResource(R.string.todays_artwork)
            } else {
                stringResource(R.string.artwork_for_date, rememberDisplayDate(date))
            }
            // A null model renders nothing until the newest date resolves.
            val imageRequest = rememberArtworkImageRequest(request, artworkPreviewSize)
            // Fit, not Crop: the frame is already the artwork's own ratio,
            // and days whose dimensions differ should letterbox rather than
            // lose their edges — this is the preview someone decides from.
            AsyncImage(
                model = imageRequest,
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspectRatio)
                    .semantics {
                        if (date == uiState.visibleDate) {
                            testTag = SettingsScreenTestTags.ARTWORK_PREVIEW
                        }
                    }
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.viewing_date, rememberDisplayDate(uiState.visibleDate)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            // Paging back a month and swiping all the way home again is a lot
            // of swipes. Not offered under the favourites filter, where the
            // newest day is usually not a page and the jump would leave it.
            if (uiState.visibleDate != latestDate && !uiState.showFavoritesOnly) {
                TextButton(
                    onClick = { onJumpToNewest(latestDate) },
                    modifier = Modifier.semantics { testTag = SettingsScreenTestTags.BACK_TO_NEWEST_BUTTON }
                ) {
                    Text(stringResource(R.string.back_to_newest))
                }
            }
        }
    }
}

/**
 * Coil model for one pager page, or `null` when the page should stay empty.
 *
 * Inspection / `@Preview` hosts skip the request: the service is paid per
 * request, and a preview must stay deterministic offline.
 */
@Composable
private fun rememberArtworkImageRequest(request: ArchiveImageRequest?, size: IntSize): ImageRequest? {
    val context = LocalContext.current
    val inspecting = LocalInspectionMode.current
    return remember(context, size, request, inspecting) {
        if (inspecting) null else request?.let { coilRequest(context, it, size) }
    }
}

@Composable
private fun ArtworkPagerEffects(
    pagerState: PagerState,
    visiblePage: Int,
    uiState: UiState,
    artworkCardSize: IntSize,
    onArchivePageSelect: (Int) -> Unit
) {
    val context = LocalContext.current
    val inspecting = LocalInspectionMode.current
    val imageLoader = remember(context) { SingletonImageLoader.get(context) }
    // Bounded, because the archive pages backwards without limit and an
    // unbounded set would accumulate a key per day the user ever visits.
    // Access-ordered so the entries evicted are the pages furthest from
    // wherever they are now.
    val prefetchedNeighborKeys = remember(uiState.imageRevision) {
        object : LinkedHashMap<String, Unit>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>): Boolean =
                size > MAX_TRACKED_PREFETCH_KEYS
        }
    }
    // Keyed on pagerState alone. Keying on availableDates restarted this
    // on every archive append, and a fresh snapshotFlow re-emits the
    // current settledPage — re-firing onArchivePageSelected for the page
    // already on screen. rememberUpdatedState keeps the body reading
    // current values without making them restart keys.
    val currentState by rememberUpdatedState(uiState)
    val currentOnArchivePageSelect by rememberUpdatedState(onArchivePageSelect)
    val currentArtworkCardSize by rememberUpdatedState(artworkCardSize)
    val currentPrefetchedNeighborKeys by rememberUpdatedState(prefetchedNeighborKeys)
    LaunchedEffect(pagerState) {
        if (inspecting) return@LaunchedEffect
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { pageIndex ->
                currentOnArchivePageSelect(pageIndex)
                val cardSize = currentArtworkCardSize
                if (cardSize.width <= 0 || cardSize.height <= 0) return@collect
                val prefetchSize = previewImageSizePx(cardSize)
                neighborPrefetchRequests(
                    dates = currentState.availableDates,
                    settledPage = pageIndex,
                    latestDate = currentState.latestDate,
                    latestDateStatus = currentState.latestDateStatus,
                    imageRevision = currentState.imageRevision
                ).forEach { request ->
                    if (currentPrefetchedNeighborKeys.put(request.cacheKey, Unit) == null) {
                        imageLoader.enqueue(coilRequest(context, request, prefetchSize))
                    }
                }
            }
    }
    ReloadArchiveOnFavoritesExit(
        pagerState = pagerState,
        visiblePage = visiblePage,
        lastPageIndex = uiState.availableDates.lastIndex,
        showFavoritesOnly = uiState.showFavoritesOnly,
        onArchivePageSelect = onArchivePageSelect
    )
    LaunchedEffect(visiblePage, uiState.availableDates.size) {
        if (pagerState.currentPage != visiblePage && visiblePage < pagerState.pageCount) {
            pagerState.scrollToPage(visiblePage)
        }
    }
}

@Composable
private fun ReloadArchiveOnFavoritesExit(
    pagerState: PagerState,
    visiblePage: Int,
    lastPageIndex: Int,
    showFavoritesOnly: Boolean,
    onArchivePageSelect: (Int) -> Unit
) {
    val inspecting = LocalInspectionMode.current
    val currentOnArchivePageSelect by rememberUpdatedState(onArchivePageSelect)
    var wasFavoritesOnly by remember { mutableStateOf(showFavoritesOnly) }
    LaunchedEffect(showFavoritesOnly) {
        val leftFavorites = wasFavoritesOnly && !showFavoritesOnly
        wasFavoritesOnly = showFavoritesOnly
        // Leaving favorites mode without changing the settled page index never
        // re-emits settledPage. When that index is now the last loaded archive
        // page, ask for the next older day so the pager is not stranded.
        if (inspecting || !leftFavorites) return@LaunchedEffect
        if (pagerState.settledPage == visiblePage && visiblePage == lastPageIndex) {
            currentOnArchivePageSelect(visiblePage)
        }
    }
}

@Composable
private fun FavoritesBar(
    isFavorite: Boolean,
    showFavoritesOnly: Boolean,
    hasFavorites: Boolean,
    onFavoritesFilterToggle: () -> Unit,
    onFavoriteToggle: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilterChip(
            selected = showFavoritesOnly,
            onClick = onFavoritesFilterToggle,
            enabled = showFavoritesOnly || hasFavorites,
            label = { Text(stringResource(R.string.favorites_only)) },
            leadingIcon = {
                Icon(
                    painter = painterResource(R.drawable.ic_favorite_filled),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            },
            modifier = Modifier.semantics { testTag = SettingsScreenTestTags.FAVORITES_FILTER_CHIP }
        )
        Spacer(modifier = Modifier.weight(1f))
        IconButton(
            onClick = onFavoriteToggle,
            modifier = Modifier.semantics { testTag = SettingsScreenTestTags.FAVORITE_BUTTON }
        ) {
            Icon(
                painter = painterResource(
                    if (isFavorite) R.drawable.ic_favorite_filled else R.drawable.ic_favorite_outlined
                ),
                contentDescription = stringResource(
                    if (isFavorite) R.string.unfavorite_artwork else R.string.favorite_artwork
                ),
                tint = if (isFavorite) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun ArtworkMetadataSection(
    metadata: ArtworkMetadata?,
    isLoading: Boolean,
    loadFailed: Boolean,
    onOpenUrl: (String) -> Unit,
    onRefresh: () -> Unit
) {
    // The loading and failure branches are not decoration: a page whose
    // metadata 404s has nothing to put in this slot, and without them the
    // card simply vanished with no spinner and no explanation. Retry is
    // pull-to-refresh rather than a button, because refresh() is rate
    // limited and a button that silently does nothing is worse than none.
    if (metadata == null && (isLoading || loadFailed)) {
        MetadataStatusCard(isLoading = isLoading, onRefresh = onRefresh)
    } else if (metadata != null) {
        ArtworkMetadataCard(metadata = metadata, onOpenUrl = onOpenUrl)
    }
}

/**
 * "Loading details…", or the failure and how to retry. One accessibility element, announced
 * when it changes, and the failure carries the retry as an action: its "Pull down to try
 * again" is a gesture TalkBack and switch access cannot make.
 */
@Composable
private fun MetadataStatusCard(isLoading: Boolean, onRefresh: () -> Unit) {
    val refreshLabel = stringResource(R.string.refresh)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
                if (!isLoading) {
                    customActions = listOf(
                        CustomAccessibilityAction(refreshLabel) {
                            onRefresh()
                            true
                        }
                    )
                }
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                Text(
                    text = stringResource(R.string.metadata_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.metadata_unavailable),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = stringResource(R.string.metadata_pull_to_retry),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ArtworkMetadataCard(metadata: ArtworkMetadata, onOpenUrl: (String) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            val title = metadata.title.trim().ifBlank { stringResource(R.string.daily_bauhaus) }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() }
            )
            MetadataSubtextLine(text = metadata.creator, style = MaterialTheme.typography.bodyMedium)
            if (metadata.date.isNotBlank()) {
                MetadataSubtextLine(
                    text = rememberDisplayDate(metadata.date),
                    style = MaterialTheme.typography.labelMedium
                )
            }
            MetadataSubtextLine(text = metadata.sourceName, style = MaterialTheme.typography.labelMedium)
            if (metadata.styleCredit.isNotBlank()) {
                MetadataSubtextLine(
                    text = stringResource(R.string.style_credit, metadata.styleCredit),
                    style = MaterialTheme.typography.labelMedium
                )
            }

            MetadataAttributionSection(
                attributionUrl = metadata.attributionUrl,
                licenseLink = metadata.licenseLink,
                licenseLabel = metadata.licenseLabel,
                onOpenUrl = onOpenUrl
            )
        }
    }
}

@Composable
private fun MetadataSubtextLine(text: String, style: TextStyle, spokenText: String? = null) {
    if (text.isBlank()) return
    Text(
        text = text,
        style = style,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = if (spokenText != null) Modifier.semantics { contentDescription = spokenText } else Modifier
    )
}

/**
 * What a screen reader should say for the licence [label], or `null` when the
 * label reads fine as it is.
 *
 * The service names its licences by SPDX id, and TalkBack spells "CC0-1.0" out
 * a character at a time. The pipeline emits `CC0-1.0` (museum sources) and
 * `Unsplash License`, which already reads as words.
 */
@StringRes
internal fun licenseSpokenLabelRes(label: String): Int? = when (label.trim().uppercase()) {
    "CC0-1.0", "CC0" -> R.string.license_cc0_spoken
    else -> null
}

@Composable
private fun MetadataAttributionSection(
    attributionUrl: String,
    licenseLink: String,
    licenseLabel: String,
    onOpenUrl: (String) -> Unit
) {
    val spokenLicense = licenseSpokenLabelRes(licenseLabel)?.let { stringResource(it) }
    // The service publishes source_url / license_url so consumers can credit the
    // upstream collection properly. Both are CC0 museum links on scheduled runs;
    // surfacing them is the whole point of the pipeline republishing them.
    if (attributionUrl.isNotBlank() || licenseLink.isNotBlank()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (attributionUrl.isNotBlank()) {
                TextButton(
                    onClick = { onOpenUrl(attributionUrl) },
                    modifier = Modifier.semantics {
                        testTag = SettingsScreenTestTags.VIEW_SOURCE_BUTTON
                    }
                ) {
                    Text(stringResource(R.string.view_source))
                }
            }
            if (licenseLink.isNotBlank()) {
                TextButton(
                    onClick = { onOpenUrl(licenseLink) },
                    modifier = Modifier.semantics {
                        testTag = SettingsScreenTestTags.VIEW_LICENSE_BUTTON
                    }
                ) {
                    Text(
                        text = licenseLabel.ifBlank { stringResource(R.string.view_license) },
                        modifier = if (spokenLicense != null) {
                            Modifier.semantics { contentDescription = spokenLicense }
                        } else {
                            Modifier
                        }
                    )
                }
            }
        }
    } else if (licenseLabel.isNotBlank()) {
        MetadataSubtextLine(
            text = licenseLabel,
            style = MaterialTheme.typography.labelMedium,
            spokenText = spokenLicense
        )
    }
}

@Composable
private fun WallpaperTargetSelector(
    selectedTarget: WallpaperTarget,
    onWallpaperTargetChange: (WallpaperTarget) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            text = stringResource(R.string.wallpaper_target),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.semantics { heading() }
        )

        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            WallpaperTarget.entries.forEachIndexed { index, target ->
                SegmentedButton(
                    selected = selectedTarget == target,
                    onClick = { onWallpaperTargetChange(target) },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = WallpaperTarget.entries.size
                    )
                ) {
                    val labelRes = when (target) {
                        WallpaperTarget.HOME -> R.string.wallpaper_target_home
                        WallpaperTarget.LOCK -> R.string.wallpaper_target_lock
                        WallpaperTarget.BOTH -> R.string.wallpaper_target_both
                    }
                    Text(stringResource(labelRes))
                }
            }
        }
    }
}

@Composable
private fun WallpaperActionButtons(
    isSettingWallpaper: Boolean,
    isSavingImage: Boolean,
    onSetWallpaperNow: () -> Unit,
    onSaveImage: () -> Unit,
    onAddQuickSettingsTile: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Button(
            onClick = onSetWallpaperNow,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { testTag = SettingsScreenTestTags.SET_NOW_BUTTON },
            enabled = !isSettingWallpaper
        ) {
            if (isSettingWallpaper) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(stringResource(R.string.set_now))
        }

        Button(
            onClick = onSaveImage,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { testTag = SettingsScreenTestTags.SAVE_IMAGE_BUTTON },
            enabled = !isSavingImage
        ) {
            if (isSavingImage) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(stringResource(R.string.save_image))
        }

        // -- Quick Settings tile --
        //
        // requestAddTileService (API 33+) is the only way to put the tile in
        // front of a user who would never go looking in the QS edit screen.
        // The system rate-limits and de-duplicates the prompt itself, so the
        // button stays visible rather than trying to guess whether the tile
        // is already placed — there is no API to ask.
        TextButton(
            onClick = onAddQuickSettingsTile,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { testTag = SettingsScreenTestTags.ADD_TILE_BUTTON }
        ) {
            Text(stringResource(R.string.add_tile))
        }
    }
}

/**
 * Formats [date] the way the reader's locale writes dates.
 *
 * The service keys everything by ISO UTC date and that is the correct wire
 * format, but "2026-08-04" is not how most of the world writes a date. Keyed on
 * the configuration so a locale change recomposes.
 */
@Composable
internal fun rememberDisplayDate(date: LocalDate): String {
    val configuration = LocalConfiguration.current
    return remember(date, configuration) {
        date.format(
            DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
                .withLocale(configuration.locales[0])
        )
    }
}

/**
 * Same as [rememberDisplayDate] for a value that reaches the UI as a string —
 * DataStore's `lastUpdated` stamp and the service's own `date` field.
 *
 * Falls back to the raw text if it does not parse, because showing the service's
 * answer verbatim beats showing nothing.
 */
@Composable
internal fun rememberDisplayDate(isoDate: String): String {
    val configuration = LocalConfiguration.current
    return remember(isoDate, configuration) {
        runCatching {
            LocalDate.parse(isoDate).format(
                DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
                    .withLocale(configuration.locales[0])
            )
        }.getOrDefault(isoDate)
    }
}

/**
 * The years the picker lists: from the earliest archive start the app would
 * believe ([ARCHIVE_START_FLOOR]) to [span]'s last day, so a start that arrives
 * after the picker opened still has its year listed.
 */
internal fun pickerYearRange(span: DateSpan): IntRange =
    minOf(ARCHIVE_START_FLOOR.year, span.first.year)..span.last.year

/**
 * The picker's [SelectableDates] for [span]. The picker hands over each day as
 * midnight UTC in epoch milliseconds.
 */
internal fun archiveSelectableDates(span: DateSpan): SelectableDates = object : SelectableDates {
    override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcMillisToLocalDate(utcTimeMillis) in span
    override fun isSelectableYear(year: Int): Boolean = year in span.first.year..span.last.year
}

private fun localDateToUtcMillis(date: LocalDate): Long = date
    .atStartOfDay(ZoneOffset.UTC)
    .toInstant()
    .toEpochMilli()

private fun utcMillisToLocalDate(millis: Long): LocalDate = Instant
    .ofEpochMilli(millis)
    .atZone(ZoneOffset.UTC)
    .toLocalDate()

// -- Compose previews --
//
// Fixed dates and metadata so a render is the same every time. Image loading is
// skipped in inspection mode (see ArtworkPreviewCard), so these never hit the
// service.

private val PreviewNewestDate: LocalDate = LocalDate.of(2026, 10, 11)
private val PreviewArchiveDate: LocalDate = LocalDate.of(2026, 10, 10)
private const val PREVIEW_ASPECT_RATIO = 3912f / 3034f

private val PreviewMetadata = ArtworkMetadata(
    title = "東海道五十三次　興津",
    artist = "Utagawa Hiroshige",
    source = "met",
    sourceUrl = "https://www.metmuseum.org/art/collection/search/55665",
    license = "CC0-1.0",
    licenseUrl = "https://creativecommons.org/publicdomain/zero/1.0/",
    date = "early 20th century",
    styleTitle = "Sudden Shower over Shin-Ōhashi Bridge and Atake",
    styleArtist = "Utagawa Hiroshige",
    publishedDateRaw = "2026-10-11",
    variants = listOf(
        ArtworkVariant(
            type = "stylized",
            format = "image/jpeg",
            width = 3912,
            height = 3034,
            url = "/api/2026-10-11"
        )
    )
)

private fun previewUiState(
    visibleDate: LocalDate = PreviewNewestDate,
    metadata: ArtworkMetadata? = PreviewMetadata,
    isMetadataLoading: Boolean = false,
    metadataLoadFailed: Boolean = false,
    lastUpdated: String? = "2026-10-11",
    isFavorite: Boolean = false,
    showFavoritesOnly: Boolean = false,
    favoriteDates: Set<LocalDate> = emptySet(),
    isSettingWallpaper: Boolean = false,
    isSavingImage: Boolean = false,
    isRefreshing: Boolean = false,
    schedulingEnabled: Boolean = true,
    wallpaperTarget: WallpaperTarget = WallpaperTarget.BOTH
): UiState = UiState(
    wallpaperTarget = wallpaperTarget,
    schedulingEnabled = schedulingEnabled,
    lastUpdated = lastUpdated,
    latestDate = PreviewNewestDate,
    latestDateStatus = LatestDateStatus.CONFIRMED,
    previewAspectRatio = PREVIEW_ASPECT_RATIO,
    visibleDate = visibleDate,
    availableDates = listOf(PreviewNewestDate, PreviewArchiveDate),
    archiveStart = ARCHIVE_START_FLOOR,
    metadata = metadata,
    isMetadataLoading = isMetadataLoading,
    metadataLoadFailed = metadataLoadFailed,
    isSettingWallpaper = isSettingWallpaper,
    isRefreshing = isRefreshing,
    isSavingImage = isSavingImage,
    isFavorite = isFavorite,
    showFavoritesOnly = showFavoritesOnly,
    favoriteDates = favoriteDates
)

@Composable
private fun SettingsScreenPreviewHost(uiState: UiState, showDatePicker: Boolean = false) {
    BauhausTheme(darkTheme = false) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            SettingsScreen(
                uiState = uiState,
                onWallpaperTargetChange = {},
                onSchedulingToggle = {},
                onSetWallpaperNow = {},
                onSaveImage = {},
                onArchivePageSelected = {},
                onRefresh = {},
                showDatePicker = showDatePicker
            )
        }
    }
}

@Preview(name = "Loaded", showBackground = true, widthDp = 411, heightDp = 914)
@Composable
private fun SettingsScreenLoadedPreview() {
    SettingsScreenPreviewHost(uiState = previewUiState())
}

@Preview(name = "Loading metadata", showBackground = true, widthDp = 411, heightDp = 914)
@Composable
private fun SettingsScreenLoadingPreview() {
    SettingsScreenPreviewHost(
        uiState = previewUiState(
            metadata = null,
            isMetadataLoading = true,
            lastUpdated = null
        )
    )
}

@Preview(name = "Metadata unavailable", showBackground = true, widthDp = 411, heightDp = 914)
@Composable
private fun SettingsScreenMetadataErrorPreview() {
    SettingsScreenPreviewHost(
        uiState = previewUiState(
            metadata = null,
            isMetadataLoading = false,
            metadataLoadFailed = true
        )
    )
}

@Preview(name = "Archive day", showBackground = true, widthDp = 411, heightDp = 914)
@Composable
private fun SettingsScreenArchiveDayPreview() {
    SettingsScreenPreviewHost(
        uiState = previewUiState(visibleDate = PreviewArchiveDate)
    )
}

@Preview(name = "Favorites", showBackground = true, widthDp = 411, heightDp = 914)
@Composable
private fun SettingsScreenFavoritesPreview() {
    SettingsScreenPreviewHost(
        uiState = previewUiState(
            isFavorite = true,
            showFavoritesOnly = true,
            favoriteDates = setOf(PreviewNewestDate, PreviewArchiveDate)
        )
    )
}

@Preview(name = "Busy actions", showBackground = true, widthDp = 411, heightDp = 914)
@Composable
private fun SettingsScreenBusyActionsPreview() {
    SettingsScreenPreviewHost(
        uiState = previewUiState(
            isSettingWallpaper = true,
            isSavingImage = true,
            isRefreshing = true
        )
    )
}

@Preview(name = "Date picker", showBackground = true, widthDp = 411, heightDp = 914)
@Composable
private fun SettingsScreenDatePickerPreview() {
    SettingsScreenPreviewHost(
        uiState = previewUiState(),
        showDatePicker = true
    )
}

@Preview(name = "Newest day", showBackground = true, widthDp = 411)
@Composable
private fun ArtworkPreviewCardPreview() {
    BauhausTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.background) {
            ArtworkPreviewCard(
                uiState = previewUiState(),
                previewMaxWidth = Dp.Infinity,
                onArchivePageSelect = {},
                onSaveImage = {},
                onRefresh = {},
                onJumpToNewest = {},
                modifier = Modifier.padding(16.dp)
            )
        }
    }
}

@Preview(name = "Archive day", showBackground = true, widthDp = 411)
@Composable
private fun ArtworkPreviewCardArchiveDayPreview() {
    BauhausTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.background) {
            ArtworkPreviewCard(
                uiState = previewUiState(visibleDate = PreviewArchiveDate),
                previewMaxWidth = Dp.Infinity,
                onArchivePageSelect = {},
                onSaveImage = {},
                onRefresh = {},
                onJumpToNewest = {},
                modifier = Modifier.padding(16.dp)
            )
        }
    }
}

@Preview(name = "Loaded", showBackground = true, widthDp = 411)
@Composable
private fun ArtworkMetadataCardPreview() {
    BauhausTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.background) {
            ArtworkMetadataCard(
                metadata = PreviewMetadata,
                onOpenUrl = {}
            )
        }
    }
}

@Preview(name = "Loading", showBackground = true, widthDp = 411)
@Composable
private fun MetadataStatusCardLoadingPreview() {
    BauhausTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.background) {
            MetadataStatusCard(isLoading = true, onRefresh = {})
        }
    }
}

@Preview(name = "Unavailable", showBackground = true, widthDp = 411)
@Composable
private fun MetadataStatusCardErrorPreview() {
    BauhausTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.background) {
            MetadataStatusCard(isLoading = false, onRefresh = {})
        }
    }
}
