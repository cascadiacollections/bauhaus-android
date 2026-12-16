package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.serviceToday
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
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
 * Coming back to the app retries a failed load (bauhaus-tv#11 parity), and the
 * service's publish day is only believed when it is a real four-digit-year day.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelResumeTest {

    private lateinit var api: FakeBauhausApi

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        api = FakeBauhausApi()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** A lifecycle owner that is not an activity, so its stop is never a configuration change. */
    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    private fun BauhausViewModel.leaveAndReturn() {
        retryOnReturn.onStop(owner)
        retryOnReturn.onStart(owner)
    }

    private fun newViewModel(savedState: SavedStateHandle = SavedStateHandle()) = BauhausViewModel(
        RuntimeEnvironment.getApplication(),
        FakeSettingsRepository(RuntimeEnvironment.getApplication()),
        api,
        FakeWallpaperScheduler(),
        savedState
    )

    @Test
    fun `returning after an offline launch loads the artwork and reloads its image`() {
        api.throwIOException = true
        val vm = newViewModel()
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()

        api.throwIOException = false
        vm.leaveAndReturn()

        val state = vm.uiState.value
        assertThat(state.metadata).isEqualTo(FakeBauhausApi.DEFAULT_METADATA)
        assertThat(state.metadataLoadFailed).isFalse()
        // The failed image is keyed by revision; a new revision is a new request.
        assertThat(state.imageRevision).isEqualTo(1)
    }

    @Test
    fun `a failed archive page is retried for its own day`() {
        val day = serviceToday().minusDays(2)
        val restored = SavedStateHandle(
            mapOf("visible_date" to day.toString(), "oldest_browsed_date" to day.toString())
        )
        api.throwIOException = true
        val vm = newViewModel(restored)
        assertThat(vm.uiState.value.visibleDate).isEqualTo(day)
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()

        api.throwIOException = false
        vm.leaveAndReturn()

        assertThat(api.fetchedMetadataDates).containsExactly(day, day)
        assertThat(vm.uiState.value.metadata?.title).isEqualTo("Date $day")
        assertThat(vm.uiState.value.metadataLoadFailed).isFalse()
    }

    @Test
    fun `returning to a loaded page asks the service nothing`() {
        val vm = newViewModel()
        val calls = api.todayMetadataCalls

        vm.leaveAndReturn()

        assertThat(api.todayMetadataCalls).isEqualTo(calls)
        assertThat(vm.uiState.value.imageRevision).isEqualTo(0)
    }

    @Test
    fun `a start that is not a return, such as a rotation, does not retry`() {
        api.throwIOException = true
        val vm = newViewModel()
        val calls = api.todayMetadataCalls
        api.throwIOException = false

        vm.retryOnReturn.onStart(owner)

        assertThat(api.todayMetadataCalls).isEqualTo(calls)
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()
    }

    @Test
    fun `a configuration change is not leaving the app`() {
        api.throwIOException = true
        val vm = newViewModel()
        val calls = api.todayMetadataCalls
        api.throwIOException = false
        val rotating = mockk<ComponentActivity> { every { isChangingConfigurations } returns true }

        vm.retryOnReturn.onStop(rotating)
        vm.retryOnReturn.onStart(owner)

        assertThat(api.todayMetadataCalls).isEqualTo(calls)
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()
    }

    @Test
    fun `returning while still offline keeps the failure and the next return tries again`() {
        api.throwIOException = true
        val vm = newViewModel()

        vm.leaveAndReturn()
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()
        assertThat(vm.uiState.value.metadata).isNull()

        // The failed retry did not arm the refresh cooldown.
        api.throwIOException = false
        vm.leaveAndReturn()
        assertThat(vm.uiState.value.metadataLoadFailed).isFalse()
    }

    @Test
    fun `a publish day with a signed year does not move browsing`() {
        val today = serviceToday()
        api.metadataToReturn = ArtworkMetadata(
            title = "Junk",
            publishedDateRaw = "+12026-12-16",
            generatedAt = "+12026-12-16T04:00:00Z"
        )

        val vm = newViewModel()

        assertThat(vm.uiState.value.latestDate).isEqualTo(today)
        assertThat(vm.uiState.value.availableDates).containsExactly(today)
    }
}
