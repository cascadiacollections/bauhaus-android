package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.R
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.BauhausHttpException
import com.cascadiacollections.bauhaus.data.ServiceHealth
import com.cascadiacollections.bauhaus.data.serviceToday
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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
 * Between 00:00 UTC and the day's publish the clock's day is not published yet,
 * so the startup fetch moves the newest page back a day ([BauhausViewModel]'s
 * `rebaseToLatest`). That move does not wait for the archive lock. An archive
 * read already in flight then appended days counted from the clock's day,
 * including the one the move had just put at the top: the pager got the same
 * day twice, and Compose's pager threw "Key was already used" on the next swipe
 * (seen on a Pixel 10 at 01:22 UTC).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelRebaseRaceTest {

    private lateinit var fakeApi: FakeBauhausApi
    private lateinit var viewModel: BauhausViewModel
    private val clockDay = serviceToday()
    private val published = clockDay.minusDays(1)
    private val metadataGate = CompletableDeferred<Unit>()
    private val archiveGate = CompletableDeferred<Unit>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        fakeApi = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(title = "Yesterday", publishedDateRaw = published.toString())
            todayMetadataGate = metadataGate
            archiveGate = this@BauhausViewModelRebaseRaceTest.archiveGate
        }
        viewModel = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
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
    fun `an append in flight when the newest day moves back adds no day twice`() {
        // The pager's launch read: page 0 is the last page, so it asks for an older day.
        viewModel.onArchivePageSelected(0)
        metadataGate.complete(Unit)
        archiveGate.complete(Unit)

        val state = viewModel.uiState.value
        assertThat(state.latestDate).isEqualTo(published)
        assertThat(state.availableDates).containsExactly(published, published.minusDays(1))
    }

    @Test
    fun `an append that lands before the newest day moves back leaves an older page to swipe to`() {
        // This time the read finishes first: clock day, then the published day.
        archiveGate.complete(Unit)
        viewModel.onArchivePageSelected(0)
        assertThat(viewModel.uiState.value.availableDates).containsExactly(clockDay, published)

        metadataGate.complete(Unit)

        // The move back drops the clock's day, which leaves the page on screen
        // as the only one. The pager only asks for more when a page settles, so
        // without a new read no swipe could leave it.
        assertThat(viewModel.uiState.value.availableDates).containsExactly(published, published.minusDays(1))
    }

    @Test
    fun `a jump in flight when the newest day moves back adds no day twice`() {
        val target = clockDay.minusDays(3)

        viewModel.jumpToDate(target)
        metadataGate.complete(Unit)
        archiveGate.complete(Unit)

        val state = viewModel.uiState.value
        // The move back also left the top page last for a moment, so the day
        // after the jump target may be read in as well; never a day twice.
        assertThat(state.availableDates.take(3)).containsExactly(published, published.minusDays(1), target)
        assertThat(state.availableDates.distinct()).isEqualTo(state.availableDates)
        assertThat(state.visibleDate).isEqualTo(target)
    }

    @Test
    fun `startup rebase while filtering a single favorite matching the initial day keeps the favorites pager`() =
        runTest {
            val newerDay = clockDay.plusDays(1)
            val favSettings = FakeSettingsRepository(RuntimeEnvironment.getApplication())
            favSettings.toggleFavorite(clockDay.toString())
            val favApi = FakeBauhausApi().apply {
                metadataToReturn = ArtworkMetadata(
                    title = "Newer",
                    artist = "Kandinsky",
                    publishedDateRaw = newerDay.toString()
                )
                dateMetadata[clockDay] = ArtworkMetadata(title = "Favorited Day", artist = "Klee")
            }
            val favVm = BauhausViewModel(
                RuntimeEnvironment.getApplication(),
                favSettings,
                favApi,
                FakeWallpaperScheduler(),
                SavedStateHandle(mapOf("show_favorites_only" to true))
            )

            val state = favVm.uiState.value
            assertThat(state.latestDate).isEqualTo(newerDay)
            assertThat(state.showFavoritesOnly).isTrue()
            assertThat(state.availableDates).containsExactly(clockDay)
            assertThat(state.visibleDate).isEqualTo(clockDay)
            assertThat(state.isFavorite).isTrue()
            assertThat(state.metadata?.title).isEqualTo("Favorited Day")
            assertThat(state.isMetadataLoading).isFalse()
            assertThat(state.metadataLoadFailed).isFalse()
        }

    @Test
    fun `refresh rebase while filtering a single favorite matching the initial day keeps the favorites pager`() {
        val newerDay = clockDay.plusDays(1)
        val favSettings = FakeSettingsRepository(RuntimeEnvironment.getApplication())
        val favApi = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(
                title = "Initial Day",
                artist = "Klee",
                publishedDateRaw = clockDay.toString()
            )
        }
        val favVm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            favSettings,
            favApi,
            FakeWallpaperScheduler(),
            SavedStateHandle()
        )
        favVm.toggleFavorite()
        favVm.toggleFavoritesFilter()
        assertThat(favVm.uiState.value.showFavoritesOnly).isTrue()
        assertThat(favVm.uiState.value.availableDates).containsExactly(clockDay)

        // The service publishes a newer day while the user stays in favorites-only
        // mode on their sole favorite (clockDay) without having browsed the archive.
        favApi.metadataToReturn = ArtworkMetadata(
            title = "Newer",
            artist = "Kandinsky",
            publishedDateRaw = newerDay.toString()
        )
        favVm.refresh()

        val state = favVm.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.showFavoritesOnly).isTrue()
        assertThat(state.availableDates).containsExactly(clockDay)
        assertThat(state.visibleDate).isEqualTo(clockDay)
        assertThat(state.isFavorite).isTrue()
        assertThat(state.metadata?.title).isEqualTo("Initial Day")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }

    @Test
    fun `a stale health report does not regress an already confirmed latest date`() = runTest {
        val confirmedDay = serviceToday()
        val olderStaleDay = confirmedDay.minusDays(2)
        val api = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(
                title = "Confirmed Today",
                artist = "Klee",
                publishedDateRaw = confirmedDay.toString()
            )
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle()
        )
        assertThat(vm.uiState.value.latestDateStatus).isEqualTo(LatestDateStatus.CONFIRMED)
        assertThat(vm.uiState.value.latestDate).isEqualTo(confirmedDay)
        assertThat(vm.uiState.value.visibleDate).isEqualTo(confirmedDay)

        val events = mutableListOf<SnackbarEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.snackbarEvent.collect { events.add(it) }
        }

        // A later refresh hits a 404 while /api/health reports an older stale date.
        api.todayMetadataError = BauhausHttpException(404, "/api/today.json")
        api.healthToReturn = ServiceHealth(
            status = ServiceHealth.STATUS_STALE,
            date = olderStaleDay.toString(),
            staleDays = 2
        )
        vm.refresh()

        val expected = RuntimeEnvironment.getApplication().getString(R.string.error_service_stale)
        assertThat(events.map { it.message }).containsExactly(expected)
        assertThat(vm.uiState.value.latestDate).isEqualTo(confirmedDay)
        assertThat(vm.uiState.value.visibleDate).isEqualTo(confirmedDay)
        assertThat(vm.uiState.value.availableDates).contains(confirmedDay)
    }

    @Test
    fun `forward rebase on an untouched single-page pager clears reachedArchiveStart and loads older days`() {
        val firstDay = serviceToday()
        val secondDay = firstDay.plusDays(1)
        val api = FakeBauhausApi().apply {
            archiveStart = firstDay
            metadataToReturn = ArtworkMetadata(
                title = "First Day",
                artist = "Klee",
                publishedDateRaw = firstDay.toString()
            )
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle()
        )
        vm.onArchivePageSelected(0)
        assertThat(vm.uiState.value.reachedArchiveStart).isTrue()
        assertThat(vm.uiState.value.availableDates).containsExactly(firstDay)

        api.metadataToReturn = ArtworkMetadata(
            title = "Second Day",
            artist = "Kandinsky",
            publishedDateRaw = secondDay.toString()
        )
        vm.refresh()

        assertThat(vm.uiState.value.latestDate).isEqualTo(secondDay)
        assertThat(vm.uiState.value.reachedArchiveStart).isFalse()
        assertThat(vm.uiState.value.availableDates).containsExactly(secondDay, firstDay)
    }

    @Test
    fun `backward rebase after hitting browse depth clears reachedArchiveStart so newly in-range days append`() {
        val depthLimit = clockDay.minusDays(BauhausViewModel.MAX_BROWSE_DEPTH_DAYS)
        val newlyInRange = depthLimit.minusDays(1)
        val gate = CompletableDeferred<Unit>()
        val api = FakeBauhausApi().apply {
            archiveStart = newlyInRange.minusDays(5)
            metadataToReturn = ArtworkMetadata(
                title = "Yesterday",
                artist = "Klee",
                publishedDateRaw = published.toString()
            )
            todayMetadataGate = gate
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to depthLimit.toString(),
                    "oldest_browsed_date" to depthLimit.toString()
                )
            )
        )

        vm.onArchivePageSelected(vm.uiState.value.availableDates.lastIndex)
        assertThat(vm.uiState.value.reachedArchiveStart).isTrue()
        assertThat(vm.uiState.value.availableDates.last()).isEqualTo(depthLimit)

        gate.complete(Unit)

        assertThat(vm.uiState.value.latestDate).isEqualTo(published)
        assertThat(vm.uiState.value.reachedArchiveStart).isFalse()
        assertThat(vm.uiState.value.availableDates.last()).isEqualTo(newlyInRange)
    }
}
