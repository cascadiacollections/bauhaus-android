package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.serviceToday
import java.io.IOException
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
 * Pull-to-refresh runs asynchronously while the user can swipe to another page
 * or while the service advances to a newer day. Its completion and failure paths
 * must only touch loading/failure flags for the page they resolved, and must
 * fetch the visible page's own metadata when rebasing leaves it empty.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelRefreshTest {

    private lateinit var fakeApi: FakeBauhausApi
    private lateinit var viewModel: BauhausViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        fakeApi = FakeBauhausApi()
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
    fun `a refresh that settles after swiping away does not clear another page's loading state`() {
        val today = viewModel.uiState.value.visibleDate
        val older = today.minusDays(1)
        viewModel.onArchivePageSelected(0)

        val refreshGate = CompletableDeferred<Unit>()
        val olderGate = CompletableDeferred<Unit>()
        fakeApi.todayMetadataGate = refreshGate
        fakeApi.dateMetadataGates[older] = olderGate

        viewModel.refresh()
        assertThat(viewModel.uiState.value.isRefreshing).isTrue()

        // Swipe to an uncached archive page whose own metadata load is in flight.
        viewModel.onArchivePageSelected(1)
        assertThat(viewModel.uiState.value.visibleDate).isEqualTo(older)
        assertThat(viewModel.uiState.value.isMetadataLoading).isTrue()

        // Today's refresh settles while the archive page is still loading.
        fakeApi.todayMetadataGate = null
        refreshGate.complete(Unit)

        assertThat(viewModel.uiState.value.isRefreshing).isFalse()
        assertThat(viewModel.uiState.value.visibleDate).isEqualTo(older)
        assertThat(viewModel.uiState.value.metadata).isNull()
        assertThat(viewModel.uiState.value.isMetadataLoading).isTrue()
        assertThat(viewModel.uiState.value.metadataLoadFailed).isFalse()

        olderGate.complete(Unit)
    }

    @Test
    fun `a failed refresh after swiping away does not mark another page as failed`() {
        val today = viewModel.uiState.value.visibleDate
        val older = today.minusDays(1)
        val olderMetadata = ArtworkMetadata(title = "Older", artist = "Archive")
        fakeApi.dateMetadata[older] = olderMetadata
        viewModel.onArchivePageSelected(0)

        val refreshGate = CompletableDeferred<Unit>()
        fakeApi.todayMetadataGate = refreshGate

        viewModel.refresh()
        viewModel.onArchivePageSelected(1)
        assertThat(viewModel.uiState.value.visibleDate).isEqualTo(older)
        assertThat(viewModel.uiState.value.metadata).isEqualTo(olderMetadata)
        assertThat(viewModel.uiState.value.metadataLoadFailed).isFalse()

        fakeApi.todayMetadataError = IOException("Offline")
        fakeApi.todayMetadataGate = null
        refreshGate.complete(Unit)

        assertThat(viewModel.uiState.value.isRefreshing).isFalse()
        assertThat(viewModel.uiState.value.visibleDate).isEqualTo(older)
        assertThat(viewModel.uiState.value.metadata).isEqualTo(olderMetadata)
        assertThat(viewModel.uiState.value.metadataLoadFailed).isFalse()
    }

    @Test
    fun `a refresh that discovers a newer day loads metadata for a kept visible page with none`() {
        val today = serviceToday()
        val older = today.minusDays(1)
        val offlineApi = FakeBauhausApi().apply {
            throwIOException = true
            dateMetadata[today] = ArtworkMetadata(title = "Today Archive", artist = "Klee")
        }
        val offlineVm = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            FakeSettingsRepository(RuntimeEnvironment.getApplication()),
            offlineApi,
            FakeWallpaperScheduler(),
            SavedStateHandle(
                mapOf(
                    "visible_date" to today.toString(),
                    "oldest_browsed_date" to older.toString()
                )
            )
        )
        assertThat(offlineVm.uiState.value.visibleDate).isEqualTo(today)
        assertThat(offlineVm.uiState.value.metadata).isNull()
        assertThat(offlineVm.uiState.value.metadataLoadFailed).isTrue()

        // Service now has a newer day while the user had already browsed,
        // so rebasing adds the newer day and keeps visibleDate on today.
        val newerDay = today.plusDays(1)
        offlineApi.throwIOException = false
        offlineApi.metadataToReturn = ArtworkMetadata(
            title = "Tomorrow",
            artist = "Kandinsky",
            publishedDateRaw = newerDay.toString()
        )

        offlineVm.refresh()

        assertThat(offlineVm.uiState.value.isRefreshing).isFalse()
        assertThat(offlineVm.uiState.value.latestDate).isEqualTo(newerDay)
        assertThat(offlineVm.uiState.value.visibleDate).isEqualTo(today)
        assertThat(offlineVm.uiState.value.metadata?.title).isEqualTo("Today Archive")
        assertThat(offlineVm.uiState.value.isMetadataLoading).isFalse()
        assertThat(offlineVm.uiState.value.metadataLoadFailed).isFalse()
    }
}
