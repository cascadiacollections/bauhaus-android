package com.cascadiacollections.bauhaus

import assertk.assertThat
import assertk.assertions.isBetween
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import com.cascadiacollections.bauhaus.data.PublishedDayPropertyTest
import java.time.Duration
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.random.Random
import org.junit.After
import org.junit.Test

/**
 * Property checks for the daily job's timing helpers, run with the JVM's
 * default zone set to every zone in turn: they must answer on the UTC clock
 * whatever zone the device is in, across DST changes and midnight UTC.
 */
class DailyRunTimePropertyTest {

    private val originalZone = TimeZone.getDefault()

    @After
    fun restoreZone() {
        TimeZone.setDefault(originalZone)
    }

    @Test
    fun `the next daily run is the next 04-30 UTC, less than a day away`() {
        val random = Random(PublishedDayPropertyTest.SEED + 2)
        forEveryZone { zone ->
            repeat(CASES_PER_ZONE) {
                val now = PublishedDayPropertyTest.interestingInstant(random, zone)
                val delay = delayUntilNextDailyRun(now)
                val runAt = now.plus(delay).atOffset(ZoneOffset.UTC)

                assertThat(delay, "$now in $zone").isBetween(Duration.ZERO, Duration.ofDays(1).minusNanos(1))
                assertThat(runAt.toLocalTime(), "$now in $zone").isEqualTo(DAILY_RUN_TIME_UTC)
            }
        }
    }

    @Test
    fun `a catch-up is asked for exactly when the newest day is older than the UTC day`() {
        val random = Random(PublishedDayPropertyTest.SEED + 3)
        forEveryZone { zone ->
            repeat(CASES_PER_ZONE) {
                val now = PublishedDayPropertyTest.interestingInstant(random, zone)
                val utcToday = now.atOffset(ZoneOffset.UTC).toLocalDate()
                // The publish lag: the service is on yesterday or today, rarely further behind,
                // and a device clock that runs slow can even be a day behind the service.
                val newest = utcToday.plusDays(random.nextLong(-3, 2))
                val delay = catchUpDelay(now, newest)

                if (!newest.isBefore(utcToday)) {
                    assertThat(delay, "$now newest=$newest").isNull()
                } else if (isBeforeDailyRun(now)) {
                    // Before 04:30 UTC: wait for the run time, the same day.
                    assertThat(delay, "$now newest=$newest").isNotNull()
                    val at = now.plus(delay).atOffset(ZoneOffset.UTC)
                    assertThat(at.toLocalDate()).isEqualTo(utcToday)
                    assertThat(at.toLocalTime()).isEqualTo(DAILY_RUN_TIME_UTC)
                } else {
                    assertThat(delay, "$now newest=$newest").isEqualTo(CATCH_UP_BACKOFF)
                }
            }
        }
    }

    @Test
    fun `before the daily run means before 04-30 on the UTC clock`() {
        val random = Random(PublishedDayPropertyTest.SEED + 4)
        forEveryZone { zone ->
            repeat(CASES_PER_ZONE) {
                val now = PublishedDayPropertyTest.interestingInstant(random, zone)
                val utcTime = now.atOffset(ZoneOffset.UTC).toLocalTime()

                assertThat(isBeforeDailyRun(now), "$now in $zone").isEqualTo(utcTime < DAILY_RUN_TIME_UTC)
            }
        }
    }

    @Test
    fun `the expected newest published day is yesterday before 04-30 UTC and today after`() {
        val random = Random(PublishedDayPropertyTest.SEED + 5)
        forEveryZone { zone ->
            repeat(CASES_PER_ZONE) {
                val now = PublishedDayPropertyTest.interestingInstant(random, zone)
                val utc = now.atOffset(ZoneOffset.UTC)
                val expected = if (utc.toLocalTime() < DAILY_RUN_TIME_UTC) {
                    utc.toLocalDate().minusDays(1)
                } else {
                    utc.toLocalDate()
                }

                assertThat(expectedNewestPublishedDay(now), "$now in $zone").isEqualTo(expected)
                // Agrees with the daily job: a run at this instant that found this
                // day asks for no catch-up after the run time.
                if (!isBeforeDailyRun(now)) assertThat(catchUpDelay(now, expectedNewestPublishedDay(now))).isNull()
            }
        }
    }

    private fun forEveryZone(block: (ZoneId) -> Unit) {
        for (zoneId in PublishedDayPropertyTest.ZONES) {
            TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
            block(ZoneId.of(zoneId))
        }
    }

    private companion object {
        const val CASES_PER_ZONE = 100
    }
}
