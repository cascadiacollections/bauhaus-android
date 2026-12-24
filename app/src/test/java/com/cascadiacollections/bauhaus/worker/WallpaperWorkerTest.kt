package com.cascadiacollections.bauhaus.worker

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.CATCH_UP_BACKOFF
import com.cascadiacollections.bauhaus.WallpaperScheduler
import com.cascadiacollections.bauhaus.data.ArchiveIndexPage
import com.cascadiacollections.bauhaus.data.ArtworkMetadata
import com.cascadiacollections.bauhaus.data.BauhausApiClient
import com.cascadiacollections.bauhaus.data.BauhausDecodeException
import com.cascadiacollections.bauhaus.data.BauhausHttpException
import com.cascadiacollections.bauhaus.data.BauhausNetworkException
import com.cascadiacollections.bauhaus.data.ServiceHealth
import com.cascadiacollections.bauhaus.data.SettingsStore
import com.cascadiacollections.bauhaus.data.WallpaperSetter
import com.cascadiacollections.bauhaus.data.WallpaperTarget
import com.cascadiacollections.bauhaus.data.serviceToday
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.random.Random
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class WallpaperWorkerTest {
    @Test
    fun `worker skips fetch when already updated today`() = runTest {
        // serviceToday(), not LocalDate.now(): the worker's skip guard is keyed to
        // the service's UTC day so it agrees with what the ViewModel stamps.
        val api = FakeApi()
        val settings = FakeSettings(lastUpdated = serviceToday().toString())
        val worker = buildWorker(settings, api)

        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(api.fetchCalled).isFalse()
    }

    @Test
    fun `worker does not skip when lastUpdated names a day the service is not on`() = runTest {
        // A device east of UTC can have stamped tomorrow's local date. That must not
        // read as "today is already done". shouldThrow keeps the test off the
        // WallpaperManager path — reaching the fetch is the whole assertion.
        val api = FakeApi(shouldThrow = true)
        val settings = FakeSettings(lastUpdated = serviceToday().plusDays(1).toString())
        val worker = buildWorker(settings, api)

        worker.doWork()

        assertThat(api.fetchCalled).isTrue()
    }

    @Test
    fun `worker retries on fetch failure`() = runTest {
        val api = FakeApi(shouldThrow = true)
        val settings = FakeSettings(lastUpdated = "2000-01-01")
        val worker = buildWorker(settings, api)

        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
    }

    @Test
    fun `worker fails when retries exhausted`() = runTest {
        val api = FakeApi(shouldThrow = true)
        val settings = FakeSettings(lastUpdated = "2000-01-01")
        val worker = buildWorker(settings, api, runAttemptCount = 3)

        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.failure())
    }

    @Test
    fun `a user-initiated run that gives up notifies`() = runTest {
        // A tile tap that silently achieves nothing is worse than no tile.
        shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val worker = buildWorker(
            FakeSettings(lastUpdated = "2000-01-01"),
            FakeApi(shouldThrow = true),
            runAttemptCount = 3,
            userInitiated = true
        )

        worker.doWork()

        assertThat(postedNotifications()).hasSize(1)
    }

    @Test
    fun `the daily schedule gives up silently`() = runTest {
        // The scheduled job runs forever in the background. It has no standing
        // to interrupt anyone over a failure they did not ask to watch.
        val worker = buildWorker(
            FakeSettings(lastUpdated = "2000-01-01"),
            FakeApi(shouldThrow = true),
            runAttemptCount = 3
        )

        worker.doWork()

        assertThat(postedNotifications()).isEmpty()
    }

    // ── which day gets stamped ───────────────────────────────────────────────

    @Test
    fun `a run before the day's publish stamps the day it actually applied`() = runTest {
        // The clock says D, but /api/today is still D-1's artwork. Stamping D would
        // make every later run today skip, including the one after publishing.
        val today = serviceToday()
        val yesterday = today.minusDays(1)
        val api = FakeApi(publishedDate = yesterday)
        val settings = FakeSettings(lastUpdated = today.minusDays(2).toString())
        val setter = RecordingSetter()

        val result = buildWorker(settings, api, wallpaperSetter = setter).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(api.imageDates).containsExactly(yesterday)
        assertThat(setter.calls).isEqualTo(1)
        assertThat(settings.lastUpdatedValue).isEqualTo(yesterday.toString())
    }

    @Test
    fun `a run after a pre-publish run fetches again and applies the new day`() = runTest {
        val today = serviceToday()
        val yesterday = today.minusDays(1)
        val api = FakeApi(publishedDate = yesterday)
        val settings = FakeSettings(lastUpdated = today.minusDays(2).toString())
        val setter = RecordingSetter()
        buildWorker(settings, api, wallpaperSetter = setter).doWork()

        // The day's artwork is published between the two runs.
        api.publishedDate = today
        val result = buildWorker(settings, api, wallpaperSetter = setter).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(api.imageDates).containsExactly(yesterday, today)
        assertThat(setter.calls).isEqualTo(2)
        assertThat(settings.lastUpdatedValue).isEqualTo(today.toString())
    }

    @Test
    fun `a run that finds the newest artwork already applied skips the image download`() = runTest {
        val yesterday = serviceToday().minusDays(1)
        val api = FakeApi(publishedDate = yesterday)
        val settings = FakeSettings(lastUpdated = yesterday.toString())
        val setter = RecordingSetter()

        val result = buildWorker(settings, api, wallpaperSetter = setter).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(api.metadataCalls).isEqualTo(1)
        assertThat(api.imageDates).isEmpty()
        assertThat(setter.calls).isEqualTo(0)
    }

    @Test
    fun `metadata that names no publish date applies today's image but stamps nothing`() = runTest {
        val api = FakeApi(publishedDate = null)
        val settings = FakeSettings(lastUpdated = "2000-01-01")
        val setter = RecordingSetter()

        val result = buildWorker(settings, api, wallpaperSetter = setter).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(api.todayImageCalls).isEqualTo(1)
        assertThat(setter.calls).isEqualTo(1)
        assertThat(settings.lastUpdatedValue).isEqualTo("2000-01-01")
    }

    // ── property: every run time, every publish lag ──────────────────────────

    /**
     * Seeded simulation of one day per case: the previous day's artwork is
     * applied, the service publishes at a random time from 04:00 UTC (mostly
     * within 20 minutes, sometimes hours late), and the daily job runs at a
     * random time of day, in a random device zone. Any catch-up it asks for runs
     * with WorkManager's exponential backoff.
     *
     * Whatever happens, the stamp names the day actually applied, each image is
     * downloaded at most once, and a publish by 06:00 UTC is always applied the
     * same day.
     */
    @Test
    fun `every run time and publish lag ends on the newest day, downloaded once`() = runTest {
        val random = Random(SIMULATION_SEED)
        val zones = TimeZone.getAvailableIDs().sorted()
        val originalZone = TimeZone.getDefault()
        try {
            repeat(SIMULATED_DAYS) { case ->
                TimeZone.setDefault(TimeZone.getTimeZone(zones.random(random)))
                val day = LocalDate.of(2026, 1, 1).plusDays(random.nextLong(0, 3_650))
                // Mostly within 20 minutes of 04:00 UTC; one day in four, up to six hours late.
                val maxLagSeconds = if (random.nextInt(4) == 0) 6 * 3_600L else 1_200L
                val lagSeconds = random.nextLong(0, maxLagSeconds)
                val simulation = SimulatedDay(
                    day = day,
                    publishAt = day.atTime(4, 0).toInstant(ZoneOffset.UTC).plusSeconds(lagSeconds),
                    dailyAt = day.atStartOfDay(ZoneOffset.UTC).toInstant().plusSeconds(random.nextLong(0, 86_400))
                )
                simulation.run()
                simulation.check("case $case, zone ${TimeZone.getDefault().id}")
            }
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    /**
     * One simulated day for the property above:
     * the daily run at [dailyAt], then any catch-up it asked for, retried with
     * WorkManager's exponential backoff.
     */
    private inner class SimulatedDay(val day: LocalDate, val publishAt: Instant, val dailyAt: Instant) {
        val api = FakeApi(publishedDate = newestAt(dailyAt))
        val settings = FakeSettings(lastUpdated = day.minusDays(1).toString())
        val scheduler = RecordingScheduler()
        var lastRunAt: Instant = dailyAt

        fun newestAt(time: Instant): LocalDate = if (time.isBefore(publishAt)) day.minusDays(1) else day

        suspend fun run() {
            buildWorker(settings, api, scheduler = scheduler, now = dailyAt).doWork()
            val (delay, rephase) = scheduler.catchUps.singleOrNull() ?: return
            var at = dailyAt.plus(delay)
            for (attempt in 0 until 3) {
                api.publishedDate = newestAt(at)
                lastRunAt = at
                val result = buildWorker(
                    settings,
                    api,
                    runAttemptCount = attempt,
                    scheduler = scheduler,
                    now = at,
                    catchUp = true,
                    rephase = rephase
                ).doWork()
                if (result != ListenableWorker.Result.retry()) break
                at = at.plus(CATCH_UP_BACKOFF.multipliedBy(1L shl attempt))
            }
        }

        fun check(case: String) {
            val label = "$case: daily $dailyAt, publish $publishAt"
            val newest = newestAt(lastRunAt)
            assertThat(settings.lastUpdatedValue, label).isEqualTo(newest.toString())
            assertThat(api.imageDates, label).isEqualTo(if (newest == day) listOf(day) else emptyList())
            assertThat(scheduler.catchUps.size <= 1, label).isTrue()
            assertThat(scheduler.catchUps.isEmpty(), label).isEqualTo(newestAt(dailyAt) == day)
            if (!publishAt.isAfter(day.atTime(6, 0).toInstant(ZoneOffset.UTC))) {
                assertThat(settings.lastUpdatedValue, label).isEqualTo(day.toString())
            }
        }
    }

    // ── catching a missed day ────────────────────────────────────────────────

    @Test
    fun `a daily run that drifted before the publish schedules one catch-up and a re-phase`() = runTest {
        // The daily job has crept from 04:30 to 02:00 UTC: it finds yesterday's
        // artwork, already applied, as the newest.
        val scheduler = RecordingScheduler()
        val api = FakeApi(publishedDate = YESTERDAY)
        val settings = FakeSettings(lastUpdated = YESTERDAY.toString())

        val result = buildWorker(settings, api, scheduler = scheduler, now = at("02:00")).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(scheduler.catchUps).containsExactly(Duration.ofMinutes(150) to true)
        assertThat(scheduler.rephases).isEqualTo(0)
    }

    @Test
    fun `the catch-up after drift applies the day and re-phases the daily job once`() = runTest {
        val scheduler = RecordingScheduler()
        val api = FakeApi(publishedDate = YESTERDAY)
        val settings = FakeSettings(lastUpdated = YESTERDAY.toString())
        buildWorker(settings, api, scheduler = scheduler, now = at("02:00")).doWork()

        // Published at 04:10; the catch-up runs at 04:30.
        api.publishedDate = TODAY
        val result = buildWorker(
            settings,
            api,
            scheduler = scheduler,
            now = at("04:30"),
            catchUp = true,
            rephase = true
        ).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(settings.lastUpdatedValue).isEqualTo(TODAY.toString())
        assertThat(scheduler.rephases).isEqualTo(1)
        assertThat(scheduler.catchUps).hasSize(1)
    }

    @Test
    fun `a late publish is retried a bounded number of times, then left to the next daily run`() = runTest {
        // The catch-up at 04:30 still finds yesterday's artwork, and so does every retry.
        val scheduler = RecordingScheduler()
        val api = FakeApi(publishedDate = YESTERDAY)
        val settings = FakeSettings(lastUpdated = YESTERDAY.toString())

        val results = (0 until 3).map { attempt ->
            buildWorker(
                settings,
                api,
                runAttemptCount = attempt,
                scheduler = scheduler,
                now = at("04:30").plus(Duration.ofMinutes(30L * attempt)),
                catchUp = true,
                rephase = true
            ).doWork()
        }

        assertThat(results).containsExactly(
            ListenableWorker.Result.retry(),
            ListenableWorker.Result.retry(),
            ListenableWorker.Result.success()
        )
        // No new catch-up from a catch-up, and the re-phase only on the first attempt.
        assertThat(scheduler.catchUps).isEmpty()
        assertThat(scheduler.rephases).isEqualTo(1)
        assertThat(api.imageDates).isEmpty()
    }

    @Test
    fun `a daily run after 04-30 that finds a late publish catches up soon without re-phasing`() = runTest {
        val scheduler = RecordingScheduler()
        val settings = FakeSettings(lastUpdated = YESTERDAY.toString())

        buildWorker(settings, FakeApi(publishedDate = YESTERDAY), scheduler = scheduler, now = at("05:00")).doWork()

        assertThat(scheduler.catchUps).containsExactly(Duration.ofMinutes(30) to false)
    }

    @Test
    fun `a daily run after the publish schedules nothing`() = runTest {
        val scheduler = RecordingScheduler()
        val settings = FakeSettings(lastUpdated = YESTERDAY.toString())

        val result = buildWorker(settings, FakeApi(publishedDate = TODAY), scheduler = scheduler, now = at("04:35"))
            .doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(settings.lastUpdatedValue).isEqualTo(TODAY.toString())
        assertThat(scheduler.catchUps).isEmpty()
        assertThat(scheduler.rephases).isEqualTo(0)
    }

    @Test
    fun `a daily run that applies yesterday's artwork before the publish still catches up`() = runTest {
        val scheduler = RecordingScheduler()
        val settings = FakeSettings(lastUpdated = TODAY.minusDays(2).toString())

        buildWorker(settings, FakeApi(publishedDate = YESTERDAY), scheduler = scheduler, now = at("01:00")).doWork()

        assertThat(settings.lastUpdatedValue).isEqualTo(YESTERDAY.toString())
        assertThat(scheduler.catchUps).containsExactly(Duration.ofMinutes(210) to true)
    }

    @Test
    fun `a user-initiated run before the publish schedules no catch-up`() = runTest {
        val scheduler = RecordingScheduler()
        val settings = FakeSettings(lastUpdated = YESTERDAY.toString())

        buildWorker(
            settings,
            FakeApi(publishedDate = YESTERDAY),
            scheduler = scheduler,
            now = at("02:00"),
            userInitiated = true
        ).doWork()

        assertThat(scheduler.catchUps).isEmpty()
    }

    @Test
    fun `no catch-up or re-phase once daily updates are turned off`() = runTest {
        val scheduler = RecordingScheduler()
        val settings = FakeSettings(lastUpdated = YESTERDAY.toString(), schedulingEnabled = false)
        val api = FakeApi(publishedDate = YESTERDAY)

        buildWorker(settings, api, scheduler = scheduler, now = at("02:00")).doWork()
        buildWorker(settings, api, scheduler = scheduler, now = at("04:30"), catchUp = true, rephase = true).doWork()

        assertThat(scheduler.catchUps).isEmpty()
        assertThat(scheduler.rephases).isEqualTo(0)
    }

    // ── failure classification ───────────────────────────────────────────────

    @Test
    fun `a 4xx from the service fails without retrying`() = runTest {
        val api = FakeApi(imageError = BauhausHttpException(404, "/api/2026-10-04"))

        val result = buildWorker(FakeSettings(lastUpdated = "2000-01-01"), api).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.failure())
    }

    @Test
    fun `an undecodable response fails without retrying`() = runTest {
        val api = FakeApi(
            imageError = BauhausDecodeException("/api/2026-10-04", IOException("not an image"))
        )

        val result = buildWorker(FakeSettings(lastUpdated = "2000-01-01"), api).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.failure())
    }

    @Test
    fun `a 5xx from the service is retried`() = runTest {
        val api = FakeApi(imageError = BauhausHttpException(503, "/api/2026-10-04"))

        val result = buildWorker(FakeSettings(lastUpdated = "2000-01-01"), api).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
    }

    @Test
    fun `a connectivity failure is retried`() = runTest {
        val api = FakeApi(
            imageError = BauhausNetworkException("/api/2026-10-04", IOException("Unable to resolve host"))
        )

        val result = buildWorker(FakeSettings(lastUpdated = "2000-01-01"), api).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
    }

    @Test
    fun `a user-initiated run that fails permanently notifies`() = runTest {
        shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val api = FakeApi(imageError = BauhausHttpException(404, "/api/2026-10-04"))

        buildWorker(FakeSettings(lastUpdated = "2000-01-01"), api, userInitiated = true).doWork()

        assertThat(postedNotifications()).hasSize(1)
    }

    @Test
    fun `a user-initiated run clears the updating notification while waiting to retry`() = runTest {
        shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val api = FakeApi(
            imageError = BauhausNetworkException("/api/2026-10-04", IOException("Unable to resolve host"))
        )

        val result = buildWorker(
            FakeSettings(lastUpdated = "2000-01-01"),
            api,
            runAttemptCount = 0,
            userInitiated = true
        ).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        assertThat(postedNotifications()).isEmpty()
    }

    @Test
    fun `the final allowed attempt fails immediately and posts the failure notice`() = runTest {
        shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val api = FakeApi(imageError = BauhausHttpException(503, "/api/2026-10-04"))

        val result = buildWorker(
            FakeSettings(lastUpdated = "2000-01-01"),
            api,
            runAttemptCount = 2,
            userInitiated = true
        ).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.failure())
        val notifications = postedNotifications()
        assertThat(notifications).hasSize(1)
        assertThat(notifications.single().flags and Notification.FLAG_ONGOING_EVENT).isEqualTo(0)
    }

    @Test
    fun `the final allowed attempt on a daily run fails immediately without notifying`() = runTest {
        shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val api = FakeApi(imageError = BauhausHttpException(503, "/api/2026-10-04"))

        val result = buildWorker(
            FakeSettings(lastUpdated = "2000-01-01"),
            api,
            runAttemptCount = 2
        ).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.failure())
        assertThat(postedNotifications()).isEmpty()
    }

    private class RecordingScheduler : WallpaperScheduler {
        val catchUps = mutableListOf<Pair<Duration, Boolean>>()
        var rephases = 0

        override fun scheduleDaily() = Unit
        override fun cancelDaily() = Unit
        override fun requestImmediateUpdate() = Unit
        override fun scheduleCatchUp(delay: Duration, rephase: Boolean) {
            catchUps += delay to rephase
        }
        override fun rephaseDaily() {
            rephases++
        }
    }

    private class RecordingSetter : WallpaperSetter {
        var calls = 0

        override suspend fun set(context: Context, bitmap: Bitmap, target: WallpaperTarget) {
            calls++
        }
    }

    private fun postedNotifications() = shadowOf(
        RuntimeEnvironment.getApplication()
            .getSystemService(NotificationManager::class.java)
    ).allNotifications

    private fun buildWorker(
        settings: SettingsStore,
        api: BauhausApiClient,
        runAttemptCount: Int = 0,
        userInitiated: Boolean = false,
        wallpaperSetter: WallpaperSetter = RecordingSetter(),
        scheduler: WallpaperScheduler = RecordingScheduler(),
        now: Instant? = null,
        catchUp: Boolean = false,
        rephase: Boolean = false
    ): WallpaperWorker {
        val clock = now?.let { Clock.fixed(it, ZoneOffset.UTC) } ?: Clock.systemUTC()
        val dependencies = WallpaperWorker.Dependencies(settings, api, scheduler, wallpaperSetter, clock)
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker? = WallpaperWorker(
                context = appContext,
                params = workerParameters,
                dependencies = dependencies
            )
        }

        val testContext: Context = RuntimeEnvironment.getApplication()
        return TestListenableWorkerBuilder<WallpaperWorker>(testContext)
            .setWorkerFactory(factory)
            .setRunAttemptCount(runAttemptCount)
            .setInputData(
                workDataOf(
                    WallpaperWorker.KEY_USER_INITIATED to userInitiated,
                    WallpaperWorker.KEY_CATCH_UP to catchUp,
                    WallpaperWorker.KEY_REPHASE to rephase
                )
            )
            .build()
    }

    private class FakeSettings(lastUpdated: String?, schedulingEnabled: Boolean = true) : SettingsStore {
        private val lastUpdatedFlow = MutableStateFlow(lastUpdated)
        val lastUpdatedValue: String? get() = lastUpdatedFlow.value

        override val wallpaperTarget: Flow<WallpaperTarget> = MutableStateFlow(WallpaperTarget.BOTH)
        override val schedulingEnabled: Flow<Boolean> = MutableStateFlow(schedulingEnabled)
        override val lastUpdated: Flow<String?> = lastUpdatedFlow
        override val favorites: Flow<Set<String>> = MutableStateFlow(emptySet())

        override suspend fun isFirstRun(): Boolean = false
        override suspend fun setWallpaperTarget(target: WallpaperTarget) = Unit
        override suspend fun setSchedulingEnabled(enabled: Boolean) = Unit
        override suspend fun setLastUpdated(date: String) {
            lastUpdatedFlow.value = date
        }
        override suspend fun getLastPrefetchedDate(): String? = null
        override suspend fun setLastPrefetchedDate(date: String) = Unit
        override suspend fun markFirstRunComplete() = Unit
        override suspend fun toggleFavorite(date: String) = Unit
    }

    private companion object {
        const val SIMULATION_SEED = 20261215
        const val SIMULATED_DAYS = 400
        val TODAY: LocalDate = LocalDate.parse("2026-12-06")
        val YESTERDAY: LocalDate = TODAY.minusDays(1)

        /** [TODAY] at [time] UTC. */
        fun at(time: String): Instant = Instant.parse("${TODAY}T$time:00Z")
    }

    /**
     * @param shouldThrow Fails every request with a generic error when set.
     * @property publishedDate The day `/api/today.json` says it is serving; `null`
     *   for metadata that names none.
     * @param imageError Thrown by the image fetches when set.
     */
    private class FakeApi(
        private val shouldThrow: Boolean = false,
        var publishedDate: LocalDate? = serviceToday(),
        private val imageError: Exception? = null
    ) : BauhausApiClient {
        /** `true` once any request has been made. */
        var fetchCalled = false
        var metadataCalls = 0
        var todayImageCalls = 0

        /** Dates whose image was fetched through the date-keyed route, in order. */
        val imageDates = mutableListOf<LocalDate>()

        override suspend fun fetchTodayImage(maxWidth: Int, maxHeight: Int): Bitmap {
            fetchCalled = true
            todayImageCalls++
            if (shouldThrow) throw RuntimeException("boom")
            imageError?.let { throw it }
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }

        override suspend fun fetchTodayImageRaw(): Pair<ByteArray, String> {
            fetchCalled = true
            if (shouldThrow) throw RuntimeException("boom")
            return byteArrayOf(1) to "image/jpeg"
        }

        override suspend fun fetchTodayMetadata(): ArtworkMetadata {
            fetchCalled = true
            metadataCalls++
            if (shouldThrow) throw RuntimeException("boom")
            return ArtworkMetadata(date = "ca. 1750", publishedDateRaw = publishedDate?.toString().orEmpty())
        }

        override suspend fun fetchImageForDate(date: LocalDate, maxWidth: Int, maxHeight: Int): Bitmap {
            fetchCalled = true
            imageDates += date
            if (shouldThrow) throw RuntimeException("boom")
            imageError?.let { throw it }
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }

        override suspend fun fetchImageRawForDate(date: LocalDate): Pair<ByteArray, String> {
            fetchCalled = true
            if (shouldThrow) throw RuntimeException("boom")
            return byteArrayOf(1) to "image/jpeg"
        }

        override suspend fun fetchMetadataForDate(date: LocalDate): ArtworkMetadata {
            fetchCalled = true
            if (shouldThrow) throw RuntimeException("boom")
            return ArtworkMetadata(publishedDateRaw = date.toString())
        }

        override suspend fun fetchArchivePage(before: LocalDate): ArchiveIndexPage {
            fetchCalled = true
            if (shouldThrow) throw RuntimeException("boom")
            return ArchiveIndexPage(dates = listOf(before.minusDays(1).toString()))
        }

        override suspend fun fetchHealth(): ServiceHealth =
            ServiceHealth(status = ServiceHealth.STATUS_OK, date = serviceToday().toString())
    }
}
