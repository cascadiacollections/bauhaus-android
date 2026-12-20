package com.cascadiacollections.bauhaus.ui

import android.app.Application
import androidx.compose.ui.unit.IntSize
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNull
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.network.CacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import com.cascadiacollections.bauhaus.data.SuccessOnlyCacheStrategy
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Coil's disk cache under the preview pager, with a real [ImageLoader], disk cache
 * and OkHttp network fetcher in front of a scripted service.
 *
 * The refresh revision was part of the disk key, although dated URLs never
 * change, so every pull-to-refresh stored each page viewed after it once more
 * (and fetched it again once OkHttp's 50 MB cache no longer had it). The key is
 * now the URL alone. The revision was also the only way past an error Coil had
 * kept on disk: Coil 3.6 writes the response before it checks the status, and
 * replays a cached `404` with no request. So errors are no longer kept at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoilApi::class)
class ArchiveImageDiskCacheTest {

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val day = LocalDate.of(2026, 12, 1)
    private val size = IntSize(64, 64)
    private val cacheDir = context.cacheDir.resolve("archive_image_disk_cache_test")
    private val requests = AtomicInteger()

    /** Status codes the scripted service answers with, in order; 200 once they run out. */
    private val script = ArrayDeque<Int>()

    private val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            requests.incrementAndGet()
            val code = script.removeFirstOrNull() ?: 200
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("scripted")
                .header("Cache-Control", "public, max-age=31536000, immutable")
                .body(if (code == 200) PNG.toResponseBody(PNG_TYPE) else ERROR_BODY.toResponseBody(JSON_TYPE))
                .build()
        }
        .build()

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    /** A fresh loader (empty memory cache) over the same disk cache: what a new process gets. */
    private fun newLoader(strategy: CacheStrategy = SuccessOnlyCacheStrategy): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { client }, cacheStrategy = { strategy })) }
            .diskCache { DiskCache.Builder().directory(cacheDir.toOkioPath()).maxSizeBytes(MAX_DISK).build() }
            .build()

    private fun load(loader: ImageLoader, revision: Int): ImageResult = runBlocking {
        val page = archiveImageRequest(day, day, LatestDateStatus.CONFIRMED, revision)!!
        loader.execute(coilRequest(context, page, size))
    }

    @Test
    fun `revisions of a dated page share one disk entry but not one memory entry`() {
        val before = archiveImageRequest(day, day, LatestDateStatus.CONFIRMED, imageRevision = 0)!!
        val after = archiveImageRequest(day, day, LatestDateStatus.CONFIRMED, imageRevision = 7)!!

        assertThat(coilRequest(context, after, size).diskCacheKey)
            .isEqualTo(coilRequest(context, before, size).diskCacheKey)
        assertThat(coilRequest(context, after, size).memoryCacheKey)
            .isNotEqualTo(coilRequest(context, before, size).memoryCacheKey)
    }

    @Test
    fun `the today route still stays out of the disk cache`() {
        val today = archiveImageRequest(day, day, LatestDateStatus.UNCONFIRMED, imageRevision = 3)!!

        assertThat(today.diskCacheKey).isNull()
        assertThat(coilRequest(context, today, size).diskCachePolicy).isEqualTo(CachePolicy.DISABLED)
    }

    @Test
    fun `Coil's default strategy replays a cached 404 without asking again`() {
        // The reason for SuccessOnlyCacheStrategy; if this starts failing, Coil changed upstream.
        // (A 503 is not cacheable by HTTP's rules, so the default strategy drops that one.)
        script += 404
        assertThat(load(newLoader(CacheStrategy.DEFAULT), revision = 0)).isInstanceOf<ErrorResult>()

        assertThat(load(newLoader(CacheStrategy.DEFAULT), revision = 0)).isInstanceOf<ErrorResult>()
        assertThat(requests.get()).isEqualTo(1)
    }

    @Test
    fun `an error is not kept, so the page loads once the service has it`() {
        script += 404
        assertThat(load(newLoader(), revision = 0)).isInstanceOf<ErrorResult>()

        assertThat(load(newLoader(), revision = 0)).isInstanceOf<SuccessResult>()
        assertThat(requests.get()).isEqualTo(2)
    }

    @Test
    fun `an error entry left on disk by an earlier build is asked again`() {
        script += 404
        load(newLoader(CacheStrategy.DEFAULT), revision = 0)

        assertThat(load(newLoader(), revision = 0)).isInstanceOf<SuccessResult>()
        assertThat(load(newLoader(), revision = 0)).isInstanceOf<SuccessResult>()
        assertThat(requests.get()).isEqualTo(2)
    }

    @Test
    fun `refreshes reload a dated page from disk without a download or a second copy`() {
        val loader = newLoader()
        listOf(0, 1, 2).forEach { revision ->
            assertThat(load(loader, revision), name = "revision $revision").isInstanceOf<SuccessResult>()
        }
        val onDisk = loader.diskCache!!.size

        assertThat(requests.get()).isEqualTo(1)
        assertThat(load(newLoader(), revision = 5)).isInstanceOf<SuccessResult>()
        assertThat(loader.diskCache!!.size).isEqualTo(onDisk)
        assertThat(requests.get()).isEqualTo(1)
    }

    private companion object {
        const val MAX_DISK = 10L * 1024 * 1024
        val PNG_TYPE = "image/png".toMediaType()
        val JSON_TYPE = "application/json".toMediaType()
        const val ERROR_BODY = """{"error":"unavailable"}"""

        /** A 1x1 PNG. */
        val PNG: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg=="
        )
    }
}
