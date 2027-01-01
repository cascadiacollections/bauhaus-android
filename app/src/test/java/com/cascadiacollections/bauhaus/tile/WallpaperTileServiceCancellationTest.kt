package com.cascadiacollections.bauhaus.tile

import android.app.Application
import android.os.Looper
import assertk.assertThat
import assertk.assertions.isEmpty
import com.cascadiacollections.bauhaus.AppContainer
import com.cascadiacollections.bauhaus.AppContainerProvider
import com.cascadiacollections.bauhaus.AppLogger
import com.cascadiacollections.bauhaus.data.SettingsStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = WallpaperTileServiceCancellationTest.TestApp::class, sdk = [36])
class WallpaperTileServiceCancellationTest {

    class TestApp :
        Application(),
        AppContainerProvider {
        override lateinit var container: AppContainer
    }

    @After
    fun tearDown() {
        unmockkObject(AppLogger)
    }

    @Test
    fun `onDestroy cancelling lastUpdated read does not log a failure warning`() {
        val settings = mockk<SettingsStore>()
        every { settings.lastUpdated } returns flow { awaitCancellation() }
        val app = RuntimeEnvironment.getApplication() as TestApp
        app.container = mockk {
            every { settingsRepository } returns settings
        }

        val warnings = mutableListOf<String>()
        mockkObject(AppLogger)
        every { AppLogger.warn(any(), any<AppLogger.Event>(), any()) } answers {
            warnings += thirdArg<String>()
        }

        val service = Robolectric.buildService(WallpaperTileService::class.java).create().get()
        service.onStartListening()
        try {
            service.onDestroy()
        } catch (e: ClassCastException) {
            // Robolectric's ShadowTileService does not extend ShadowService, so
            // TileService.onDestroy() fails after WallpaperTileService cancels scope.
            if (e.message?.contains("ShadowTileService") != true) throw e
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(warnings).isEmpty()
    }
}
