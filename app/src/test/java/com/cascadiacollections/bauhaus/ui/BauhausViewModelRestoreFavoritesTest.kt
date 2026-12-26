package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.serviceToday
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelRestoreFavoritesTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a favorited visible date outside the loaded archive span survives process death`() = runTest {
        val today = serviceToday()
        val olderFavorite = today.minusDays(10)
        val settings = FakeSettingsRepository(RuntimeEnvironment.getApplication()).apply {
            toggleFavorite(today.toString())
            toggleFavorite(olderFavorite.toString())
        }
        val api = FakeBauhausApi().apply {
            dateMetadata[olderFavorite] = ArtworkMetadata(title = "Old Favorite", artist = "Paul Klee")
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            settings,
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to olderFavorite.toString(),
                    "oldest_browsed_date" to today.toString(),
                    "show_favorites_only" to true
                )
            )
        )

        assertThat(vm.uiState.value.showFavoritesOnly).isTrue()
        assertThat(vm.uiState.value.visibleDate).isEqualTo(olderFavorite)
        assertThat(vm.uiState.value.availableDates).containsExactly(today, olderFavorite)
        assertThat(vm.uiState.value.isFavorite).isTrue()
        assertThat(vm.uiState.value.metadata?.title).isEqualTo("Old Favorite")
        assertThat(vm.uiState.value.isMetadataLoading).isFalse()
    }

    @Test
    fun `a restored non-favorite visible date in favorites-only mode falls back to the newest favorite`() = runTest {
        val today = serviceToday()
        val keptFavorite = today.minusDays(5)
        val removedFavorite = today.minusDays(10)
        val settings = FakeSettingsRepository(RuntimeEnvironment.getApplication()).apply {
            toggleFavorite(keptFavorite.toString())
        }
        val api = FakeBauhausApi().apply {
            dateMetadata[keptFavorite] = ArtworkMetadata(title = "Kept Favorite", artist = "Kandinsky")
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            settings,
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to removedFavorite.toString(),
                    "oldest_browsed_date" to today.toString(),
                    "show_favorites_only" to true
                )
            )
        )

        assertThat(vm.uiState.value.showFavoritesOnly).isTrue()
        assertThat(vm.uiState.value.visibleDate).isEqualTo(keptFavorite)
        assertThat(vm.uiState.value.metadata?.title).isEqualTo("Kept Favorite")
        assertThat(api.fetchedMetadataDates).containsExactly(keptFavorite)
    }

    @Test
    fun `exiting favorites-only mode after process death loads an older page to swipe to`() = runTest {
        val today = serviceToday()
        val olderFavorite = today.minusDays(10)
        val settings = FakeSettingsRepository(RuntimeEnvironment.getApplication()).apply {
            toggleFavorite(olderFavorite.toString())
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            settings,
            FakeBauhausApi(),
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to olderFavorite.toString(),
                    "oldest_browsed_date" to today.toString(),
                    "show_favorites_only" to true
                )
            )
        )
        // Mirrors pager mount on page 0 while favorites-only is active: skipped while filtered.
        vm.onArchivePageSelected(0)

        vm.toggleFavoritesFilter()

        val state = vm.uiState.value
        assertThat(state.showFavoritesOnly).isFalse()
        assertThat(state.visibleDate).isEqualTo(today)
        assertThat(state.availableDates).containsExactly(today, today.minusDays(1))
    }

    @Test
    fun `jumping from favorites-only mode to a non-favorite newest day loads an older page to swipe to`() = runTest {
        val today = serviceToday()
        val olderFavorite = today.minusDays(10)
        val settings = FakeSettingsRepository(RuntimeEnvironment.getApplication()).apply {
            toggleFavorite(olderFavorite.toString())
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            settings,
            FakeBauhausApi(),
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to olderFavorite.toString(),
                    "oldest_browsed_date" to today.toString(),
                    "show_favorites_only" to true
                )
            )
        )
        vm.onArchivePageSelected(0)

        vm.jumpToDate(today)

        val state = vm.uiState.value
        assertThat(state.showFavoritesOnly).isFalse()
        assertThat(state.visibleDate).isEqualTo(today)
        assertThat(state.availableDates).containsExactly(today, today.minusDays(1))
    }
}
