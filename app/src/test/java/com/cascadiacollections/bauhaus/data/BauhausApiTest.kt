package com.cascadiacollections.bauhaus.data

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.prop
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Test

class BauhausApiTest {

    // ── decode sizing ────────────────────────────────────────────────────────

    @Test
    fun `a landscape artwork still covers a portrait screen`() {
        // 2026-12-06's artwork is 3995x2303. WallpaperManager scales a bitmap to
        // fill the screen, so fitting it inside 1080x2400 (1080x623) had the
        // system stretch 623 rows across 2400: a 3.85x upscale. Its 2303 rows
        // fall short of covering 2400 already, so none may be thrown away.
        assertThat(scaleToCover(3995, 2303, 1080, 2400)).isEqualTo(3995 to 2303)
    }

    @Test
    fun `scaleToCover shrinks a large source to just cover the target`() {
        assertThat(scaleToCover(4000, 3000, 1000, 1000)).isEqualTo(1333 to 1000)
        assertThat(scaleToCover(6000, 3000, 1080, 1080)).isEqualTo(2160 to 1080)
    }

    @Test
    fun `scaleToCover fits a portrait source to a portrait target`() {
        assertThat(scaleToCover(2160, 3840, 1080, 2400)).isEqualTo(1350 to 2400)
    }

    @Test
    fun `scaleToCover never upscales a source smaller than the target`() {
        assertThat(scaleToCover(800, 600, 1080, 2400)).isEqualTo(800 to 600)
    }

    @Test
    fun `scaleToCover does not collapse an extreme ratio to zero`() {
        val (width, height) = scaleToCover(5, 10_000, 1, 100)
        assertThat(width).isGreaterThanOrEqualTo(1)
        assertThat(height).isGreaterThanOrEqualTo(1)
    }

    @Test
    fun `scaleToCover falls back to the target for a degenerate source`() {
        assertThat(scaleToCover(0, 0, 1080, 2400)).isEqualTo(1080 to 2400)
    }

    @Test
    fun `fetchTodayMetadata decodes successful response`() = runTest {
        val api = BauhausApi(clientResponding(200, """{"title":"Composition VIII","artist":"Kandinsky"}"""))

        val metadata = api.fetchTodayMetadata()

        assertThat(metadata.title).isEqualTo("Composition VIII")
        assertThat(metadata.artist).isEqualTo("Kandinsky")
    }

    @Test
    fun `explicit nulls in metadata decode to the field defaults`() = runTest {
        // The Art Institute of Chicago source copies `date_display` and `title`
        // through as JSON null when the collection has none. A null is not a
        // missing key, so the defaults did not apply and the whole day failed
        // to decode: no metadata in the app, and Result.failure in the worker.
        val api = BauhausApi(
            clientResponding(
                200,
                """
                {"title":null,"artist":"Unknown artist","date":null,"source":"artic",
                 "published_date":"2026-12-06","variants":[{"type":"stylized","width":null}]}
                """.trimIndent()
            )
        )

        val metadata = api.fetchTodayMetadata()

        assertThat(metadata.title).isEqualTo("")
        assertThat(metadata.date).isEqualTo("")
        assertThat(metadata.publishedDate).isEqualTo(LocalDate.of(2026, 12, 6))
        assertThat(metadata.aspectRatio).isNull()
    }

    @Test
    fun `fetchTodayMetadata throws typed http exception`() = runTest {
        val api = BauhausApi(clientResponding(503, """{"error":"unavailable"}"""))

        assertFailure { api.fetchTodayMetadata() }
            .isInstanceOf<BauhausHttpException>()
            .prop(BauhausHttpException::code)
            .isEqualTo(503)
    }

    @Test
    fun `fetchTodayMetadata throws decode exception for invalid json`() = runTest {
        // Not a wrong-typed field, which costs only that field (see
        // MetadataDecodeRobustnessTest), but a body that is not JSON at all.
        val api = BauhausApi(clientResponding(200, """{"title":"Composition"""))

        assertFailure { api.fetchTodayMetadata() }.isInstanceOf<BauhausDecodeException>()
    }

    @Test
    fun `fetchTodayMetadata wraps mid-body io failures as network exception`() = runTest {
        // A connection drop or timeout while reading a 200 JSON body is a
        // retryable connectivity failure, not a permanent decode fault.
        val api = BauhausApi(clientWithFailingBody(IOException("connection reset")))

        assertFailure { api.fetchTodayMetadata() }
            .isInstanceOf<BauhausNetworkException>()
            .prop(Throwable::isConnectivityFailure)
            .isTrue()
    }

    @Test
    fun `fetchTodayImage wraps io failures as network exception`() = runTest {
        val api = BauhausApi(
            OkHttpClient.Builder()
                .addInterceptor { throw IOException("offline") }
                .build()
        )

        assertFailure { api.fetchTodayImage() }.isInstanceOf<BauhausNetworkException>()
    }

    @Test
    fun `network exception is classified as a connectivity failure not a fault`() = runTest {
        // BauhausNetworkException is not an IOException, so a bare catch of
        // IOException misses it and every offline fetch looks like a crash.
        val api = BauhausApi(
            OkHttpClient.Builder()
                .addInterceptor { throw IOException("offline") }
                .build()
        )

        assertFailure { api.fetchTodayMetadata() }
            .isInstanceOf<BauhausNetworkException>()
            .prop(Throwable::isConnectivityFailure)
            .isTrue()
        assertThat(BauhausHttpException(404, "/api/today.json").isConnectivityFailure).isFalse()
        assertThat(BauhausDecodeException("/api/today.json", RuntimeException()).isConnectivityFailure).isFalse()
    }

    @Test
    fun `fetchArchivePage parses the live archive shape, gaps included`() = runTest {
        // Shaped after /api/archive on 2026-10-04: 2026-10-02 was never published.
        val api = BauhausApi(
            clientResponding(
                200,
                """
                {"dates":["2026-10-03","2026-10-01","2026-09-30"],"count":3,"total":183,
                 "next":"/api/archive?limit=3&before=2026-09-30"}
                """.trimIndent()
            )
        )

        val page = api.fetchArchivePage(LocalDate.of(2026, 10, 4))

        assertThat(page.publishedDates).containsExactly(
            LocalDate.of(2026, 10, 3),
            LocalDate.of(2026, 10, 1),
            LocalDate.of(2026, 9, 30)
        )
        assertThat(page.hasMore).isTrue()
    }

    @Test
    fun `fetchArchivePage reads the archive's start from the live shape`() = runTest {
        // /api/archive on 2026-12-16, after bauhaus#229.
        val api = BauhausApi(
            clientResponding(
                200,
                """{"dates":["2026-12-15","2026-12-14"],"count":2,"total":38,"oldest":"2026-11-09",
                   "next":"/api/archive?limit=2&before=2026-12-14"}"""
            )
        )

        val page = api.fetchArchivePage(LocalDate.of(2026, 12, 16))

        assertThat(page.oldest).isEqualTo("2026-11-09")
        assertThat(page.archiveStart(today = LocalDate.of(2026, 12, 16))).isEqualTo(LocalDate.of(2026, 11, 9))
    }

    @Test
    fun `an archive page from before bauhaus#229 has no start`() = runTest {
        val api = BauhausApi(clientResponding(200, """{"dates":["2026-12-15"],"count":1,"total":38}"""))

        val page = api.fetchArchivePage(LocalDate.of(2026, 12, 16))

        assertThat(page.oldest).isNull()
        assertThat(page.archiveStart(today = LocalDate.of(2026, 12, 16))).isNull()
        assertThat(page.publishedDates).containsExactly(LocalDate.of(2026, 12, 15))
    }

    @Test
    fun `a wrong-typed or bad start costs the start, not the page`() = runTest {
        val today = LocalDate.of(2026, 12, 16)
        for (oldest in listOf("20261109", "{}", "[\"2026-11-09\"]", "true", "\"2026-11-31\"", "\"2027-01-01\"")) {
            val api = BauhausApi(clientResponding(200, """{"dates":["2026-12-15"],"oldest":$oldest}"""))

            val page = api.fetchArchivePage(today)

            assertThat(page.archiveStart(today), oldest).isNull()
            assertThat(page.publishedDates, oldest).containsExactly(LocalDate.of(2026, 12, 15))
        }
    }

    @Test
    fun `the archive's last page has no more`() = runTest {
        val api = BauhausApi(clientResponding(200, """{"dates":["2026-01-02"],"count":1,"total":1}"""))

        assertThat(api.fetchArchivePage(LocalDate.of(2026, 1, 3)).hasMore).isFalse()
    }

    @Test
    fun `fetchArchivePage asks for the largest page of dates before the given day`() = runTest {
        var observedUrl: HttpUrl? = null
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                observedUrl = chain.request().url
                respond(chain.request(), 200, """{"dates":[]}""")
            }
            .build()

        BauhausApi(client).fetchArchivePage(LocalDate.of(2026, 7, 31))

        assertThat(observedUrl?.encodedPath).isEqualTo("/api/archive")
        assertThat(observedUrl?.queryParameter("before")).isEqualTo("2026-07-31")
        assertThat(observedUrl?.queryParameter("limit")).isEqualTo("1000")
    }

    @Test
    fun `fetchArchivePage throws typed http exception`() = runTest {
        val api = BauhausApi(clientResponding(400, """{"error":"limit must be between 1 and 1000"}"""))

        assertFailure { api.fetchArchivePage(LocalDate.of(2026, 7, 31)) }
            .isInstanceOf<BauhausHttpException>()
            .prop(BauhausHttpException::code)
            .isEqualTo(400)
    }

    @Test
    fun `fetchArchivePage wraps mid-body io failures as network exception`() = runTest {
        val api = BauhausApi(clientWithFailingBody(IOException("timeout reading body")))

        assertFailure { api.fetchArchivePage(LocalDate.of(2026, 7, 31)) }
            .isInstanceOf<BauhausNetworkException>()
            .prop(Throwable::isConnectivityFailure)
            .isTrue()
    }

    @Test
    fun `fetchHealth parses the 503 stale body instead of treating it as an error`() = runTest {
        val api = BauhausApi(
            clientResponding(503, """{"status":"stale","date":"2026-07-28","stale_days":3}""")
        )

        val health = api.fetchHealth()

        assertThat(health.status).isEqualTo(ServiceHealth.STATUS_STALE)
        assertThat(health.latestDate).isEqualTo(LocalDate.of(2026, 7, 28))
        assertThat(health.isCurrent).isFalse()
    }

    @Test
    fun `fetchHealth parses a healthy report`() = runTest {
        val api = BauhausApi(clientResponding(200, """{"status":"ok","date":"2026-07-31","stale_days":0}"""))

        assertThat(api.fetchHealth().isCurrent).isTrue()
    }

    @Test
    fun `fetchHealth throws for statuses it cannot interpret`() = runTest {
        val api = BauhausApi(clientResponding(418, ""))

        assertFailure { api.fetchHealth() }.isInstanceOf<BauhausHttpException>()
    }

    private fun clientResponding(code: Int, body: String): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(mockResponseInterceptor(code, body))
        .build()

    private fun clientWithFailingBody(error: IOException): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(failingBody(error))
                .build()
        }
        .build()

    private fun failingBody(error: IOException): ResponseBody = object : ResponseBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = -1L
        override fun source(): BufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = throw error
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()
    }

    private fun mockResponseInterceptor(code: Int, body: String): Interceptor = Interceptor { chain ->
        respond(chain.request(), code, body)
    }

    private fun respond(request: Request, code: Int, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("mock")
        .body(body.toResponseBody())
        .build()
}
