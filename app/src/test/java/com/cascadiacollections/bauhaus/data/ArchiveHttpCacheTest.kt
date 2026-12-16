package com.cascadiacollections.bauhaus.data

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.test.runTest
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The archive's start rides on `/api/archive` responses, so it is cached exactly
 * as they are: by the shared OkHttp disk cache, under the route's own
 * `Cache-Control`. No second cache, and no extra request for it.
 *
 * Served over loopback with the live route's headers, through an [OkHttpClient]
 * built the way [HttpModule] builds it (a disk [Cache]), with the host rewritten.
 */
class ArchiveHttpCacheTest {

    @get:Rule
    val cacheDir = TemporaryFolder()

    private lateinit var server: ServerSocket
    private val requests = AtomicInteger()

    @Before
    fun startServer() {
        server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        thread(isDaemon = true, name = "archive-test-server") { serve() }
    }

    @After
    fun stopServer() {
        server.close()
    }

    /** Answers every request with an archive page in the live shape and headers. */
    private fun serve() {
        while (true) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            socket.use {
                val reader = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.US_ASCII))
                // Consume the request head; every request gets the same answer.
                generateSequence { reader.readLine() }.takeWhile { line -> line.isNotEmpty() }.count()
                requests.incrementAndGet()
                val body = """{"dates":["2026-12-15","2026-12-14"],"count":2,"total":38,"oldest":"2026-11-09"}"""
                val head = listOf(
                    "HTTP/1.1 200 OK",
                    "Content-Type: application/json",
                    "Cache-Control: public, max-age=300, s-maxage=3600, stale-while-revalidate=604800",
                    """ETag: "archive-v1"""",
                    "Content-Length: ${body.toByteArray().size}",
                    "Connection: close"
                )
                val response = head.joinToString(separator = CRLF, postfix = CRLF + CRLF) + body
                it.getOutputStream().write(response.toByteArray())
                it.getOutputStream().flush()
            }
        }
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

    private val before = LocalDate.of(2026, 12, 16)

    @Test
    fun `a second read of the same page is served from the disk cache`() = runTest {
        val api = BauhausApi(client())

        val first = api.fetchArchivePage(before)
        val second = api.fetchArchivePage(before)

        assertThat(first.oldest).isEqualTo("2026-11-09")
        assertThat(second.oldest).isEqualTo("2026-11-09")
        assertThat(requests.get()).isEqualTo(1)
    }

    @Test
    fun `offline inside max-age the cached start still reads, and an uncached page fails typed`() = runTest {
        val api = BauhausApi(client())
        api.fetchArchivePage(before)
        server.close()

        assertThat(api.fetchArchivePage(before).archiveStart(before)).isEqualTo(LocalDate.of(2026, 11, 9))
        // A page the cache does not hold: the caller sees a connectivity
        // failure, and the picker keeps its fallback start.
        assertFailure { api.fetchArchivePage(before.minusDays(1)) }.isInstanceOf<BauhausNetworkException>()
        assertThat(requests.get()).isEqualTo(1)
    }

    private companion object {
        const val CACHE_SIZE_BYTES = 1024L * 1024
        val CRLF = "${Char(13)}${Char(10)}"
    }
}
