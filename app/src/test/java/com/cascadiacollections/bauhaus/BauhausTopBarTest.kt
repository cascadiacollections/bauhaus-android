package com.cascadiacollections.bauhaus

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import assertk.assertThat
import assertk.assertions.isEqualTo
import com.cascadiacollections.bauhaus.ui.SettingsScreen
import com.cascadiacollections.bauhaus.ui.SettingsScreenTestTags
import com.cascadiacollections.bauhaus.ui.UiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The app bar's save icon duplicates the "Save image" button, so it is hidden
 * from accessibility services but still works for touch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h914dp")
class BauhausTopBarTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var saves = 0

    private fun setTopBar() {
        composeRule.setContent {
            BauhausTopBar(isSavingImage = false, onShareClick = {}, onSaveClick = { saves++ })
        }
    }

    @Test
    fun `the save icon is not a separate accessibility stop`() {
        setTopBar()

        val labelled = composeRule.onAllNodes(hasContentDescription("Save image"), useUnmergedTree = true)
            .fetchSemanticsNodes()
        assertThat(labelled.size).isEqualTo(0)
        composeRule.onNodeWithContentDescription("Share artwork").assertExists()
    }

    @Test
    fun `with the screen below it, the save button is the only save stop`() {
        composeRule.setContent {
            Column {
                BauhausTopBar(isSavingImage = false, onShareClick = {}, onSaveClick = {})
                SettingsScreen(
                    uiState = UiState(isMetadataLoading = false),
                    onWallpaperTargetChange = {},
                    onSchedulingToggle = {},
                    onSetWallpaperNow = {},
                    onSaveImage = {},
                    onArchivePageSelected = {},
                    onRefresh = {}
                )
            }
        }

        val saveStops = composeRule.onAllNodes(
            hasClickAction() and (hasText("Save image") or hasContentDescription("Save image"))
        ).fetchSemanticsNodes()
        assertThat(saveStops.size).isEqualTo(1)
        composeRule.onNodeWithTag(SettingsScreenTestTags.SAVE_IMAGE_BUTTON).assert(hasText("Save image"))
    }

    @Test
    fun `the save icon still saves on a tap`() {
        setTopBar()

        composeRule.onNodeWithTag(SettingsScreenTestTags.DOWNLOAD_ICON).performClick()

        assertThat(saves).isEqualTo(1)
    }
}
