package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import assertk.assertThat
import assertk.assertions.containsExactly
import java.time.LocalDate
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "Back to newest" under the artwork, for getting home after paging far back. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h914dp")
class BackToNewestTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val newest = LocalDate.of(2026, 12, 16)
    private val older = newest.minusDays(5)
    private val pages = generateSequence(newest) { it.minusDays(1) }.take(6).toList()
    private val jumps = mutableListOf<LocalDate>()

    private fun setScreen(state: UiState) {
        composeRule.setContent {
            SettingsScreen(
                uiState = state,
                onWallpaperTargetChange = {},
                onSchedulingToggle = {},
                onSetWallpaperNow = {},
                onSaveImage = {},
                onArchivePageSelected = {},
                onRefresh = {},
                onJumpToDate = { jumps += it }
            )
        }
    }

    @Test
    fun `an older page offers a way back to the newest day`() {
        setScreen(UiState(latestDate = newest, visibleDate = older, availableDates = pages))

        composeRule.onNodeWithTag(SettingsScreenTestTags.BACK_TO_NEWEST_BUTTON)
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        assertThat(jumps).containsExactly(newest)
    }

    @Test
    fun `the newest page does not offer it`() {
        setScreen(UiState(latestDate = newest, visibleDate = newest, availableDates = pages))

        composeRule.onAllNodesWithTag(SettingsScreenTestTags.BACK_TO_NEWEST_BUTTON).assertCountEquals(0)
        composeRule.onAllNodes(hasText("Back to newest")).assertCountEquals(0)
    }

    @Test
    fun `the favourites filter does not offer it`() {
        setScreen(
            UiState(
                latestDate = newest,
                visibleDate = older,
                availableDates = listOf(older),
                showFavoritesOnly = true,
                favoriteDates = setOf(older)
            )
        )

        composeRule.onAllNodesWithTag(SettingsScreenTestTags.BACK_TO_NEWEST_BUTTON).assertCountEquals(0)
    }
}
