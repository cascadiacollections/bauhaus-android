package com.cascadiacollections.bauhaus.data

import android.app.Application
import android.graphics.Bitmap
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.prop
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The image half of [BauhausApi]: real encoded bytes through the real decoder,
 * so the cover sizing that keeps a wallpaper sharp (and its memory bounded) is
 * checked on an actual [Bitmap], not only on [scaleToCover]'s arithmetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BauhausApiImageTest {

    private val requests = mutableListOf<Request>()

    @Test
    fun `a large artwork is decoded just big enough to cover the screen`() = runTest {
        val api = BauhausApi(client(200, png(1200, 900)))

        val bitmap = api.fetchImageForDate(DAY, maxWidth = 300, maxHeight = 400)

        // Cover: 400 rows needed, so 900 -> 400 and 1200 -> 533. Not fit-inside (300x225).
        assertThat(bitmap.width to bitmap.height).isEqualTo(533 to 400)
        assertThat(bitmap.config).isEqualTo(Bitmap.Config.ARGB_8888)
        assertThat(requests.single().url.encodedPath).isEqualTo("/api/2026-12-15")
    }

    @Test
    fun `an artwork smaller than the screen is not upscaled`() = runTest {
        val bitmap = BauhausApi(client(200, png(120, 80))).fetchTodayImage(maxWidth = 1080, maxHeight = 2400)

        assertThat(bitmap.width to bitmap.height).isEqualTo(120 to 80)
    }

    @Test
    fun `no target size decodes at the source size`() = runTest {
        val bitmap = BauhausApi(client(200, png(64, 48))).fetchImageForDate(DAY)

        assertThat(bitmap.width to bitmap.height).isEqualTo(64 to 48)
    }

    @Test
    fun `bytes that are not an image are a decode failure, not a retryable fault`() = runTest {
        val api = BauhausApi(client(200, "<html>Worker exceeded CPU</html>".toByteArray()))

        assertFailure { api.fetchImageForDate(DAY, 100, 100) }.isInstanceOf<BauhausDecodeException>()
    }

    @Test
    fun `an image 404 is a typed http failure`() = runTest {
        val api = BauhausApi(client(404, ByteArray(0)))

        assertFailure { api.fetchImageForDate(DAY, 100, 100) }
            .isInstanceOf<BauhausHttpException>()
            .prop(BauhausHttpException::code)
            .isEqualTo(404)
    }

    @Test
    fun `raw bytes come back with the content type, parameters stripped`() = runTest {
        val bytes = png(4, 4)
        val api = BauhausApi(client(200, bytes, contentType = "image/avif; q=1"))

        val (raw, mime) = api.fetchImageRawForDate(DAY)

        assertThat(raw.toList()).isEqualTo(bytes.toList())
        assertThat(mime).isEqualTo("image/avif")
    }

    @Test
    fun `raw bytes without a content type are assumed to be JPEG`() = runTest {
        val (_, mime) = BauhausApi(client(200, png(4, 4), contentType = null)).fetchTodayImageRaw()

        assertThat(mime).isEqualTo("image/jpeg")
        assertThat(requests.single().url.encodedPath).isEqualTo("/api/today")
    }

    @Test
    fun `a raw image 5xx is a typed http failure`() = runTest {
        assertFailure { BauhausApi(client(502, ByteArray(0))).fetchTodayImageRaw() }
            .isInstanceOf<BauhausHttpException>()
    }

    private fun png(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF3366CC.toInt())
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    }

    private fun client(code: Int, body: ByteArray, contentType: String? = "image/png"): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                requests += chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("mock")
                    .apply { contentType?.let { header("Content-Type", it) } }
                    .body(body.toResponseBody())
                    .build()
            }
            .build()

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 12, 15)
    }
}
