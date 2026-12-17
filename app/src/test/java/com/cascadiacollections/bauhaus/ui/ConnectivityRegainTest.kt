package com.cascadiacollections.bauhaus.ui

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowSystemClock

/**
 * The connection coming back while the app is on screen retries a load that
 * failed offline. On a Pixel 10 (Android 17) "Couldn't load artwork details"
 * otherwise stayed up with Wi-Fi back for as long as anyone looked at it:
 * only pull-to-refresh, or leaving and coming back, cleared it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ConnectivityRegainTest {

    private lateinit var api: FakeBauhausApi
    private lateinit var connectivityManager: ConnectivityManager

    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        api = FakeBauhausApi()
        connectivityManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        // Offline: no default network.
        shadowOf(connectivityManager).setActiveNetworkInfo(null)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newViewModel() = BauhausViewModel(
        RuntimeEnvironment.getApplication(),
        FakeSettingsRepository(RuntimeEnvironment.getApplication()),
        api,
        FakeWallpaperScheduler(),
        SavedStateHandle()
    )

    private fun capabilities(validated: Boolean): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { caps ->
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (validated) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }

    private fun registeredCallback() = shadowOf(connectivityManager).networkCallbacks.single()

    @Test
    fun `a failed launch loads once the connection is back, with the app still on screen`() {
        api.throwIOException = true
        val vm = newViewModel()
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()
        val regain = ConnectivityRegain(connectivityManager, vm.retryOnReturn::onConnectionRegained)
        regain.onStart(owner)

        api.throwIOException = false
        val network = ShadowNetwork.newInstance(1)
        // Wi-Fi associates before it is validated; only validation counts.
        registeredCallback().onCapabilitiesChanged(network, capabilities(validated = false))
        assertThat(vm.uiState.value.metadataLoadFailed).isTrue()
        registeredCallback().onCapabilitiesChanged(network, capabilities(validated = true))

        val state = vm.uiState.value
        assertThat(state.metadataLoadFailed).isFalse()
        assertThat(state.metadata).isEqualTo(FakeBauhausApi.DEFAULT_METADATA)
        assertThat(state.imageRevision).isEqualTo(1)
    }

    @Test
    fun `after an offline launch the pager can page back once a load succeeds`() {
        api.throwIOException = true
        val vm = newViewModel()
        // The pager's launch read for an older day fails too.
        vm.onArchivePageSelected(0)
        val today = vm.uiState.value.visibleDate
        assertThat(vm.uiState.value.availableDates).hasSize(1)

        api.throwIOException = false
        vm.retryOnReturn.onConnectionRegained()

        // One page is all the pager had, so it could not settle on a new last
        // page and ask again: every swipe went nowhere until a restart.
        assertThat(vm.uiState.value.availableDates).isEqualTo(listOf(today, today.minusDays(1)))
    }

    @Test
    fun `listens only while started`() {
        val regain = ConnectivityRegain(connectivityManager) {}

        regain.onStart(owner)
        assertThat(shadowOf(connectivityManager).networkCallbacks).hasSize(1)

        regain.onStop(owner)
        assertThat(shadowOf(connectivityManager).networkCallbacks).isEmpty()
    }

    @Test
    fun `only the edge from offline to validated fires`() {
        var regained = 0
        val edges = ValidatedTransitions { regained++ }

        // Registering reports the network the device already had.
        edges.reset(online = true)
        edges.onReport(validated = true)
        assertThat(regained).isEqualTo(0)

        edges.onReport(validated = false)
        edges.onReport(validated = true)
        edges.onReport(validated = true)
        assertThat(regained).isEqualTo(1)

        edges.reset(online = false)
        edges.onReport(validated = false)
        assertThat(regained).isEqualTo(1)
        edges.onReport(validated = true)
        assertThat(regained).isEqualTo(2)
    }
}
