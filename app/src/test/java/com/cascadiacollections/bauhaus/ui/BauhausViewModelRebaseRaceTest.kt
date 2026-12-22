package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.BauhausHttpException
import com.cascadiacollections.bauhaus.data.ServiceHealth
import com.cascadiacollections.bauhaus.data.serviceToday
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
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
    fun `startup rebase onto a newer day after archive append loads metadata for the kept page`() {
        val newerDay = clockDay.plusDays(1)
        fakeApi.metadataToReturn = ArtworkMetadata(title = "Newer", publishedDateRaw = newerDay.toString())
        fakeApi.dateMetadata[clockDay] = ArtworkMetadata(title = "Clock Day", artist = "Klee")

        // The launch archive read completes before startup metadata resolves, so
        // rebasing onto newerDay keeps visibleDate on clockDay.
        archiveGate.complete(Unit)
        viewModel.onArchivePageSelected(0)
        assertThat(viewModel.uiState.value.availableDates).containsExactly(clockDay, published)

        metadataGate.complete(Unit)

        val state = viewModel.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.visibleDate).isEqualTo(clockDay)
        assertThat(state.metadata?.title).isEqualTo("Clock Day")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }

    @Test
    fun `startup rebase onto a newer day on restored multi-page span loads metadata for the kept page`() {
        val newerDay = clockDay.plusDays(1)
        val restoredApi = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(title = "Newer", publishedDateRaw = newerDay.toString())
            dateMetadata[clockDay] = ArtworkMetadata(title = "Restored Day", artist = "Kandinsky")
        }
        val restoredVm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            restoredApi,
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to clockDay.toString(),
                    "oldest_browsed_date" to published.toString()
                )
            )
        )

        val state = restoredVm.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.visibleDate).isEqualTo(clockDay)
        assertThat(state.metadata?.title).isEqualTo("Restored Day")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }

    @Test
    fun `stale health probe rebasing an untouched pager forward loads metadata for the reported day`() {
        val newerDay = clockDay.plusDays(1)
        val staleApi = FakeBauhausApi().apply {
            todayMetadataError = BauhausHttpException(404, "/api/today.json")
            healthToReturn = ServiceHealth(status = ServiceHealth.STATUS_STALE, date = newerDay.toString())
            dateMetadata[newerDay] = ArtworkMetadata(title = "Health Day", artist = "Albers")
        }
        val staleVm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            staleApi,
            FakeWallpaperScheduler(),
            SavedStateHandle()
        )

        val state = staleVm.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.visibleDate).isEqualTo(newerDay)
        assertThat(state.metadata?.title).isEqualTo("Health Day")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }

    @Test
    fun `returning to an unconfirmed anchor page that rebases forward loads metadata for the kept page`() {
        val newerDay = clockDay.plusDays(1)
        val offlineApi = FakeBauhausApi().apply {
            throwIOException = true
            dateMetadata[clockDay] = ArtworkMetadata(title = "Clock Day", artist = "Klee")
            dateMetadata[published] = ArtworkMetadata(title = "Yesterday", artist = "Albers")
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            offlineApi,
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to clockDay.toString(),
                    "oldest_browsed_date" to published.toString()
                )
            )
        )
        assertThat(vm.uiState.value.visibleDate).isEqualTo(clockDay)
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()

        // Network returns and the service has moved to newerDay; swiping away
        // and back to clockDay calls loadMetadataForDate(clockDay) while
        // latestDateStatus is still UNCONFIRMED, rebasing forward while keeping
        // visibleDate on clockDay.
        offlineApi.throwIOException = false
        offlineApi.metadataToReturn = ArtworkMetadata(
            title = "Newer",
            artist = "Kandinsky",
            publishedDateRaw = newerDay.toString()
        )
        vm.onArchivePageSelected(1)
        assertThat(vm.uiState.value.visibleDate).isEqualTo(published)

        vm.onArchivePageSelected(0)

        val state = vm.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.visibleDate).isEqualTo(clockDay)
        assertThat(state.metadata?.title).isEqualTo("Clock Day")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }
}
