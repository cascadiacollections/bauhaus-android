package com.cascadiacollections.bauhaus

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.cascadiacollections.bauhaus.worker.WallpaperWorker
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

interface WallpaperScheduler {
    fun scheduleDaily()
    fun cancelDaily()

    /**
     * Runs the wallpaper update once, as soon as the network allows.
     *
     * Used by entry points that have no UI to report progress into — the
     * Quick Settings tile and the first-run path. Enqueued as *unique* work with
     * [ExistingWorkPolicy.KEEP] so repeated taps collapse into the single run
     * that is already pending, and the worker's own "already set today" guard
     * means a tap on a day that is already done costs no service request at all.
     */
    fun requestImmediateUpdate()

    /**
     * Runs the update once more after [delay], to catch a day the daily job
     * missed by running before the publish.
     *
     * Unique work replaced on every call, so at most one catch-up is ever
     * pending. A catch-up that still finds the day unpublished retries with
     * backoff a bounded number of times, then waits for the next daily run.
     *
     * @param delay How long to wait before the catch-up runs.
     * @param rephase Also move the daily job back to [DAILY_RUN_TIME_UTC] when
     *   the catch-up runs, because the daily job has drifted before the publish.
     */
    fun scheduleCatchUp(delay: Duration, rephase: Boolean)

    /**
     * Re-enqueues the daily job so its next run is the next [DAILY_RUN_TIME_UTC].
     * Must not be called from the daily job itself, which it would cancel.
     */
    fun rephaseDaily()
}

/**
 * Schedules the daily wallpaper job on [WorkManager].
 *
 * ## Phase
 *
 * The service publishes each day's artwork at about 04:00–04:15 UTC. A periodic
 * job runs roughly 24 hours after the previous one, so the time of day of the
 * *first* run fixes when every later run lands. A job first enqueued between
 * 00:00 and the publish fetched yesterday's artwork on every run, leaving the
 * wallpaper a day behind for good. The first run is therefore delayed to the
 * next [DAILY_RUN_TIME_UTC] (see [delayUntilNextDailyRun]).
 *
 * The request has no flex interval. In WorkManager a flex interval only moves
 * the first run, to `initialDelay + (interval - flex)` after enqueue, which
 * with a one-hour flex would land it an hour *before* the target, i.e. before
 * the publish. Later runs are scheduled from the previous run's completion
 * either way.
 *
 * ## Existing installs
 *
 * Work enqueued before [SCHEDULE_VERSION] may sit at a bad phase, and
 * [ExistingPeriodicWorkPolicy.KEEP] would keep it there forever. The first
 * [scheduleDaily] after an upgrade re-enqueues once with
 * [ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE], then records the version.
 * [ExistingPeriodicWorkPolicy.UPDATE] cannot fix the phase: it keeps the
 * existing work's enqueue time and period count, and WorkManager only honours
 * an initial delay before a periodic job's first run, so a job that has run
 * even once would keep its old time of day. Every later call uses KEEP, so
 * each app start does not push the next run back.
 *
 * ## Drift
 *
 * Each periodic run is scheduled about 24 hours after the previous one
 * *finished*, and Doze and constraints delay runs further, so over weeks the
 * time of day creeps later and can wrap back into 00:00–04:30 UTC. The worker
 * corrects for that itself: a daily run that finds the newest published day
 * older than today asks for a [catch-up][scheduleCatchUp] at the next
 * [DAILY_RUN_TIME_UTC], and when that daily run came before that time, the
 * catch-up also [re-phases][rephaseDaily] the daily job. Re-phasing from the
 * catch-up rather than from the daily run matters: re-enqueuing the daily job
 * from inside its own run would cancel that run.
 *
 * @param context Used to reach [WorkManager] and the default [prefs].
 * @param clock Source of "now" for the delay; UTC by default, injectable for tests.
 * @param prefs Where the applied [SCHEDULE_VERSION] is recorded.
 */
class WorkManagerWallpaperScheduler(
    private val context: Context,
    private val clock: Clock = Clock.systemUTC(),
    private val prefs: SharedPreferences =
        context.getSharedPreferences(SCHEDULE_PREFS_NAME, Context.MODE_PRIVATE)
) : WallpaperScheduler {
    override fun scheduleDaily() {
        val migrate = prefs.getInt(KEY_SCHEDULE_VERSION, 0) < SCHEDULE_VERSION
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WallpaperWorker.WORK_NAME,
            if (migrate) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,
            dailyRequest()
        )
        if (migrate) {
            prefs.edit { putInt(KEY_SCHEDULE_VERSION, SCHEDULE_VERSION) }
        }
    }

    override fun cancelDaily() {
        val workManager = WorkManager.getInstance(context)
        workManager.cancelUniqueWork(WallpaperWorker.WORK_NAME)
        workManager.cancelUniqueWork(WallpaperWorker.CATCH_UP_WORK_NAME)
    }

    override fun scheduleCatchUp(delay: Duration, rephase: Boolean) {
        val workRequest = OneTimeWorkRequestBuilder<WallpaperWorker>()
            .setInitialDelay(delay)
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CATCH_UP_BACKOFF)
            .setInputData(
                workDataOf(
                    WallpaperWorker.KEY_CATCH_UP to true,
                    WallpaperWorker.KEY_REPHASE to rephase
                )
            )
            .addTag(WallpaperWorker.TAG)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            WallpaperWorker.CATCH_UP_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            workRequest
        )
    }

    override fun rephaseDaily() {
        val delay = delayUntilNextDailyRun(clock.instant()).let { if (it.isZero) Duration.ofDays(1) else it }
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WallpaperWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
            dailyRequest(delay)
        )
    }

    private fun dailyRequest(initialDelay: Duration = delayUntilNextDailyRun(clock.instant())): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<WallpaperWorker>(Duration.ofDays(1))
            .setInitialDelay(initialDelay)
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .addTag(WallpaperWorker.TAG)
            .build()

    override fun requestImmediateUpdate() {
        val workRequest = OneTimeWorkRequestBuilder<WallpaperWorker>()
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(workDataOf(WallpaperWorker.KEY_USER_INITIATED to true))
            .addTag(WallpaperWorker.TAG)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            WallpaperWorker.IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            workRequest
        )
    }
}

/** Time of day (UTC) the daily job aims for: safely after the 04:00–04:15 UTC publish. */
val DAILY_RUN_TIME_UTC: LocalTime = LocalTime.of(4, 30)

/**
 * Backoff for a catch-up that finds the day still unpublished, and the delay
 * before the catch-up a daily run after [DAILY_RUN_TIME_UTC] asks for when the
 * publish is late. Exponential from here: 30 min, then 60 min.
 */
val CATCH_UP_BACKOFF: Duration = Duration.ofMinutes(30)

/**
 * Bump when the daily job's phase or shape changes, so existing installs
 * re-enqueue it once. 1: first run delayed to [DAILY_RUN_TIME_UTC].
 */
internal const val SCHEDULE_VERSION = 1
internal const val SCHEDULE_PREFS_NAME = "wallpaper_schedule"
internal const val KEY_SCHEDULE_VERSION = "schedule_version"

/**
 * Time from [now] until the next [runAt] on the UTC clock, in `[0, 24h)`.
 *
 * UTC has no daylight saving, so the answer never depends on the device's zone
 * and every UTC day is exactly 24 hours long.
 */
internal fun delayUntilNextDailyRun(now: Instant, runAt: LocalTime = DAILY_RUN_TIME_UTC): Duration {
    val today = now.atOffset(ZoneOffset.UTC).toLocalDate()
    val todayRun = today.atTime(runAt).toInstant(ZoneOffset.UTC)
    val next = if (todayRun.isBefore(now)) todayRun.plus(Duration.ofDays(1)) else todayRun
    return Duration.between(now, next)
}

/** `true` while [now] is before today's [DAILY_RUN_TIME_UTC], i.e. possibly before the publish. */
internal fun isBeforeDailyRun(now: Instant, runAt: LocalTime = DAILY_RUN_TIME_UTC): Boolean =
    now.atOffset(ZoneOffset.UTC).toLocalTime().isBefore(runAt)

/**
 * The newest day the service has most likely published at [now], without asking
 * it: the UTC day from [DAILY_RUN_TIME_UTC] on, and the day before until then.
 *
 * Between 00:00 UTC and the publish the service is still on yesterday, so the
 * UTC calendar day names art that does not exist yet. The daily job counts on the
 * same time ([isBeforeDailyRun]). A publish later than that is not foreseen:
 * until it lands, this names a day the service does not have.
 */
internal fun expectedNewestPublishedDay(now: Instant): LocalDate {
    val utcDay = now.atOffset(ZoneOffset.UTC).toLocalDate()
    return if (isBeforeDailyRun(now)) utcDay.minusDays(1) else utcDay
}

/**
 * When a daily run at [now] that found [newestPublished] as the newest day should
 * be followed by a catch-up, or `null` when it got today's artwork.
 *
 * Before [DAILY_RUN_TIME_UTC] the publish has likely not happened yet, so the
 * catch-up waits for that time. After it the publish is late, and the catch-up
 * comes [CATCH_UP_BACKOFF] later.
 */
internal fun catchUpDelay(now: Instant, newestPublished: LocalDate): Duration? {
    val today = now.atOffset(ZoneOffset.UTC).toLocalDate()
    return when {
        !newestPublished.isBefore(today) -> null
        isBeforeDailyRun(now) -> delayUntilNextDailyRun(now)
        else -> CATCH_UP_BACKOFF
    }
}
