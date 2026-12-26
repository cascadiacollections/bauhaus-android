package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import java.time.Duration
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * The pager shows [UiState.availableDates] and the caption, metadata card, and
 * "Set Now" all act on [UiState.visibleDate]. When the visible date is not one of
 * the pages, the pager falls back to page 0 and the screen shows one artwork
 * while describing, and applying, another.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelPagerInvariantTest {

    private lateinit var fakeApi: FakeBauhausApi
    private lateinit var fakeSettings: FakeSettingsRepository
    private lateinit var viewModel: BauhausViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        fakeApi = FakeBauhausApi()
        fakeSettings = FakeSettingsRepository(RuntimeEnvironment.getApplication())
        viewModel = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            fakeSettings,
            fakeApi,
            FakeWallpaperScheduler(),
            SavedStateHandle()
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a jump to a day that is not a favourite leaves the favourites filter`() {
        val today = viewModel.uiState.value.visibleDate
        val target = today.minusDays(3)
        fakeApi.dateMetadata[target] = ArtworkMetadata(title = "Jumped")
        viewModel.toggleFavorite()
        viewModel.toggleFavoritesFilter()

        viewModel.jumpToDate(target)

        val state = viewModel.uiState.value
        assertThat(state.visibleDate).isEqualTo(target)
        assertThat(state.availableDates).contains(target)
        assertThat(state.showFavoritesOnly).isFalse()
        assertThat(state.metadata?.title).isEqualTo("Jumped")
    }

    @Test
    fun `a jump to a favourite keeps the favourites filter`() = runTest {
        val today = viewModel.uiState.value.visibleDate
        val favourite = today.minusDays(2)
        fakeSettings.toggleFavorite(today.toString())
        fakeSettings.toggleFavorite(favourite.toString())
        viewModel.toggleFavoritesFilter()

        viewModel.jumpToDate(favourite)

        val state = viewModel.uiState.value
        assertThat(state.visibleDate).isEqualTo(favourite)
        assertThat(state.showFavoritesOnly).isTrue()
        assertThat(state.availableDates).isEqualTo(listOf(today, favourite))
    }

    @Test
    fun `a jump to a favourite outside the loaded archive works offline without an archive read`() = runTest {
        val today = viewModel.uiState.value.visibleDate
        val farFavourite = today.minusDays(800)
        fakeSettings.toggleFavorite(today.toString())
        fakeSettings.toggleFavorite(farFavourite.toString())
        viewModel.toggleFavoritesFilter()

        fakeApi.archiveRequests.clear()
        fakeApi.throwIOException = true
        viewModel.jumpToDate(farFavourite)

        val state = viewModel.uiState.value
        assertThat(state.visibleDate).isEqualTo(farFavourite)
        assertThat(state.showFavoritesOnly).isTrue()
        assertThat(state.availableDates).isEqualTo(listOf(today, farFavourite))
        assertThat(fakeApi.archiveRequests).isEmpty()
    }

    /**
     * Seeded random sequences of what a user can do on the screen. After every
     * step, the visible date must be one of the pager's pages, and the heart
     * must describe it.
     */
    @Test
    fun `the visible date is always one of the pages`() {
        val random = Random(SEED)
        val today = viewModel.uiState.value.visibleDate
        repeat(STEPS) { step ->
            val action = when (random.nextInt(4)) {
                0 -> today.minusDays(random.nextLong(0, 30)).let { "jump $it" to { viewModel.jumpToDate(it) } }

                1 -> "favourite" to { viewModel.toggleFavorite() }

                2 -> "filter" to { viewModel.toggleFavoritesFilter() }

                else -> viewModel.uiState.value.availableDates.indices.randomOrNull(random)
                    .let { "page $it" to { it?.let(viewModel::onArchivePageSelected) ?: Unit } }
            }
            action.second()

            val state = viewModel.uiState.value
            if (state.availableDates.isNotEmpty()) {
                assertThat(state.availableDates, "step $step after ${action.first}").contains(state.visibleDate)
            }
            assertThat(state.isFavorite, "step $step after ${action.first}")
                .isEqualTo(state.visibleDate in state.favoriteDates)
        }
    }

    private companion object {
        const val SEED = 20261215
        const val STEPS = 2_000
    }
}
