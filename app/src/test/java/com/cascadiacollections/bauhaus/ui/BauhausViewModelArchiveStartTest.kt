package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import com.cascadiacollections.bauhaus.data.ARCHIVE_START
import com.cascadiacollections.bauhaus.data.serviceToday
import java.time.Duration
import java.time.LocalDate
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
 * The date picker's lower bound comes from `/api/archive`'s `oldest`, read from
 * the page the pager reads anyway, and falls back to [ARCHIVE_START] whenever
 * that value is missing, unbelievable or unreachable.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelArchiveStartTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var fakeApi: FakeBauhausApi
    private lateinit var viewModel: BauhausViewModel

    /** A start the live archive could report: before the fallback, after the floor. */
    private val reportedStart = LocalDate.of(2026, 11, 1)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeApi = FakeBauhausApi()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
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

    private val state get() = viewModel.uiState.value

    @Test
    fun `before any archive read the picker uses the fallback start`() {
        assertThat(state.archiveStart).isEqualTo(ARCHIVE_START)
        assertThat(state.pickableDates.first).isEqualTo(ARCHIVE_START)
        assertThat(fakeApi.archiveRequests).isEmpty()
    }

    @Test
    fun `opening the picker reads the start the service reports`() {
        fakeApi.archiveOldest = reportedStart.toString()

        viewModel.loadArchiveStart()

        assertThat(state.archiveStart).isEqualTo(reportedStart)
        assertThat(state.pickableDates).isEqualTo(DateSpan(reportedStart, state.latestDate))
        assertThat(fakeApi.archiveRequests).containsExactly(serviceToday())
    }

    @Test
    fun `the pager's launch read supplies the start, so opening the picker costs nothing`() {
        fakeApi.archiveOldest = reportedStart.toString()

        // What the screen does on launch: the only page is the last one.
        viewModel.onArchivePageSelected(0)
        assertThat(state.archiveStart).isEqualTo(reportedStart)
        viewModel.loadArchiveStart()
        viewModel.loadArchiveStart()

        assertThat(fakeApi.archiveRequests).hasSize(1)
    }

    @Test
    fun `the page the picker read is kept for the pager`() {
        fakeApi.archiveOldest = reportedStart.toString()
        viewModel.loadArchiveStart()

        viewModel.onArchivePageSelected(0)

        assertThat(state.availableDates).hasSize(2)
        assertThat(fakeApi.archiveRequests).hasSize(1)
    }

    @Test
    fun `a missing, malformed or future start keeps the fallback`() {
        val today = serviceToday()
        val refused = listOf(
            null,
            "",
            "2026-11-9",
            "2026-11-31",
            "11/01/2026",
            today.plusDays(1).toString(),
            "2000-01-01"
        )
        for (oldest in refused) {
            fakeApi.archiveOldest = oldest
            val vm = BauhausViewModel(
                RuntimeEnvironment.getApplication(),
                FakeSettingsRepository(RuntimeEnvironment.getApplication()),
                fakeApi,
                FakeWallpaperScheduler(),
                SavedStateHandle()
            )

            vm.loadArchiveStart()

            assertThat(vm.uiState.value.archiveStart, "oldest=$oldest").isEqualTo(ARCHIVE_START)
            assertThat(vm.uiState.value.pickableDates.first, "oldest=$oldest").isEqualTo(ARCHIVE_START)
        }
    }

    @Test
    fun `offline, the fallback stands, nothing is shown, and the next open tries again`() = runTest {
        val events = mutableListOf<SnackbarEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.snackbarEvent.collect { events.add(it) }
        }
        fakeApi.archiveOldest = reportedStart.toString()
        fakeApi.throwIOException = true

        viewModel.loadArchiveStart()

        assertThat(state.archiveStart).isEqualTo(ARCHIVE_START)
        assertThat(events).isEmpty()

        fakeApi.throwIOException = false
        viewModel.loadArchiveStart()

        assertThat(state.archiveStart).isEqualTo(reportedStart)
        assertThat(fakeApi.archiveRequests).hasSize(2)
    }

    @Test
    fun `an unexpected failure is silent too`() = runTest {
        val events = mutableListOf<SnackbarEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.snackbarEvent.collect { events.add(it) }
        }
        fakeApi.shouldThrow = true

        viewModel.loadArchiveStart()

        assertThat(state.archiveStart).isEqualTo(ARCHIVE_START)
        assertThat(events).isEmpty()
    }

    @Test
    fun `a start reported by a jump's read reaches the picker`() {
        fakeApi.archiveOldest = reportedStart.toString()

        viewModel.jumpToDate(serviceToday().minusDays(3))

        assertThat(state.archiveStart).isEqualTo(reportedStart)
    }
}
