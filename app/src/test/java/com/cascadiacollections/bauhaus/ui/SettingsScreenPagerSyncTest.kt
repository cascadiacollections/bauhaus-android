package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.serviceToday
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * Verifies that [SettingsScreen]'s pager stays in sync with [BauhausViewModel]
 * across favorites-filter transitions that shrink or replace `availableDates`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h914dp")
class SettingsScreenPagerSyncTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var fakeApi: FakeBauhausApi
    private lateinit var fakeSettings: FakeSettingsRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        fakeApi = FakeBauhausApi()
        fakeSettings = FakeSettingsRepository(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(savedState: SavedStateHandle = SavedStateHandle()): BauhausViewModel = BauhausViewModel(
        RuntimeEnvironment.getApplication(),
        fakeSettings,
        fakeApi,
        FakeWallpaperScheduler(),
        savedState
    )

    private fun mountScreen(viewModel: BauhausViewModel) {
        composeRule.setContent {
            val uiState by viewModel.uiState.collectAsState()
            SettingsScreen(
                uiState = uiState,
                onWallpaperTargetChange = viewModel::setWallpaperTarget,
                onSchedulingToggle = viewModel::setSchedulingEnabled,
                onSetWallpaperNow = viewModel::setWallpaperNow,
                onSaveImage = viewModel::saveImageToGallery,
                onArchivePageSelected = viewModel::onArchivePageSelected,
                onRefresh = viewModel::refresh,
                onJumpToDate = viewModel::jumpToDate,
                onFavoriteToggle = viewModel::toggleFavorite,
                onFavoritesFilterToggle = viewModel::toggleFavoritesFilter
            )
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `leaving favorites filter via jumpToDate on a single archive page loads the next older day`() = runTest {
        val today = serviceToday()
        val olderFavorite = today.minusDays(5)
        fakeApi.metadataToReturn = ArtworkMetadata(title = "Today", publishedDateRaw = today.toString())
        fakeSettings.toggleFavorite(olderFavorite.toString())
        val viewModel = createViewModel(
            SavedStateHandle(mapOf("show_favorites_only" to true))
        )
        mountScreen(viewModel)
        assertThat(viewModel.uiState.value.showFavoritesOnly).isTrue()
        assertThat(viewModel.uiState.value.availableDates).containsExactly(olderFavorite)

        // Jumping to a non-favorite day exits favorites mode onto [today] at page 0
        // (the same settledPage index as before), so it must still load today - 1.
        viewModel.jumpToDate(today)
        composeRule.waitForIdle()

        val state = viewModel.uiState.value
        assertThat(state.showFavoritesOnly).isFalse()
        assertThat(state.visibleDate).isEqualTo(today)
        assertThat(state.availableDates).containsExactly(today, today.minusDays(1))
    }

    @Test
    fun `leaving favorites filter restored on a single archive page loads the next older day`() = runTest {
        val today = serviceToday()
        val olderFavorite = today.minusDays(5)
        fakeApi.metadataToReturn = ArtworkMetadata(title = "Today", publishedDateRaw = today.toString())
        fakeSettings.toggleFavorite(olderFavorite.toString())
        val viewModel = createViewModel(
            SavedStateHandle(mapOf("show_favorites_only" to true))
        )
        mountScreen(viewModel)
        assertThat(viewModel.uiState.value.showFavoritesOnly).isTrue()
        assertThat(viewModel.uiState.value.availableDates).containsExactly(olderFavorite)

        // Exiting favorites mode returns to [today] at page 0 (same index as before).
        // The pager must still request the next older day so the user is not stranded on one page.
        viewModel.toggleFavoritesFilter()
        composeRule.waitForIdle()

        val state = viewModel.uiState.value
        assertThat(state.showFavoritesOnly).isFalse()
        assertThat(state.visibleDate).isEqualTo(today)
        assertThat(state.availableDates).containsExactly(today, today.minusDays(1))
    }

    @Test
    fun `leaving favorites filter on the last loaded archive page loads the next older day`() = runTest {
        val today = serviceToday()
        val day1 = today.minusDays(1)
        val day2 = today.minusDays(2)
        fakeApi.metadataToReturn = ArtworkMetadata(title = "Today", publishedDateRaw = today.toString())
        fakeSettings.toggleFavorite(today.toString())
        fakeSettings.toggleFavorite(day1.toString())
        val viewModel = createViewModel()
        mountScreen(viewModel)
        assertThat(viewModel.uiState.value.availableDates).containsExactly(today, day1)

        // Enter favorites mode, move to page 1 (day1) where archive appending is disabled,
        // then exit favorites mode while still settled on page 1.
        viewModel.toggleFavoritesFilter()
        composeRule.waitForIdle()
        viewModel.onArchivePageSelected(1)
        composeRule.waitForIdle()
        assertThat(viewModel.uiState.value.visibleDate).isEqualTo(day1)

        viewModel.toggleFavoritesFilter()
        composeRule.waitForIdle()

        val state = viewModel.uiState.value
        assertThat(state.showFavoritesOnly).isFalse()
        assertThat(state.visibleDate).isEqualTo(day1)
        assertThat(state.availableDates).containsExactly(today, day1, day2)
    }
}
