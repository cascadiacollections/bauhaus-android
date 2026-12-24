package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.BauhausApi
import com.cascadiacollections.bauhaus.data.BauhausHttpException
import com.cascadiacollections.bauhaus.data.ServiceHealth
import com.cascadiacollections.bauhaus.data.serviceToday
import java.time.Duration
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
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
 * Which day the newest artwork belongs to, and that "Set Now" stamps that
 * day rather than the clock's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelPublishedDayTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var fakeApi: FakeBauhausApi
    private lateinit var fakeSettings: FakeSettingsRepository
    private lateinit var fakeScheduler: FakeWallpaperScheduler
    private lateinit var viewModel: BauhausViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeApi = FakeBauhausApi()
        fakeSettings = FakeSettingsRepository(RuntimeEnvironment.getApplication())
        fakeScheduler = FakeWallpaperScheduler()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        viewModel = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            fakeSettings,
            fakeApi,
            fakeScheduler,
            SavedStateHandle()
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /**
     * Waits for [BauhausViewModel.setWallpaperNow] to finish.
     *
     * Its tail — storing the widget artwork on `Dispatchers.IO` and refreshing
     * the widget — runs on a real thread after everything these tests assert.
     * Returning before it settles lets that work outlive the test: it resumes
     * during teardown or a later test, and anything it throws is charged to the
     * next `runTest` in the sandbox as `UncaughtExceptionsBeforeTest`.
     */
    private suspend fun awaitSetNow(vm: BauhausViewModel) {
        vm.uiState.first { !it.isSettingWallpaper }
    }

    private fun viewModelWith(savedState: SavedStateHandle, api: FakeBauhausApi = FakeBauhausApi()) = BauhausViewModel(
        RuntimeEnvironment.getApplication(),
        FakeSettingsRepository(RuntimeEnvironment.getApplication()),
        api,
        FakeWallpaperScheduler(),
        savedState
    )

    @Test
    fun `init does not mistake the artwork's own date for the publish date`() {
        // Shaped after the live /api/today.json: `date` is the Met object date.
        val published = serviceToday().minusDays(1)
        val api = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(
                title = "Pre-publish",
                date = "ca. 1750",
                generatedAt = "${published}T05:27:53.363896+00:00"
            )
        }

        val vm = viewModelWith(SavedStateHandle(), api)

        assertThat(vm.uiState.value.latestDate).isEqualTo(published)
        assertThat(vm.uiState.value.latestDateStatus).isEqualTo(LatestDateStatus.CONFIRMED)
        assertThat(vm.uiState.value.metadata?.title).isEqualTo("Pre-publish")
    }

    @Test
    fun `the newest date stays unconfirmed when the service cannot be asked`() {
        val api = FakeBauhausApi().apply { throwIOException = true }

        val vm = viewModelWith(SavedStateHandle(), api)

        assertThat(vm.uiState.value.latestDateStatus).isEqualTo(LatestDateStatus.UNCONFIRMED)
    }

    @Test
    fun `Set Now stamps the day the service published, not the clock's day`() = runTest {
        // Before the day's publish the newest artwork is yesterday's. Stamping the
        // clock's day would make the worker skip the run after publishing.
        val published = serviceToday().minusDays(1)
        val api = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(publishedDateRaw = published.toString())
        }
        val settings = FakeSettingsRepository(RuntimeEnvironment.getApplication())
        val setter = RecordingWallpaperSetter()
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            settings,
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle(),
            setter
        )

        vm.setWallpaperNow()
        awaitSetNow(vm)

        assertThat(setter.calls).isEqualTo(1)
        assertThat(api.imageDates).containsExactly(published)
        assertThat(vm.uiState.value.lastUpdated).isEqualTo(published.toString())
    }

    @Test
    fun `Set Now on an unconfirmed newest page asks the service which day it is`() = runTest {
        val published = serviceToday().minusDays(1)
        val api = FakeBauhausApi().apply { throwIOException = true }
        val setter = RecordingWallpaperSetter()
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle(),
            setter
        )
        api.throwIOException = false
        api.metadataToReturn = ArtworkMetadata(publishedDateRaw = published.toString())

        vm.setWallpaperNow()
        awaitSetNow(vm)

        assertThat(api.imageDates).containsExactly(published)
        assertThat(vm.uiState.value.lastUpdated).isEqualTo(published.toString())
    }

    @Test
    fun `Set Now after a failed startup publishes the fetched metadata and clears failure state`() = runTest {
        val today = serviceToday()
        val api = FakeBauhausApi().apply { throwIOException = true }
        val setter = RecordingWallpaperSetter()
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle(),
            setter
        )
        assertThat(vm.uiState.value.metadata).isNull()
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()

        api.throwIOException = false
        api.metadataToReturn = ArtworkMetadata(
            title = "Recovered Today",
            artist = "Klee",
            publishedDateRaw = today.toString()
        )

        vm.setWallpaperNow()
        awaitSetNow(vm)

        val state = vm.uiState.value
        assertThat(state.latestDateStatus).isEqualTo(LatestDateStatus.CONFIRMED)
        assertThat(state.metadata?.title).isEqualTo("Recovered Today")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }

    @Test
    fun `Set Now ignores duplicate calls while an update is already in flight`() = runTest {
        val gate = CompletableDeferred<Unit>()
        fakeApi.imageGate = gate
        val setter = RecordingWallpaperSetter()
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            fakeApi,
            FakeWallpaperScheduler(),
            SavedStateHandle(),
            setter
        )

        vm.setWallpaperNow()
        assertThat(vm.uiState.value.isSettingWallpaper).isTrue()

        vm.setWallpaperNow()
        assertThat(fakeApi.todayImageCalls).isEqualTo(1)

        gate.complete(Unit)
        awaitSetNow(vm)
        assertThat(setter.calls).isEqualTo(1)
    }

    @Test
    fun `a stale service forward rebase on an untouched screen loads the reported day's metadata`() {
        val reportedDay = serviceToday().plusDays(1)
        val api = FakeBauhausApi().apply {
            todayMetadataError = BauhausHttpException(404, "/api/today.json")
            healthToReturn = ServiceHealth(
                status = ServiceHealth.STATUS_STALE,
                date = reportedDay.toString(),
                staleDays = 1
            )
            dateMetadata[reportedDay] = ArtworkMetadata(title = "Reported Day", artist = "Archive")
        }

        val vm = viewModelWith(SavedStateHandle(), api)

        val state = vm.uiState.value
        assertThat(state.latestDate).isEqualTo(reportedDay)
        assertThat(state.visibleDate).isEqualTo(reportedDay)
        assertThat(state.metadata?.title).isEqualTo("Reported Day")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }

    @Test
    fun `Set Now stamps nothing when the service names no day`() = runTest {
        val setter = RecordingWallpaperSetter()
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            fakeSettings,
            fakeApi,
            fakeScheduler,
            SavedStateHandle(),
            setter
        )

        vm.setWallpaperNow()
        awaitSetNow(vm)

        assertThat(setter.calls).isEqualTo(1)
        assertThat(fakeApi.todayImageCalls).isEqualTo(1)
        assertThat(vm.uiState.value.lastUpdated).isNull()
    }

    @Test
    fun `a restore before the day is published drops the unpublished day from the pager`() {
        // The process died while browsing and is restored between 00:00 UTC and
        // the day's publish. The pager is rebuilt down from the clock's day, which
        // the service has not published. When the service names yesterday, that
        // page must go: it can only 404, and Coil keeps the 404 under the day's
        // immutable cache key, so the page stayed blank even after publishing.
        val today = serviceToday()
        val published = today.minusDays(1)
        val api = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(title = "Yesterday", publishedDateRaw = published.toString())
        }
        val vm = viewModelWith(
            SavedStateHandle(
                mapOf(
                    "visible_date" to today.minusDays(2).toString(),
                    "oldest_browsed_date" to today.minusDays(3).toString()
                )
            ),
            api
        )

        assertThat(vm.uiState.value.latestDate).isEqualTo(published)
        assertThat(vm.uiState.value.availableDates).containsExactly(
            published,
            today.minusDays(2),
            today.minusDays(3)
        )
        assertThat(vm.uiState.value.visibleDate).isEqualTo(today.minusDays(2))
    }

    @Test
    fun `a restored page on the unpublished day moves to the newest published one`() {
        val today = serviceToday()
        val published = today.minusDays(1)
        val api = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(title = "Yesterday", publishedDateRaw = published.toString())
        }
        val vm = viewModelWith(
            SavedStateHandle(
                mapOf(
                    "visible_date" to today.toString(),
                    "oldest_browsed_date" to today.minusDays(2).toString()
                )
            ),
            api
        )

        assertThat(vm.uiState.value.availableDates).containsExactly(published, today.minusDays(2))
        assertThat(vm.uiState.value.visibleDate).isEqualTo(published)
        assertThat(vm.uiState.value.metadata?.title).isEqualTo("Yesterday")
    }

    @Test
    fun `sharing the newest confirmed artwork links its own date, not today`() = runTest {
        // /api/today changes daily. A link to it shows tomorrow's artwork beside
        // today's title and artist in the shared text.
        val published = serviceToday().minusDays(1)
        val api = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(
                title = "Water Lilies",
                artist = "Monet",
                publishedDateRaw = published.toString()
            )
        }
        val vm = viewModelWith(SavedStateHandle(), api)
        val events = mutableListOf<ShareArtworkEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.shareArtworkEvent.collect { events.add(it) }
        }

        vm.shareCurrentArtwork()

        assertThat(events).hasSize(1)
        assertThat(events[0].uri.toString()).isEqualTo("${BauhausApi.BASE_URL}/api/$published")
        assertThat(events[0].text).isEqualTo("Water Lilies — Monet\n${BauhausApi.BASE_URL}/api/$published")
    }

    // ── a newer day found on refresh ────────────────────────────────────────

    /**
     * A view model whose service has published [published], with the user having
     * paged once into the archive and come back to the newest page.
     */
    private fun browsedViewModel(published: LocalDate, api: FakeBauhausApi): BauhausViewModel {
        api.metadataToReturn = ArtworkMetadata(title = "Newest", publishedDateRaw = published.toString())
        val vm = viewModelWith(SavedStateHandle(), api)
        // Reaching the last page appends the next older day each time.
        vm.onArchivePageSelected(0)
        vm.onArchivePageSelected(1)
        vm.onArchivePageSelected(0)
        assertThat(vm.uiState.value.availableDates)
            .containsExactly(published, published.minusDays(1), published.minusDays(2))
        assertThat(vm.uiState.value.visibleDate).isEqualTo(published)
        return vm
    }

    @Test
    fun `a newer day found on refresh after browsing gets a page without moving the visible one`() {
        val today = serviceToday()
        val api = FakeBauhausApi()
        val vm = browsedViewModel(today.minusDays(2), api)

        api.metadataToReturn = ArtworkMetadata(title = "Next day", publishedDateRaw = today.minusDays(1).toString())
        vm.refresh()

        val state = vm.uiState.value
        assertThat(state.latestDate).isEqualTo(today.minusDays(1))
        assertThat(state.availableDates).containsExactly(
            today.minusDays(1),
            today.minusDays(2),
            today.minusDays(3),
            today.minusDays(4)
        )
        // Kept by day, not by index: the page on screen is now at index 1.
        assertThat(state.visibleDate).isEqualTo(today.minusDays(2))
        assertThat(state.metadata?.title).isEqualTo("Newest")
        assertThat(state.availableDates.indexOf(state.visibleDate)).isEqualTo(1)
    }

    @Test
    fun `a jump of several days fills in the published days between`() {
        val today = serviceToday()
        val api = FakeBauhausApi().apply { missingDates += today.minusDays(3) }
        val vm = browsedViewModel(today.minusDays(5), api)

        api.metadataToReturn = ArtworkMetadata(publishedDateRaw = today.minusDays(1).toString())
        vm.refresh()

        // today-3 was never published, so it gets no page that could only 404.
        assertThat(vm.uiState.value.availableDates).containsExactly(
            today.minusDays(1),
            today.minusDays(2),
            today.minusDays(4),
            today.minusDays(5),
            today.minusDays(6),
            today.minusDays(7)
        )
        assertThat(vm.uiState.value.visibleDate).isEqualTo(today.minusDays(5))
    }

    @Test
    fun `a newer day found while filtered to favorites appears when the filter is lifted`() {
        val today = serviceToday()
        val api = FakeBauhausApi()
        val vm = browsedViewModel(today.minusDays(2), api)
        vm.toggleFavorite()
        vm.toggleFavoritesFilter()
        assertThat(vm.uiState.value.availableDates).containsExactly(today.minusDays(2))

        api.metadataToReturn = ArtworkMetadata(publishedDateRaw = today.minusDays(1).toString())
        vm.refresh()
        assertThat(vm.uiState.value.availableDates).containsExactly(today.minusDays(2))

        vm.toggleFavoritesFilter()
        assertThat(vm.uiState.value.availableDates).containsExactly(
            today.minusDays(1),
            today.minusDays(2),
            today.minusDays(3),
            today.minusDays(4)
        )
        assertThat(vm.uiState.value.visibleDate).isEqualTo(today.minusDays(2))
    }

    @Test
    fun `startup forward rebase on a restored browsed screen loads the kept visible page's metadata`() {
        val today = serviceToday()
        val older = today.minusDays(1)
        val newerDay = today.plusDays(1)
        val api = FakeBauhausApi().apply {
            metadataToReturn = ArtworkMetadata(
                title = "Tomorrow",
                artist = "Kandinsky",
                publishedDateRaw = newerDay.toString()
            )
            dateMetadata[today] = ArtworkMetadata(title = "Today Archive", artist = "Klee")
        }

        val vm = viewModelWith(
            SavedStateHandle(
                mapOf(
                    "visible_date" to today.toString(),
                    "oldest_browsed_date" to older.toString()
                )
            ),
            api
        )

        val state = vm.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.visibleDate).isEqualTo(today)
        assertThat(state.metadata?.title).isEqualTo("Today Archive")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }

    @Test
    fun `returning to an unconfirmed newest page that forward-rebases loads that page's metadata`() {
        val today = serviceToday()
        val older = today.minusDays(1)
        val newerDay = today.plusDays(1)
        val api = FakeBauhausApi().apply {
            throwIOException = true
            dateMetadata[older] = ArtworkMetadata(title = "Older", artist = "Archive")
            dateMetadata[today] = ArtworkMetadata(title = "Today Archive", artist = "Klee")
        }
        val vm = viewModelWith(
            SavedStateHandle(
                mapOf(
                    "visible_date" to older.toString(),
                    "oldest_browsed_date" to older.toString()
                )
            ),
            api
        )
        assertThat(vm.uiState.value.latestDateStatus).isEqualTo(LatestDateStatus.UNCONFIRMED)

        api.throwIOException = false
        api.metadataToReturn = ArtworkMetadata(
            title = "Tomorrow",
            artist = "Kandinsky",
            publishedDateRaw = newerDay.toString()
        )

        vm.onArchivePageSelected(0)

        val state = vm.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.visibleDate).isEqualTo(today)
        assertThat(state.metadata?.title).isEqualTo("Today Archive")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }

    @Test
    fun `Set Now after a failed startup that forward-rebases loads the kept visible page's metadata`() = runTest {
        val today = serviceToday()
        val older = today.minusDays(1)
        val newerDay = today.plusDays(1)
        val api = FakeBauhausApi().apply {
            throwIOException = true
            dateMetadata[today] = ArtworkMetadata(title = "Today Archive", artist = "Klee")
        }
        val setter = RecordingWallpaperSetter()
        val vm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            api,
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to today.toString(),
                    "oldest_browsed_date" to older.toString()
                )
            ),
            setter
        )
        assertThat(vm.uiState.value.metadata).isNull()
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()

        api.throwIOException = false
        api.metadataToReturn = ArtworkMetadata(
            title = "Tomorrow",
            artist = "Kandinsky",
            publishedDateRaw = newerDay.toString()
        )

        vm.setWallpaperNow()
        awaitSetNow(vm)

        val state = vm.uiState.value
        assertThat(state.latestDate).isEqualTo(newerDay)
        assertThat(state.visibleDate).isEqualTo(today)
        assertThat(state.metadata?.title).isEqualTo("Today Archive")
        assertThat(state.isMetadataLoading).isFalse()
        assertThat(state.metadataLoadFailed).isFalse()
    }
}
