package com.cascadiacollections.bauhaus.data

import android.app.Application
import android.os.StrictMode
import android.os.strictmode.IncorrectContextUseViolation
import android.os.strictmode.Violation
import android.view.Display
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class WallpaperSizingTest {

    private val originalPolicy = StrictMode.getVmPolicy()

    @After
    fun restorePolicy() {
        StrictMode.setVmPolicy(originalPolicy)
    }

    @Test
    fun `sizing from the application context is not incorrect context use`() {
        // The daily worker only has the application context. WallpaperManager's size
        // hints and WindowManager both need a UI context, and StrictMode flags them.
        val violations = CopyOnWriteArrayList<Violation>()
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectIncorrectContextUse()
                .penaltyListener(Runnable::run) { violations += it }
                .build()
        )

        val size = wallpaperTargetSize(RuntimeEnvironment.getApplication())

        assertThat(violations.filterIsInstance<IncorrectContextUseViolation>().map { it.message }).isEmpty()
        assertThat(size.width).isGreaterThan(0)
        assertThat(size.height).isGreaterThan(0)
    }

    @Test
    fun `a non-UI context is swapped for a window context on the default display`() {
        val app = RuntimeEnvironment.getApplication()

        val uiContext = uiContextFor(app)

        assertThat(app.isUiContext).isFalse()
        assertThat(uiContext.isUiContext).isTrue()
        assertThat(uiContext.display.displayId).isEqualTo(Display.DEFAULT_DISPLAY)
    }
}
