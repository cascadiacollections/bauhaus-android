package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.R
import com.cascadiacollections.bauhaus.data.serviceToday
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

/**
 * How far back the pager reaches, and that whatever it reaches survives process
 * death: [BauhausViewModel.MAX_BROWSE_DEPTH_DAYS] bounds jumps, swipes and the
 * restored span alike.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelArchiveDepthTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModelWith(savedState: SavedStateHandle, api: FakeBauhausApi = deepArchive()) = BauhausViewModel(
        RuntimeEnvironment.getApplication(),
        FakeSettingsRepository(RuntimeEnvironment.getApplication()),
        api,
        FakeWallpaperScheduler(),
        savedState
    )

    /** An archive older than the browse depth, so the depth, not the archive, is the limit. */
    private fun deepArchive() = FakeBauhausApi().apply {
        archiveStart = serviceToday().minusDays(BauhausViewModel.MAX_BROWSE_DEPTH_DAYS + 1_000)
    }

    /** Jumps back in steps the per-jump limit allows until [target] is a page. */
    private fun BauhausViewModel.jumpInStepsTo(target: LocalDate) {
        var next = serviceToday()
        while (next.isAfter(target)) {
            next = maxOf(next.minusDays(JUMP_STEP_DAYS), target)
            jumpToDate(next)
        }
    }

    @Test
    fun `a span built by repeated jumps survives process death`() {
        val today = serviceToday()
        val savedState = SavedStateHandle()
        val before = viewModelWith(savedState)
        before.jumpToDate(today.minusDays(700))
        before.jumpToDate(today.minusDays(1_400))
        assertThat(before.uiState.value.availableDates.size).isEqualTo(1_401)

        val after = viewModelWith(savedState)

        assertThat(after.uiState.value.availableDates).isEqualTo(before.uiState.value.availableDates)
        assertThat(after.uiState.value.visibleDate).isEqualTo(today.minusDays(1_400))
    }

    @Test
    fun `a span swiped past the per-jump limit survives process death`() {
        val today = serviceToday()
        val savedState = SavedStateHandle()
        val before = viewModelWith(savedState)
        before.jumpToDate(today.minusDays(730))
        before.onArchivePageSelected(before.uiState.value.availableDates.lastIndex)
        before.onArchivePageSelected(before.uiState.value.availableDates.lastIndex)
        val oldest = before.uiState.value.availableDates.last()
        assertThat(oldest.isBefore(today.minusDays(730))).isTrue()

        val after = viewModelWith(savedState)

        assertThat(after.uiState.value.availableDates).isEqualTo(before.uiState.value.availableDates)
        assertThat(after.uiState.value.visibleDate).isEqualTo(before.uiState.value.visibleDate)
    }

    @Test
    fun `jumps stop at the browse depth`() = runTest {
        val today = serviceToday()
        val limit = today.minusDays(BauhausViewModel.MAX_BROWSE_DEPTH_DAYS)
        val api = deepArchive()
        val vm = viewModelWith(SavedStateHandle(), api)
        val events = mutableListOf<SnackbarEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.snackbarEvent.collect { events.add(it) }
        }
        vm.jumpInStepsTo(limit)
        assertThat(vm.uiState.value.visibleDate).isEqualTo(limit)
        api.archiveRequests.clear()

        vm.jumpToDate(limit.minusDays(1))

        val expected = RuntimeEnvironment.getApplication().getString(R.string.error_archive_jump_too_far)
        assertThat(events.map { it.message }).containsExactly(expected)
        assertThat(api.archiveRequests).containsExactly()
        assertThat(vm.uiState.value.visibleDate).isEqualTo(limit)
    }

    @Test
    fun `swiping stops at the browse depth and the full depth survives process death`() {
        val today = serviceToday()
        val limit = today.minusDays(BauhausViewModel.MAX_BROWSE_DEPTH_DAYS)
        val savedState = SavedStateHandle()
        val before = viewModelWith(savedState)
        before.jumpInStepsTo(limit.plusDays(1))
        assertThat(before.uiState.value.reachedArchiveStart).isFalse()

        before.onArchivePageSelected(before.uiState.value.availableDates.lastIndex)
        before.onArchivePageSelected(before.uiState.value.availableDates.lastIndex)

        assertThat(before.uiState.value.availableDates.last()).isEqualTo(limit)
        assertThat(before.uiState.value.reachedArchiveStart).isTrue()

        val after = viewModelWith(savedState)

        assertThat(after.uiState.value.availableDates).isEqualTo(before.uiState.value.availableDates)
        assertThat(after.uiState.value.visibleDate).isEqualTo(limit)
    }

    private companion object {
        const val JUMP_STEP_DAYS = 700L
    }
}
