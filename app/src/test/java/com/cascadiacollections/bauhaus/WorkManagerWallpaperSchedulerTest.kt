package com.cascadiacollections.bauhaus

import android.app.Application
import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import com.cascadiacollections.bauhaus.worker.WallpaperWorker
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class WorkManagerWallpaperSchedulerTest {

    private lateinit var context: Application
    private lateinit var workManager: WorkManager
    private lateinit var scheduler: WorkManagerWallpaperScheduler

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        workManager = WorkManager.getInstance(context)
        scheduler = schedulerAt(NOW)
    }

    @Test
    fun `immediate update enqueues one work item`() {
        scheduler.requestImmediateUpdate()

        assertThat(immediateWork()).hasSize(1)
    }

    @Test
    fun `repeated immediate requests collapse into a single pending run`() {
        // Every extra run is a service request the maintainer pays for. A user
        // hammering the Quick Settings tile must not queue five fetches.
        repeat(5) { scheduler.requestImmediateUpdate() }

        assertThat(immediateWork()).hasSize(1)
    }

    @Test
    fun `immediate update does not disturb the daily schedule`() {
        scheduler.scheduleDaily()

        scheduler.requestImmediateUpdate()

        val periodic = workManager
            .getWorkInfosForUniqueWork(WallpaperWorker.WORK_NAME)
            .get()
            .filterNot { it.state == WorkInfo.State.CANCELLED }
        assertThat(periodic).hasSize(1)
    }

    @Test
    fun `daily work waits for the next run after the publish`() {
        // 02:00 UTC is before the 04:00–04:15 publish: running now would fetch
        // yesterday's art on this and every later run.
        scheduler.scheduleDaily()

        assertThat(dailyWork().single().initialDelayMillis)
            .isEqualTo(Duration.ofMinutes(150).toMillis())
    }

    @Test
    fun `daily work has no flex window that would pull its first run before the publish`() {
        scheduler.scheduleDaily()

        val periodicity = dailyWork().single().periodicityInfo!!
        assertThat(periodicity.flexIntervalMillis).isEqualTo(periodicity.repeatIntervalMillis)
    }

    @Test
    fun `existing work from before the schedule version is re-enqueued once`() {
        // An install from before the fix: no initial delay, enqueued at whatever
        // time of day the app first started.
        val legacy = PeriodicWorkRequestBuilder<WallpaperWorker>(Duration.ofHours(24)).build()
        workManager.enqueueUniquePeriodicWork(
            WallpaperWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            legacy
        ).result.get()

        scheduler.scheduleDaily()

        val migrated = dailyWork().single()
        assertThat(migrated.id).isNotEqualTo(legacy.id)
        assertThat(migrated.initialDelayMillis).isEqualTo(Duration.ofMinutes(150).toMillis())
        assertThat(schedulePrefs().getInt(KEY_SCHEDULE_VERSION, 0)).isEqualTo(SCHEDULE_VERSION)
    }

    @Test
    fun `later starts keep the migrated work instead of pushing it back`() {
        scheduler.scheduleDaily()
        val first = dailyWork().single().id

        // Every app start calls scheduleDaily. Replacing the work each time would
        // restart its delay, and a phone opened daily would never run the job.
        schedulerAt(NOW.plus(Duration.ofHours(1))).scheduleDaily()
        scheduler.scheduleDaily()

        assertThat(dailyWork().single().id).isEqualTo(first)
    }

    @Test
    fun `re-enabling after a cancel enqueues a single fresh job`() {
        scheduler.scheduleDaily()
        scheduler.cancelDaily()

        scheduler.scheduleDaily()

        assertThat(dailyWork()).hasSize(1)
    }

    @Test
    fun `delay lands on the next 04-30 UTC from every point of the day`() {
        val day = Instant.parse("2026-12-06T00:00:00Z")
        val target = Instant.parse("2026-12-06T04:30:00Z")
        for (minute in 0 until 24 * 60) {
            val now = day.plus(Duration.ofMinutes(minute.toLong()))
            val runAt = now.plus(delayUntilNextDailyRun(now))

            val expected = if (now.isAfter(target)) target.plus(Duration.ofDays(1)) else target
            assertThat(runAt, "from $now").isEqualTo(expected)
        }
    }

    @Test
    fun `delay is zero exactly at the run time and just under a day just after it`() {
        val runTime = Instant.parse("2026-12-06T04:30:00Z")

        assertThat(delayUntilNextDailyRun(runTime)).isEqualTo(Duration.ZERO)
        assertThat(delayUntilNextDailyRun(runTime.plusSeconds(1)))
            .isEqualTo(Duration.ofDays(1).minusSeconds(1))
        assertThat(delayUntilNextDailyRun(runTime.minusSeconds(1))).isEqualTo(Duration.ofSeconds(1))
    }

    @Test
    fun `delay crosses month and year ends`() {
        assertThat(delayUntilNextDailyRun(Instant.parse("2026-12-31T23:00:00Z")))
            .isEqualTo(Duration.ofMinutes(330))
        assertThat(delayUntilNextDailyRun(Instant.parse("2028-02-28T05:00:00Z")))
            .isEqualTo(Duration.ofMinutes(23 * 60 + 30))
    }

    @Test
    fun `daylight saving changes do not move the run`() {
        // 2026-03-29 and 2026-10-25 are Europe's clock changes, 2026-03-08 and
        // 2026-11-01 the US ones. The device's zone plays no part: the delay is
        // measured on the UTC clock, so it is the same on those days as on any.
        for (date in listOf("2026-03-08", "2026-03-29", "2026-10-25", "2026-11-01")) {
            val now = Instant.parse("${date}T01:00:00Z")
            assertThat(delayUntilNextDailyRun(now), "on $date").isEqualTo(Duration.ofMinutes(210))
        }
    }

    private fun schedulerAt(now: Instant) = WorkManagerWallpaperScheduler(context, Clock.fixed(now, ZoneOffset.UTC))

    private fun schedulePrefs() = context.getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)

    private fun dailyWork(): List<WorkInfo> = workManager
        .getWorkInfosForUniqueWork(WallpaperWorker.WORK_NAME)
        .get()
        .filterNot { it.state.isFinished }

    private fun immediateWork(): List<WorkInfo> = workManager
        .getWorkInfosForUniqueWork(WallpaperWorker.IMMEDIATE_WORK_NAME)
        .get()
        .filterNot { it.state.isFinished }

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-06T02:00:00Z")
    }
}
