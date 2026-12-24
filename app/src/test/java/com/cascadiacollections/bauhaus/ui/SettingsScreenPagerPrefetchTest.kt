package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.intercept.Interceptor
import coil3.request.Disposable
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.size.Dimension
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Neighbor prefetching in [SettingsScreen] runs inside a `LaunchedEffect(pagerState)`
 * that outlives the first frame's unmeasured `IntSize.Zero` card size.
 */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h914dp")
class SettingsScreenPagerPrefetchTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var recordingLoader: RecordingImageLoader

    @Before
    fun setUp() {
        val context: Application = ApplicationProvider.getApplicationContext()
        val offlineLoader = ImageLoader.Builder(context)
            .components {
                add(
                    Interceptor { chain ->
                        ErrorResult(null, chain.request, IOException("stubbed offline"))
                    }
                )
            }
            .build()
        recordingLoader = RecordingImageLoader(offlineLoader)
        SingletonImageLoader.setUnsafe(recordingLoader)
    }

    @After
    fun tearDown() {
        SingletonImageLoader.reset()
    }

    @Test
    fun `neighbor prefetch uses the measured card size instead of the initial 1x1 fallback`() {
        val day0 = LocalDate.of(2026, 12, 23)
        val day1 = day0.minusDays(1)
        val day2 = day0.minusDays(2)
        val dates = listOf(day0, day1, day2)
        var uiState by mutableStateOf(
            UiState(
                latestDate = day0,
                latestDateStatus = LatestDateStatus.CONFIRMED,
                visibleDate = day0,
                availableDates = dates,
                isMetadataLoading = false
            )
        )

        composeRule.setContent {
            SettingsScreen(
                uiState = uiState,
                onWallpaperTargetChange = {},
                onSchedulingToggle = {},
                onSetWallpaperNow = {},
                onSaveImage = {},
                onArchivePageSelected = {},
                onRefresh = {}
            )
        }
        composeRule.waitForIdle()

        // Move to page 1 after layout has measured the artwork card.
        uiState = uiState.copy(visibleDate = day1)
        composeRule.waitForIdle()

        val day2Prefetches = recordingLoader.enqueued.filter {
            it.memoryCacheKey == "/api/$day2#0"
        }
        assertThat(day2Prefetches).isNotEmpty()
        val size = runBlocking { day2Prefetches.last().sizeResolver.size() }
        val width = (size.width as Dimension.Pixels).px
        val height = (size.height as Dimension.Pixels).px
        assertThat(width).isGreaterThan(1)
        assertThat(height).isGreaterThan(1)
        val allEnqueuedUseMeasuredSize = recordingLoader.enqueued.all { request ->
            val resolved = runBlocking { request.sizeResolver.size() }
            (resolved.width as Dimension.Pixels).px > 1 && (resolved.height as Dimension.Pixels).px > 1
        }
        assertThat(allEnqueuedUseMeasuredSize).isEqualTo(true)
    }

    private class RecordingImageLoader(private val delegate: ImageLoader) : ImageLoader by delegate {
        val enqueued = mutableListOf<ImageRequest>()

        override fun enqueue(request: ImageRequest): Disposable {
            enqueued += request
            return delegate.enqueue(request)
        }
    }
}
