package com.cascadiacollections.bauhaus.tile

import android.app.Application
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.R
import com.cascadiacollections.bauhaus.data.PublishedDayPropertyTest
import com.cascadiacollections.bauhaus.expectedNewestPublishedDay
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.random.Random
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class WallpaperTileServiceTest {

    private val originalZone = TimeZone.getDefault()

    @After
    fun restoreZone() {
        TimeZone.setDefault(originalZone)
    }

    /** 2026-08-04 at [time] UTC. */
    private fun utc(time: String): Instant = Instant.parse("2026-08-04T${time}Z")

    @Test
    fun `tile is active when the wallpaper was already set for the service day`() {
        val state = tileStateFor(lastUpdated = "2026-08-04", now = utc("12:00:00"))

        assertThat(state.active).isTrue()
        assertThat(state.subtitleRes).isEqualTo(R.string.tile_subtitle_up_to_date)
    }

    @Test
    fun `tile is active after midnight UTC while yesterday's art is still the newest`() {
        // The bug: from 00:00 UTC until the publish the tile said "Tap to update",
        // though the service had nothing newer than the wallpaper.
        for (time in listOf("00:00:00", "02:00:00", "04:29:59")) {
            val state = tileStateFor(lastUpdated = "2026-08-03", now = utc(time))

            assertThat(state.active, time).isTrue()
            assertThat(state.subtitleRes, time).isEqualTo(R.string.tile_subtitle_up_to_date)
        }
    }

    @Test
    fun `tile asks for an update once the day's publish is due`() {
        val state = tileStateFor(lastUpdated = "2026-08-03", now = utc("04:30:00"))

        assertThat(state.active).isFalse()
        assertThat(state.subtitleRes).isEqualTo(R.string.tile_subtitle_tap_to_update)
    }

    @Test
    fun `tile is inactive when the wallpaper has never been set`() {
        val state = tileStateFor(lastUpdated = null, now = utc("12:00:00"))

        assertThat(state.active).isFalse()
        assertThat(state.subtitleRes).isEqualTo(R.string.tile_subtitle_tap_to_update)
    }

    @Test
    fun `tile is inactive when the stamp is older than the newest published day`() {
        assertThat(tileStateFor(lastUpdated = "2026-08-03", now = utc("12:00:00")).active).isFalse()
        assertThat(tileStateFor(lastUpdated = "2026-08-02", now = utc("01:00:00")).active).isFalse()
    }

    @Test
    fun `tile is inactive when the stamp names a day the service is not on yet`() {
        // A device east of UTC can have stamped a date the service has not
        // published. Showing "Up to date" there would hide the real state and
        // discourage the tap that would fix it.
        val state = tileStateFor(lastUpdated = "2026-08-05", now = utc("12:00:00"))

        assertThat(state.active).isFalse()
        assertThat(state.subtitleRes).isEqualTo(R.string.tile_subtitle_tap_to_update)
    }

    @Test
    fun `tile is inactive when the stamp is not a date`() {
        assertThat(tileStateFor(lastUpdated = "garbage", now = utc("12:00:00")).active).isFalse()
    }

    @Test
    fun `a wallpaper set from the newest published day reads up to date in every zone`() {
        // Keyed to UTC, never the device zone: the worker stamps the service's day.
        val random = Random(PublishedDayPropertyTest.SEED + 6)
        for (zoneId in PublishedDayPropertyTest.ZONES) {
            TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
            repeat(CASES_PER_ZONE) {
                val now = PublishedDayPropertyTest.interestingInstant(random, ZoneId.of(zoneId))
                val newest = expectedNewestPublishedDay(now)
                val utcToday = now.atOffset(ZoneOffset.UTC).toLocalDate()

                assertThat(tileStateFor(newest.toString(), now).active, "$now in $zoneId").isTrue()
                assertThat(tileStateFor(newest.minusDays(1).toString(), now).active, "$now in $zoneId").isFalse()
                assertThat(tileStateFor(utcToday.plusDays(1).toString(), now).active, "$now in $zoneId").isFalse()
            }
        }
    }

    private companion object {
        const val CASES_PER_ZONE = 20
    }
}
