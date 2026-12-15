package com.cascadiacollections.bauhaus

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.SettingsRepository
import com.cascadiacollections.bauhaus.ui.FakeBauhausApi
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrefetchNewestImageTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var scope: CoroutineScope
    private lateinit var settings: SettingsRepository
    private val api = FakeBauhausApi()

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(temporaryFolder.root, "settings.preferences_pb")
        settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { file })
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a start before the publish does not use up the day's prefetch`() = runTest {
        // 01:00 UTC, i.e. 17:00 the evening before in California: the service is
        // still on yesterday. Stamping the clock's day here made every later
        // start that UTC day skip, so the new artwork was never warmed.
        api.metadataToReturn = publishedOn(YESTERDAY)
        assertThat(prefetchNewestImage(settings, api, TODAY)).isTrue()
        assertThat(settings.getLastPrefetchedDate()).isEqualTo(YESTERDAY.toString())

        // 05:00 UTC, after the publish.
        api.metadataToReturn = publishedOn(TODAY)
        assertThat(prefetchNewestImage(settings, api, TODAY)).isTrue()

        assertThat(api.rawImageCalls).isEqualTo(2)
        assertThat(settings.getLastPrefetchedDate()).isEqualTo(TODAY.toString())
    }

    @Test
    fun `starts before the publish download yesterday's image only once`() = runTest {
        api.metadataToReturn = publishedOn(YESTERDAY)

        prefetchNewestImage(settings, api, TODAY)
        val second = prefetchNewestImage(settings, api, TODAY)

        assertThat(second).isFalse()
        assertThat(api.rawImageCalls).isEqualTo(1)
    }

    @Test
    fun `nothing is requested once today is prefetched`() = runTest {
        api.metadataToReturn = publishedOn(TODAY)
        prefetchNewestImage(settings, api, TODAY)

        val second = prefetchNewestImage(settings, api, TODAY)

        assertThat(second).isFalse()
        assertThat(api.todayMetadataCalls).isEqualTo(1)
        assertThat(api.rawImageCalls).isEqualTo(1)
    }

    @Test
    fun `nothing is requested when today's wallpaper is already set`() = runTest {
        settings.setLastUpdated(TODAY.toString())

        assertThat(prefetchNewestImage(settings, api, TODAY)).isFalse()
        assertThat(api.todayMetadataCalls).isEqualTo(0)
    }

    @Test
    fun `the image the wallpaper already applied is not downloaded again`() = runTest {
        // The worker fetched /api/<yesterday> through the same cache.
        settings.setLastUpdated(YESTERDAY.toString())
        api.metadataToReturn = publishedOn(YESTERDAY)

        assertThat(prefetchNewestImage(settings, api, TODAY)).isFalse()
        assertThat(api.rawImageCalls).isEqualTo(0)
    }

    @Test
    fun `metadata that names no day falls back to today's route and stamps the clock's day`() = runTest {
        api.metadataToReturn = ArtworkMetadata(title = "No dates")

        assertThat(prefetchNewestImage(settings, api, TODAY)).isTrue()
        assertThat(settings.getLastPrefetchedDate()).isEqualTo(TODAY.toString())
        assertThat(prefetchNewestImage(settings, api, TODAY)).isFalse()
    }

    private fun publishedOn(day: LocalDate) = ArtworkMetadata(title = "Art", publishedDateRaw = day.toString())

    private companion object {
        val TODAY: LocalDate = LocalDate.of(2026, 12, 15)
        val YESTERDAY: LocalDate = TODAY.minusDays(1)
    }
}
