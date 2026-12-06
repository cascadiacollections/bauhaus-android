package com.cascadiacollections.bauhaus

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.cascadiacollections.bauhaus.worker.WallpaperWorker
import java.time.Clock
import java.time.Duration
import java.time.Instant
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
        val constraints = Constraints(requiredNetworkType = NetworkType.CONNECTED)
        val workRequest = PeriodicWorkRequestBuilder<WallpaperWorker>(Duration.ofHours(24))
            .setInitialDelay(delayUntilNextDailyRun(clock.instant()))
            .setConstraints(constraints)
            .addTag(WallpaperWorker.TAG)
            .build()

        val migrate = prefs.getInt(KEY_SCHEDULE_VERSION, 0) < SCHEDULE_VERSION
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WallpaperWorker.WORK_NAME,
            if (migrate) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,
            workRequest
        )
        if (migrate) {
            prefs.edit { putInt(KEY_SCHEDULE_VERSION, SCHEDULE_VERSION) }
        }
    }

    override fun cancelDaily() {
        WorkManager.getInstance(context).cancelUniqueWork(WallpaperWorker.WORK_NAME)
    }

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
