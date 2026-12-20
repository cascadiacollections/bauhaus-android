package com.cascadiacollections.bauhaus.data

import android.os.StrictMode
import android.os.strictmode.IncorrectContextUseViolation
import android.os.strictmode.Violation
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The worker's sizing call, on a real device, from the application context it has.
 * Robolectric covers the same in `WallpaperSizingTest`; this one also checks that the
 * platform accepts the window context and returns the launcher's real size hint.
 */
@RunWith(AndroidJUnit4::class)
class WallpaperSizingDeviceTest {

    private val originalPolicy = StrictMode.getVmPolicy()

    @After
    fun restorePolicy() {
        StrictMode.setVmPolicy(originalPolicy)
    }

    @Test
    fun sizingFromTheApplicationContextIsNotIncorrectContextUse() {
        val violations = CopyOnWriteArrayList<Violation>()
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectIncorrectContextUse()
                .penaltyListener(Runnable::run) { violations += it }
                .build()
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

        val size = wallpaperTargetSize(context)

        Log.i("WallpaperSizingDeviceTest", "wallpaperTargetSize=$size")
        assertThat(violations.filterIsInstance<IncorrectContextUseViolation>().map { it.message }).isEmpty()
        assertThat(size.width).isGreaterThan(0)
        assertThat(size.height).isGreaterThan(0)
    }
}
