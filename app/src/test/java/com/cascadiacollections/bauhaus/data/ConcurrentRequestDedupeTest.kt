package com.cascadiacollections.bauhaus.data

import assertk.assertThat
import assertk.assertions.isEqualTo
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * When the daily worker starts the app's process, the application's startup
 * prefetch and the worker both read `/api/today.json` and then the day's image.
 * On a Pixel 10 (2026-12-17) the fake service saw both pairs side by side: two
 * downloads of the same 3–5 MB image on every cold daily run, because OkHttp's
 * cache only answers once a response is complete.
 *
 * Served over loopback with the live routes' cache headers and a short delay, so
 * the calls overlap the way they do on a phone.
 */
class ConcurrentRequestDedupeTest {

    @get:Rule
    val cacheDir = TemporaryFolder()

    private lateinit var server: ServerSocket
    private val requests = ConcurrentHashMap<String, AtomicInteger>()
    private val inFlight = AtomicInteger()
    private val mostInFlight = AtomicInteger()
    private val day = LocalDate.of(2026, 12, 17)

    @Before
    fun startServer() {
        server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        thread(isDaemon = true, name = "dedupe-test-server") {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: SocketException) {
                    return@thread
                }
                thread(isDaemon = true) { socket.use(::answer) }
            }
        }
    }

    @After
    fun stopServer() {
        server.close()
    }

    private fun answer(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
        val path = reader.readLine().split(" ")[1]
        generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.count()
        requests.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
        mostInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
        Thread.sleep(SERVICE_DELAY_MS)
        inFlight.decrementAndGet()
        val (type, cache, body) = when (path) {
            "/api/today.json" -> Triple(
                "application/json",
                "public, max-age=300",
                """{"published_date":"2026-12-17","title":"t"}""".toByteArray()
            )

            else -> Triple("image/jpeg", "public, max-age=31536000, immutable", ByteArray(IMAGE_BYTES) { 7 })
        }
        val head = listOf(
            "HTTP/1.1 200 OK",
            "Content-Type: $type",
            "Cache-Control: $cache",
            "Content-Length: ${body.size}",
            "Connection: close"
        ).joinToString(separator = CRLF, postfix = CRLF + CRLF)
        socket.getOutputStream().write(head.toByteArray() + body)
        socket.getOutputStream().flush()
    }

    private fun client(): OkHttpClient {
        val port = server.localPort
        return OkHttpClient.Builder()
            .cache(Cache(cacheDir.newFolder("http_cache"), CACHE_SIZE_BYTES))
            .addInterceptor { chain ->
                val url = chain.request().url.newBuilder().scheme("http").host("127.0.0.1").port(port).build()
                chain.proceed(chain.request().newBuilder().url(url).build())
            }
            .build()
    }

    @Test
    fun `prefetch and worker side by side download the day's image once`() = runBlocking(Dispatchers.IO) {
        val api = BauhausApi(client())

        // What the startup prefetch and WallpaperWorker each do on a cold daily run.
        val reads = List(2) {
            async {
                val published = api.fetchTodayMetadata().publishedDate!!
                api.fetchImageRawForDate(published).first.size
            }
        }.awaitAll()

        assertThat(reads).isEqualTo(listOf(IMAGE_BYTES, IMAGE_BYTES))
        assertThat(requests["/api/today.json"]?.get()).isEqualTo(1)
        assertThat(requests["/api/$day"]?.get()).isEqualTo(1)
    }

    @Test
    fun `different days are not held up by each other`() = runBlocking(Dispatchers.IO) {
        val api = BauhausApi(client())

        List(3) { offset -> async { api.fetchImageRawForDate(day.minusDays(offset.toLong())) } }.awaitAll()

        assertThat(requests.values.sumOf { it.get() }).isEqualTo(3)
        assertThat(mostInFlight.get() > 1, name = "requests overlapped").isEqualTo(true)
    }

    private companion object {
        const val CACHE_SIZE_BYTES = 4L * 1024 * 1024
        const val IMAGE_BYTES = 64 * 1024
        const val SERVICE_DELAY_MS = 400L
        val CRLF = "${Char(13)}${Char(10)}"
    }
}
