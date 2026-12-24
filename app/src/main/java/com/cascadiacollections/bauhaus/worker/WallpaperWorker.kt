package com.cascadiacollections.bauhaus.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.cascadiacollections.bauhaus.AppLogger
import com.cascadiacollections.bauhaus.WallpaperScheduler
import com.cascadiacollections.bauhaus.catchUpDelay
import com.cascadiacollections.bauhaus.data.BauhausApiClient
import com.cascadiacollections.bauhaus.data.BauhausDecodeException
import com.cascadiacollections.bauhaus.data.BauhausHttpException
import com.cascadiacollections.bauhaus.data.SettingsStore
import com.cascadiacollections.bauhaus.data.SystemWallpaperSetter
import com.cascadiacollections.bauhaus.data.WallpaperSetter
import com.cascadiacollections.bauhaus.data.isConnectivityFailure
import com.cascadiacollections.bauhaus.data.wallpaperTargetSize
import com.cascadiacollections.bauhaus.isBeforeDailyRun
import com.cascadiacollections.bauhaus.notification.WallpaperNotifier
import com.cascadiacollections.bauhaus.widget.BauhausAppWidget
import com.cascadiacollections.bauhaus.widget.WidgetImageStore
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Background worker that fetches the newest published bauhaus artwork and
 * applies it as the device wallpaper.
 *
 * ## Scheduling
 *
 * Enqueued by [WallpaperScheduler] as:
 * - A **periodic** request (24 h interval) for daily updates, first run at
 *   [DAILY_RUN_TIME_UTC][com.cascadiacollections.bauhaus.DAILY_RUN_TIME_UTC].
 * - A one-time **expedited** request on the first launch and from the tile.
 * - A one-time **catch-up** request ([KEY_CATCH_UP]) after a daily run that
 *   found today's artwork not yet published.
 *
 * ## Catching a missed day
 *
 * The daily job's time of day drifts later, run by run, and can slip back
 * before the publish. A daily run that finds the newest published day older
 * than today asks [WallpaperScheduler.scheduleCatchUp] for one more run: at
 * the next 04:30 UTC when it ran before then, or a little later when the
 * publish is just late. When it ran before 04:30 the daily job has drifted, so
 * the catch-up also re-phases it, once, on its first attempt.
 *
 * A catch-up never asks for another catch-up. If it still finds the day
 * unpublished it returns [Result.retry] (backoff set on the request) until
 * [MAX_RETRIES] attempts in all, then gives up quietly until the next daily
 * run. User-initiated runs never schedule a catch-up.
 *
 * ## COGs-conscious skip
 *
 * If `lastUpdated` already matches today's UTC date, the worker short-circuits
 * with [Result.success] — no request at all. This handles the case where the
 * user manually tapped "Set Now" earlier in the day, or the worker runs twice
 * on the same day.
 *
 * Otherwise it asks `/api/today.json` which day the service is on. When that is
 * the day already applied — the run came before the day's publish — it stops
 * there, having spent one small cached request rather than an image download.
 *
 * ## Which day gets stamped
 *
 * `lastUpdated` records the day the applied artwork was **published for**, not
 * the day the worker ran. Before the day's publish, `/api/today` is still
 * yesterday's artwork; stamping the clock's date then made every later run that
 * day — including the one after publishing — read as "already done", and the
 * day's artwork was skipped entirely.
 *
 * ## Retry Policy
 *
 * A connectivity failure, or any other transient fault, returns [Result.retry]
 * with exponential backoff (WorkManager default). After [MAX_RETRIES]
 * consecutive failures it returns [Result.failure] to avoid hammering the CDN —
 * this is important for COGs because the CDN owner (you) pays per-request.
 *
 * A failure no retry can fix — a 4xx from the service, or a response that does
 * not decode — returns [Result.failure] straight away instead of spending the
 * remaining attempts on the same answer.
 *
 * ## Memory
 *
 * The fetched [Bitmap][android.graphics.Bitmap] is downsampled to the device's screen resolution and
 * explicitly recycled after it is applied to free native heap immediately.
 */
class WallpaperWorker(context: Context, params: WorkerParameters, private val dependencies: Dependencies) :
    CoroutineWorker(context, params) {

    companion object {
        const val TAG = "WallpaperWorker"
        const val WORK_NAME = "daily_wallpaper"

        /**
         * Unique name for user-initiated one-shot runs (Quick Settings tile,
         * first launch). Kept distinct from [WORK_NAME] so an immediate run
         * never replaces or cancels the periodic schedule.
         */
        const val IMMEDIATE_WORK_NAME = "immediate_wallpaper"

        /**
         * Input-data flag marking a run the user asked for right now, as opposed
         * to the daily schedule. Only these runs notify.
         */
        const val KEY_USER_INITIATED = "user_initiated"

        /** Unique name for the catch-up run; at most one is ever pending. */
        const val CATCH_UP_WORK_NAME = "catch_up_wallpaper"

        /** Input-data flag marking a catch-up run. */
        const val KEY_CATCH_UP = "catch_up"

        /** Input-data flag: the catch-up should re-phase the daily job. */
        const val KEY_REPHASE = "rephase"
        private const val MAX_RETRIES = 3
        private val CLIENT_ERRORS = 400..499
    }

    data class Dependencies(
        val settings: SettingsStore,
        val api: BauhausApiClient,
        val scheduler: WallpaperScheduler,
        val wallpaperSetter: WallpaperSetter = SystemWallpaperSetter,
        val clock: Clock = Clock.systemUTC()
    )

    override suspend fun doWork(): Result {
        // Only a run the user just asked for gets to interrupt them with a
        // notification. The daily schedule stays silent.
        val userInitiated = inputData.getBoolean(KEY_USER_INITIATED, false)
        val catchUp = inputData.getBoolean(KEY_CATCH_UP, false)

        if (runAttemptCount >= MAX_RETRIES) {
            AppLogger.warn(
                TAG,
                AppLogger.Event("worker_give_up", mapOf("attempt" to "$runAttemptCount")),
                "Giving up after $MAX_RETRIES attempts to avoid excessive CDN requests"
            )
            if (userInitiated) WallpaperNotifier.showFailed(applicationContext)
            return Result.failure()
        }

        val settings = dependencies.settings
        if (catchUp) rephaseIfAsked()

        // Skip if we already set today's wallpaper (e.g. user tapped "Set Now",
        // or a catch-up already got it). Saves every request.
        //
        // The UTC date rather than LocalDate.now() so this matches the day the
        // service keys artwork by — the same calendar the stamp below and the
        // ViewModel's "Set Now" stamp use.
        val today = dependencies.clock.instant().atOffset(ZoneOffset.UTC).toLocalDate()
        val lastUpdated = settings.lastUpdated.first()
        if (lastUpdated == today.toString()) {
            AppLogger.info(
                TAG,
                AppLogger.Event("worker_skip_today", mapOf("date" to "$today")),
                "Wallpaper already set for $today, skipping CDN fetch"
            )
            return Result.success()
        }

        val api = dependencies.api

        // Posted before the fetch, not after: the whole point is to show that
        // something is happening during the slow part.
        if (userInitiated) WallpaperNotifier.showUpdating(applicationContext)

        return try {
            // The day /api/today currently resolves to. Before the day's publish it
            // is yesterday, and that — not the clock — is what gets stamped.
            val publishedDate = api.fetchTodayMetadata().publishedDate
            if (publishedDate != null && lastUpdated == publishedDate.toString()) {
                AppLogger.info(
                    TAG,
                    AppLogger.Event("worker_skip_unpublished", mapOf("date" to "$publishedDate")),
                    "Newest artwork ($publishedDate) is already set; today's is not published yet"
                )
                if (userInitiated) WallpaperNotifier.clear(applicationContext)
                return afterStaleCheck(publishedDate, userInitiated, catchUp)
            }

            applyNewest(publishedDate)
            if (userInitiated) WallpaperNotifier.clear(applicationContext)
            afterStaleCheck(publishedDate, userInitiated, catchUp)
        } catch (e: CancellationException) {
            // WorkManager stopped us. Not a failure, and reporting it as one would
            // both retry pointlessly and file a non-bug with the crash reporter.
            if (userInitiated) WallpaperNotifier.clear(applicationContext)
            throw e
        } catch (e: Exception) {
            onFailure(e, userInitiated)
        }
    }

    /**
     * Re-phases the daily job when this catch-up was asked to, on its first
     * attempt only. The daily job that asked ran before the publish, so it has
     * drifted. This happens here rather than in that run: re-enqueuing the
     * daily job from inside its own run would cancel the run.
     */
    private suspend fun rephaseIfAsked() {
        val asked = runAttemptCount == 0 && inputData.getBoolean(KEY_REPHASE, false)
        if (asked && dependencies.settings.schedulingEnabled.first()) {
            dependencies.scheduler.rephaseDaily()
            AppLogger.info(TAG, AppLogger.Event("worker_rephase"), "Re-phased the daily job after drift")
        }
    }

    /**
     * The result of a run that got [publishedDate] as the newest day. When that
     * day is older than today, a catch-up retries within its bounded attempts
     * and any other daily run asks for a catch-up. See "Catching a missed day".
     */
    private suspend fun afterStaleCheck(publishedDate: LocalDate?, userInitiated: Boolean, catchUp: Boolean): Result {
        val now = dependencies.clock.instant()
        val delay = publishedDate?.let { catchUpDelay(now, it) }
        return when {
            delay == null -> Result.success()

            catchUp -> retryCatchUp(publishedDate)

            else -> {
                if (!userInitiated && dependencies.settings.schedulingEnabled.first()) {
                    requestCatchUp(publishedDate, delay, rephase = isBeforeDailyRun(now))
                }
                Result.success()
            }
        }
    }

    private fun retryCatchUp(publishedDate: LocalDate?): Result = if (runAttemptCount + 1 < MAX_RETRIES) {
        Result.retry()
    } else {
        AppLogger.info(
            TAG,
            AppLogger.Event("worker_catch_up_give_up", mapOf("date" to "$publishedDate")),
            "Today's artwork is still not published; waiting for the next daily run"
        )
        Result.success()
    }

    private fun requestCatchUp(publishedDate: LocalDate?, delay: Duration, rephase: Boolean) {
        dependencies.scheduler.scheduleCatchUp(delay, rephase)
        AppLogger.info(
            TAG,
            AppLogger.Event(
                "worker_catch_up_scheduled",
                mapOf("date" to "$publishedDate", "delayMinutes" to "${delay.toMinutes()}", "rephase" to "$rephase")
            ),
            "Newest artwork is $publishedDate; catching today up in ${delay.toMinutes()} min"
        )
    }

    /**
     * Fetches, applies, and stamps the artwork published for [publishedDate], or
     * `/api/today`'s when the service named no date.
     */
    private suspend fun applyNewest(publishedDate: LocalDate?) {
        val api = dependencies.api
        val settings = dependencies.settings
        val targetSize = wallpaperTargetSize(applicationContext)
        // The date-keyed route, so the image is exactly the day being stamped:
        // `/api/today` and `/api/today.json` are cached independently and can
        // briefly disagree around a publish.
        val bitmap = if (publishedDate != null) {
            api.fetchImageForDate(publishedDate, maxWidth = targetSize.width, maxHeight = targetSize.height)
        } else {
            api.fetchTodayImage(maxWidth = targetSize.width, maxHeight = targetSize.height)
        }

        try {
            val target = settings.wallpaperTarget.first()
            dependencies.wallpaperSetter.set(applicationContext, bitmap, target)
            // With no publish date to go on, stamp nothing: a wrong stamp
            // suppresses a whole day, a missing one costs one more fetch.
            publishedDate?.let { settings.setLastUpdated(it.toString()) }
            AppLogger.info(
                TAG,
                AppLogger.Event("worker_set_success", mapOf("target" to target.name, "date" to "$publishedDate")),
                "Wallpaper set for target: ${target.name}"
            )
            // Feeds the widget from the bitmap already in hand. The widget
            // never fetches for itself, so this is its only source.
            WidgetImageStore.write(applicationContext, bitmap)
            BauhausAppWidget.refresh(applicationContext)
        } finally {
            bitmap.recycle()
        }
    }

    private fun onFailure(e: Exception, userInitiated: Boolean): Result {
        val permanent = e.isPermanentFailure
        val event = AppLogger.Event(
            "worker_set_failure",
            mapOf(
                "attempt" to "${runAttemptCount + 1}",
                "maxRetries" to "$MAX_RETRIES",
                "permanent" to "$permanent"
            )
        )
        val message = "Failed to set wallpaper (attempt ${runAttemptCount + 1}/$MAX_RETRIES)"
        // A background job finding the device offline is routine. Logging it as
        // an error records an exception per retry per device, which buries real
        // faults in connectivity noise.
        if (e.isConnectivityFailure) {
            AppLogger.warn(TAG, event, "$message: ${e.message}")
        } else {
            AppLogger.error(TAG, event, message, e)
        }
        val exhausted = runAttemptCount + 1 >= MAX_RETRIES
        if (!permanent && !exhausted) {
            if (userInitiated) WallpaperNotifier.clear(applicationContext)
            return Result.retry()
        }
        if (userInitiated) WallpaperNotifier.showFailed(applicationContext)
        return Result.failure()
    }

    /**
     * `true` for a failure that retrying cannot change: the service answered,
     * and the answer was a client error or something that does not decode.
     * Connectivity failures are never permanent — they are the case retries are for.
     */
    private val Throwable.isPermanentFailure: Boolean
        get() = !isConnectivityFailure &&
            ((this is BauhausHttpException && code in CLIENT_ERRORS) || this is BauhausDecodeException)
}
