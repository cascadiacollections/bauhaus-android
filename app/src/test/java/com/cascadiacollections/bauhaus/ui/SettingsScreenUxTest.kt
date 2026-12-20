package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import com.cascadiacollections.bauhaus.R
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import java.time.LocalDate
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The metadata card's source and licence as shown and spoken, and the archive date picker's bounds. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h914dp")
class SettingsScreenUxTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun setScreen(uiState: UiState, showDatePicker: Boolean = false, onDatePickerOpen: () -> Unit = {}) {
        composeRule.setContent {
            SettingsScreen(
                uiState = uiState,
                onWallpaperTargetChange = {},
                onSchedulingToggle = {},
                onSetWallpaperNow = {},
                onSaveImage = {},
                onArchivePageSelected = {},
                onRefresh = {},
                showDatePicker = showDatePicker,
                onDatePickerOpen = onDatePickerOpen
            )
        }
    }

    private val metMetadata = ArtworkMetadata(
        title = "Wheat Field with Cypresses",
        artist = "Vincent van Gogh",
        source = "met",
        sourceUrl = "https://www.metmuseum.org/art/collection/search/436535",
        license = "CC0-1.0",
        licenseUrl = "https://creativecommons.org/publicdomain/zero/1.0/"
    )

    @Test
    fun `the source line names the collection, not the service's key`() {
        setScreen(UiState(metadata = metMetadata, isMetadataLoading = false))

        composeRule.onNodeWithText("The Met").performScrollTo()
        assertThat(composeRule.onAllNodes(hasText("met")).fetchSemanticsNodes().size).isEqualTo(0)
    }

    @Test
    fun `the CC0 license button is spoken as words, and still shows its id`() {
        setScreen(UiState(metadata = metMetadata, isMetadataLoading = false))

        composeRule.onNode(hasClickAction() and hasContentDescription("Public domain (CC0)"))
            .performScrollTo()
            .assert(hasText("CC0-1.0"))
    }

    @Test
    fun `a CC0 license without a link is spoken as words too`() {
        setScreen(
            UiState(metadata = metMetadata.copy(sourceUrl = "", licenseUrl = ""), isMetadataLoading = false)
        )

        composeRule.onNode(hasText("CC0-1.0") and hasContentDescription("Public domain (CC0)")).performScrollTo()
    }

    @Test
    fun `licenses that read as words keep their text`() {
        assertThat(licenseSpokenLabelRes("CC0-1.0")).isEqualTo(R.string.license_cc0_spoken)
        assertThat(licenseSpokenLabelRes(" cc0-1.0 ")).isEqualTo(R.string.license_cc0_spoken)
        assertThat(licenseSpokenLabelRes("Unsplash License")).isNull()
        assertThat(licenseSpokenLabelRes("")).isNull()
    }

    @Test
    fun `the date picker disables days before the archive's start and after the newest day`() {
        val newest = LocalDate.of(2026, 11, 20)
        setScreen(
            UiState(latestDate = newest, visibleDate = newest, availableDates = listOf(newest)),
            showDatePicker = true
        )

        composeRule.onNode(hasText("November 8, 2026", substring = true)).assertIsNotEnabled()
        composeRule.onNode(hasText("November 9, 2026", substring = true)).assertIsEnabled()
        composeRule.onNode(hasText("November 20, 2026", substring = true)).assertIsEnabled()
        composeRule.onNode(hasText("November 21, 2026", substring = true)).assertIsNotEnabled()
    }

    @Test
    fun `the date picker starts at the archive start the service reported`() {
        val newest = LocalDate.of(2026, 11, 20)
        setScreen(
            UiState(
                latestDate = newest,
                visibleDate = newest,
                availableDates = listOf(newest),
                archiveStart = LocalDate.of(2026, 11, 3)
            ),
            showDatePicker = true
        )

        composeRule.onNode(hasText("November 2, 2026", substring = true)).assertIsNotEnabled()
        composeRule.onNode(hasText("November 3, 2026", substring = true)).assertIsEnabled()
        composeRule.onNode(hasText("November 8, 2026", substring = true)).assertIsEnabled()
    }

    @Test
    fun `an open picker follows a start that arrives after it opened`() {
        val newest = LocalDate.of(2026, 11, 20)
        var uiState by mutableStateOf(
            UiState(latestDate = newest, visibleDate = newest, availableDates = listOf(newest))
        )
        composeRule.setContent {
            SettingsScreen(
                uiState = uiState,
                onWallpaperTargetChange = {},
                onSchedulingToggle = {},
                onSetWallpaperNow = {},
                onSaveImage = {},
                onArchivePageSelected = {},
                onRefresh = {},
                showDatePicker = true
            )
        }
        composeRule.onNode(hasText("November 3, 2026", substring = true)).assertIsNotEnabled()

        uiState = uiState.copy(archiveStart = LocalDate.of(2026, 11, 3))

        composeRule.onNode(hasText("November 3, 2026", substring = true)).assertIsEnabled()
        composeRule.onNode(hasText("November 2, 2026", substring = true)).assertIsNotEnabled()
    }

    @Test
    fun `opening the picker asks for the archive start once`() {
        var opens = 0
        val newest = LocalDate.of(2026, 11, 20)
        setScreen(
            UiState(latestDate = newest, visibleDate = newest, availableDates = listOf(newest)),
            showDatePicker = true,
            onDatePickerOpen = { opens++ }
        )
        composeRule.waitForIdle()

        assertThat(opens).isEqualTo(1)
    }

    @Test
    fun `a closed picker asks for nothing`() {
        var opens = 0
        setScreen(UiState(), onDatePickerOpen = { opens++ })
        composeRule.waitForIdle()

        assertThat(opens).isEqualTo(0)
    }
}
