package com.cascadiacollections.bauhaus

import android.app.Application
import android.content.Intent
import android.os.Bundle
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A launcher shortcut acts once, on the launch it started. Before, MainActivity
 * read its intent's action in every onCreate, so each recreation with the same
 * intent (rotation, theme or font change, restore after process death) ran the
 * shortcut again: on a Pixel 10 the "Browse the archive" picker came back after
 * it was dismissed and the phone was rotated.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LaunchShortcutActionTest {

    private val browse = Intent("com.cascadiacollections.bauhaus.action.BROWSE_ARCHIVE")

    @Test
    fun `a fresh launch from a shortcut acts on it`() {
        assertThat(launchShortcutAction(browse, savedInstanceState = null))
            .isEqualTo("com.cascadiacollections.bauhaus.action.BROWSE_ARCHIVE")
    }

    @Test
    fun `a recreation with the same intent does not act again`() {
        assertThat(launchShortcutAction(browse, savedInstanceState = Bundle())).isNull()
    }

    @Test
    fun `reopening from Recents replays the intent but is not a new tap`() {
        val replayed = Intent(browse).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

        assertThat(launchShortcutAction(replayed, savedInstanceState = null)).isNull()
    }

    @Test
    fun `an ordinary launch has no shortcut action to act on`() {
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        // MAIN is not a shortcut; HandleLauncherShortcut ignores it.
        assertThat(launchShortcutAction(main, savedInstanceState = null)).isEqualTo(Intent.ACTION_MAIN)
        assertThat(launchShortcutAction(null, savedInstanceState = null)).isNull()
    }
}
