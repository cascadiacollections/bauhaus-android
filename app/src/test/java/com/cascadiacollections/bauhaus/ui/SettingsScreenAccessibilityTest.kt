package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What TalkBack is given on the main screen: a way to refresh that is not a pull, the
 * metadata status announced as it changes, and headings to jump between.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h914dp")
class SettingsScreenAccessibilityTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var refreshes = 0

    private fun setScreen(uiState: UiState) {
        composeRule.setContent {
            SettingsScreen(
                uiState = uiState,
                onWallpaperTargetChange = {},
                onSchedulingToggle = {},
                onSetWallpaperNow = {},
                onSaveImage = {},
                onArchivePageSelected = {},
                onRefresh = { refreshes++ }
            )
        }
    }

    private fun SemanticsNodeInteraction.performCustomAction(label: String) {
        val action = fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions)
            ?.firstOrNull { it.label == label }
        assertThat(action).isNotNull()
        composeRule.runOnIdle { action!!.action() }
    }

    @Test
    fun `the artwork card offers refresh as an action, beside long-press to save`() {
        setScreen(UiState())

        val card = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick) and
                SemanticsMatcher("has the Refresh action") { node ->
                    node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().any { it.label == "Refresh" }
                }
        )
        card.performSemanticsAction(SemanticsActions.OnLongClick)
        card.performCustomAction("Refresh")

        assertThat(refreshes).isEqualTo(1)
    }

    @Test
    fun `failed metadata is announced and can be retried without pulling`() {
        setScreen(UiState(metadata = null, isMetadataLoading = false, metadataLoadFailed = true))

        val status = composeRule.onNodeWithText("Couldn't load artwork details", substring = true)
            .assert(hasText("Pull down to try again", substring = true))
        assertThat(status.fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion)).isNotNull()
        status.performCustomAction("Refresh")

        assertThat(refreshes).isEqualTo(1)
    }

    @Test
    fun `loading metadata is announced and has nothing to retry yet`() {
        setScreen(UiState(metadata = null, isMetadataLoading = true))

        val status = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        assertThat(status.fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions)).isNull()
    }

    @Test
    fun `the artwork title and the wallpaper target label are headings`() {
        setScreen(
            UiState(
                metadata = ArtworkMetadata(title = "Composition VIII", artist = "Wassily Kandinsky"),
                isMetadataLoading = false
            )
        )

        composeRule.onNode(hasText("Composition VIII") and isHeading()).performScrollTo()
        composeRule.onNode(hasText("Apply to") and isHeading()).performScrollTo()
        composeRule.onNodeWithTag(SettingsScreenTestTags.ARTWORK_PAGER).assert(!isHeading())
    }
}
