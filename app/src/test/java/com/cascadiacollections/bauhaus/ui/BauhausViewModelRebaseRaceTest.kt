package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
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
    fun `a jump in flight to a day dropped by a backward rebase keeps visibleDate in availableDates`() {
        val stalePublished = clockDay.minusDays(2)
        val jumpedDay = clockDay.minusDays(1)
        val staleMetadataGate = CompletableDeferred<Unit>()
        val staleArchiveGate = CompletableDeferred<Unit>()
        val api = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(title = "Stale", publishedDateRaw = stalePublished.toString())
            todayMetadataGate = staleMetadataGate
            archiveGate = staleArchiveGate
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle()
        )

        vm.jumpToDate(jumpedDay)
        staleMetadataGate.complete(Unit)
        staleArchiveGate.complete(Unit)

        val state = vm.uiState.value
        assertThat(state.latestDate).isEqualTo(stalePublished)
        assertThat(state.availableDates).contains(state.visibleDate)
        assertThat(state.visibleDate).isEqualTo(stalePublished)
    }

    @Test
    fun `selecting an unconfirmed newest page that rebases forward loads its own archive metadata`() {
        val older = clockDay.minusDays(1)
        val newerDay = clockDay.plusDays(1)
        val api = FakeBauhausApi().apply {
            throwIOException = true
            dateMetadata[clockDay] = ArtworkMetadata(title = "Clock Day Archive", artist = "Klee")
        }
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to older.toString(),
                    "oldest_browsed_date" to older.toString()
                )
            )
        )
        assertThat(vm.uiState.value.visibleDate).isEqualTo(older)
        assertThat(vm.uiState.value.latestDateStatus).isEqualTo(LatestDateStatus.UNCONFIRMED)

        // Network returns and the service has already moved on to a newer day;
        // selecting clockDay triggers /api/today.json, which rebases forward
        // while keeping visibleDate on clockDay.
        api.throwIOException = false
        api.metadataToReturn = ArtworkMetadata(
            title = "Tomorrow",
            artist = "Kandinsky",
            publishedDateRaw = newerDay.toString()
        )

        vm.onArchivePageSelected(0)

        val state = vm.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.visibleDate).isEqualTo(clockDay)
        assertThat(state.metadata?.title).isEqualTo("Clock Day Archive")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }
}
