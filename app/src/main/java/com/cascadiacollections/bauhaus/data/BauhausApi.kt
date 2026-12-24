package com.cascadiacollections.bauhaus.data

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.IOException
import java.nio.ByteBuffer
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Responses are read through [decodeLeniently], which drops a value of the wrong
 * JSON type rather than failing the document.
 *
 * `coerceInputValues` turns an explicit JSON `null` in a non-null field into that
 * field's default. The pipeline copies upstream values through as they come, and
 * the Art Institute of Chicago source has `null` dates and titles; without this a
 * single null failed the whole document.
 */
private val json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

/** Image format negotiation header shared by [BauhausApi] and [HttpModule]. */
internal const val IMAGE_ACCEPT_HEADER = "image/avif, image/webp, image/jpeg"

private const val HTTP_UNAVAILABLE = 503

/** `?limit=` for `/api/archive`: the service's maximum, so one page spans years. */
private const val ARCHIVE_PAGE_LIMIT = 1000

/**
 * Client for the bauhaus Cloudflare Workers service.
 *
 * ## Endpoints used
 *
 * | Route | Returns |
 * |-------|---------|
 * | `GET /api/today` | Today's stylized image (content-negotiated) |
 * | `GET /api/today.json` | Today's [ArtworkMetadata] |
 * | `GET /api/YYYY-MM-DD` | Archive image (immutable cache) |
 * | `GET /api/YYYY-MM-DD.json` | Archive [ArtworkMetadata] |
 * | `GET /api/archive` | Dates that have artwork, and the archive's `oldest` — see [fetchArchivePage] |
 * | `GET /api/health` | Publish freshness — see [fetchHealth] |
 *
 * ## Format Negotiation
 *
 * The `Accept` header requests AVIF > WebP > JPEG. The service picks the best
 * pre-generated variant and falls back to JPEG when others are unavailable.
 * The `?format=` override is deliberately not used: it rejects unknown values
 * with `400`, and `Accept` already expresses everything the app needs.
 *
 * ## Caching & COGs
 *
 * Pass the shared [OkHttpClient] from [HttpModule] so that the disk cache
 * deduplicates requests. `/api/today*` responses carry `max-age=300`, so opening
 * the app, previewing the image, and tapping "Set Now" in quick succession costs
 * at most **one** service request. Every response also carries an `ETag`, so once
 * the 5-minute window lapses OkHttp revalidates conditionally and the service
 * answers `304` without re-sending the body.
 *
 * Date-keyed routes are `immutable` with a one-year TTL, so archived artwork is
 * fetched exactly once per device.
 *
 * @param client Shared [OkHttpClient] with disk cache — obtain via [HttpModule.create].
 */
open class BauhausApi(private val client: OkHttpClient) : BauhausApiClient {

    /**
     * One request per path at a time, so a second caller waits for the first and is
     * then answered by the HTTP cache instead of the service.
     *
     * OkHttp's cache only helps once a response is complete; two calls for the same
     * URL that overlap both go to the network. They did, every time the daily
     * [WallpaperWorker][com.cascadiacollections.bauhaus.worker.WallpaperWorker] started
     * the app's process: the application's startup prefetch and the worker each read
     * `/api/today.json` and then downloaded the same 3–5 MB image, side by side
     * (seen on a Pixel 10, 2026-12-17). A cold launch also read `today.json` twice,
     * prefetch and screen at once.
     *
     * Keyed by path, so the map holds one small entry per route ever read: the
     * archive's days, at most.
     */
    private val pathLocks = ConcurrentHashMap<String, Mutex>()

    private suspend fun <T> onePerPath(path: String, block: suspend () -> T): T =
        pathLocks.computeIfAbsent(path) { Mutex() }.withLock { block() }

    companion object {
        const val BASE_URL = "https://bauhaus.cascadiacollections.workers.dev"
        private val ISO_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

        /** Path of the stylized image for [date]. */
        fun imagePath(date: LocalDate): String = "/api/${date.format(ISO_DATE_FORMAT)}"

        /** Path of the metadata document for [date]. */
        fun metadataPath(date: LocalDate): String = "${imagePath(date)}.json"
    }

    /**
     * Fetches today's artwork as a [Bitmap], optionally downsampled to the
     * smallest size that still covers [maxWidth] x [maxHeight] pixels.
     *
     * Downsampling prevents OOM on high-resolution source images and reduces
     * memory pressure — especially important in the background [WallpaperWorker][com.cascadiacollections.bauhaus.worker.WallpaperWorker]
     * where there is no UI to reclaim memory from.
     *
     * @param maxWidth  Target width in pixels (0 = no downsampling).
     * @param maxHeight Target height in pixels (0 = no downsampling).
     * @return Decoded bitmap, sized to cover the requested bounds (see [scaleToCover]).
     * @throws BauhausDecodeException if the response is not a decodable image.
     */
    override suspend fun fetchTodayImage(maxWidth: Int, maxHeight: Int): Bitmap = fetchImageForPath(
        imagePath = "/api/today",
        maxWidth = maxWidth,
        maxHeight = maxHeight
    )

    override suspend fun fetchImageForDate(date: LocalDate, maxWidth: Int, maxHeight: Int): Bitmap = fetchImageForPath(
        imagePath = imagePath(date),
        maxWidth = maxWidth,
        maxHeight = maxHeight
    )

    private suspend fun fetchImageForPath(imagePath: String, maxWidth: Int, maxHeight: Int): Bitmap =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("$BASE_URL$imagePath")
                .header("Accept", IMAGE_ACCEPT_HEADER)
                .build()

            val bytes = onePerPath(imagePath) {
                try {
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw BauhausHttpException(response.code, imagePath)
                        val body = response.body
                        body.bytes()
                    }
                } catch (e: BauhausDataException) {
                    throw e
                } catch (e: IOException) {
                    throw BauhausNetworkException(imagePath, e)
                }
            }

            decodeSampled(imagePath, bytes, maxWidth, maxHeight)
        }

    /**
     * Fetches today's artwork as raw bytes, preserving the original format
     * (AVIF, WebP, or JPEG) negotiated by the service.
     *
     * @return The image bytes paired with the MIME type from the `Content-Type` header.
     */
    override suspend fun fetchTodayImageRaw(): Pair<ByteArray, String> = withContext(Dispatchers.IO) {
        onePerPath("/api/today") { fetchImageRawForPath("/api/today") }
    }

    override suspend fun fetchImageRawForDate(date: LocalDate): Pair<ByteArray, String> = withContext(Dispatchers.IO) {
        val path = imagePath(date)
        onePerPath(path) { fetchImageRawForPath(path) }
    }

    private fun fetchImageRawForPath(path: String): Pair<ByteArray, String> {
        val request = Request.Builder()
            .url("$BASE_URL$path")
            .header("Accept", IMAGE_ACCEPT_HEADER)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw BauhausHttpException(response.code, path)
                val body = response.body
                val mimeType = response.header("Content-Type")
                    ?.substringBefore(";")
                    ?.trim()
                    .takeUnless { it.isNullOrBlank() }
                    ?: "image/jpeg"
                val bytes = body.bytes()
                bytes to mimeType
            }
        } catch (e: BauhausDataException) {
            throw e
        } catch (e: IOException) {
            throw BauhausNetworkException(path, e)
        }
    }

    /**
     * Fetches today's artwork metadata.
     *
     * This is a lightweight JSON call and is safe to call on every app open. The
     * service caches the response for 5 minutes and serves an `ETag`, so repeat
     * calls are either a local cache hit or a `304`.
     */
    override suspend fun fetchTodayMetadata(): ArtworkMetadata = fetchMetadataForPath("/api/today.json")

    override suspend fun fetchMetadataForDate(date: LocalDate): ArtworkMetadata =
        fetchMetadataForPath(metadataPath(date))

    private suspend fun fetchMetadataForPath(path: String): ArtworkMetadata = withContext(Dispatchers.IO) {
        onePerPath(path) {
            val request = Request.Builder()
                .url("$BASE_URL$path")
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw BauhausHttpException(response.code, path)
                    val body = response.body.string()
                    try {
                        json.decodeLeniently(ArtworkMetadata.serializer(), body)
                    } catch (e: Exception) {
                        throw BauhausDecodeException(path, e)
                    }
                }
            } catch (e: BauhausDataException) {
                throw e
            } catch (e: IOException) {
                throw BauhausNetworkException(path, e)
            }
        }
    }

    /**
     * Reads one page of the archive index: the dates strictly before [before]
     * that have published artwork, newest first.
     *
     * This is what the archive pager walks instead of guessing. Publishing has
     * gaps — days whose pipeline run failed have no artwork — so "yesterday
     * exists" says nothing about the day before it, and probing day by day would
     * both cost a request per day and stop at the first gap.
     *
     * Pages are as large as the service allows ([ARCHIVE_PAGE_LIMIT]), so the
     * pager's two-year jump limit is covered by a single request. Paging is keyed
     * by date rather than an opaque cursor, so the URL for a given `before` is
     * stable and the response caches like any other.
     */
    override suspend fun fetchArchivePage(before: LocalDate): ArchiveIndexPage = withContext(Dispatchers.IO) {
        val path = "/api/archive?limit=$ARCHIVE_PAGE_LIMIT&before=${before.format(ISO_DATE_FORMAT)}"
        onePerPath(path) {
            val request = Request.Builder()
                .url("$BASE_URL$path")
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw BauhausHttpException(response.code, path)
                    val body = response.body.string()
                    try {
                        json.decodeLeniently(ArchiveIndexPage.serializer(), body)
                    } catch (e: Exception) {
                        throw BauhausDecodeException(path, e)
                    }
                }
            } catch (e: BauhausDataException) {
                throw e
            } catch (e: IOException) {
                throw BauhausNetworkException(path, e)
            }
        }
    }

    /**
     * Reads `GET /api/health` — the service's own view of whether it is current.
     *
     * The endpoint answers `503` for both "stale" and "unhealthy", and both of
     * those carry a useful JSON body, so a non-2xx status is *not* an error here.
     * Only a status outside {200, 503} or an unparseable body is.
     *
     * `Cache-Control: no-store` on this route means every call reaches the
     * service, so it is used only after something else has already failed —
     * never on the startup path.
     */
    override suspend fun fetchHealth(): ServiceHealth = withContext(Dispatchers.IO) {
        val path = "/api/health"
        val request = Request.Builder()
            .url("$BASE_URL$path")
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if ((!response.isSuccessful) && (response.code != HTTP_UNAVAILABLE)) {
                    throw BauhausHttpException(response.code, path)
                }
                val body = response.body.string()
                try {
                    json.decodeLeniently(ServiceHealth.serializer(), body)
                } catch (e: Exception) {
                    throw BauhausDecodeException(path, e)
                }
            }
        } catch (e: BauhausDataException) {
            throw e
        } catch (e: IOException) {
            throw BauhausNetworkException(path, e)
        }
    }
}

/**
 * Decodes [bytes] into a [Bitmap], scaled down to just cover [maxWidth] x
 * [maxHeight] when both are > 0 (see [scaleToCover]).
 *
 * Uses [ImageDecoder] rather than [android.graphics.BitmapFactory] for three reasons that all
 * matter for artwork destined to become a wallpaper:
 *
 * - **Exact scaling.** `BitmapFactory.inSampleSize` only halves, so the result
 *   landed anywhere between 1x and 2x the requested size.
 *   [ImageDecoder.setTargetSize] scales to the size actually asked for.
 * - **Colour depth.** The previous decode forced `RGB_565`, which is 16-bit and
 *   bands visibly across the flat fields and gradients this artwork is made of.
 *   [ImageDecoder] produces `ARGB_8888` and preserves the encoded colour space,
 *   so wide-gamut sources survive to the wallpaper.
 * - **AVIF.** The `Accept` header asks for AVIF first; [ImageDecoder] decodes it
 *   natively.
 *
 * The allocator is forced to software because
 * [WallpaperManager.setBitmap][android.app.WallpaperManager.setBitmap] and
 * `Bitmap.compress` cannot read a hardware bitmap.
 *
 * A failure is a [BauhausDecodeException] for [endpoint]: the service answered,
 * but with bytes that are not an image, which no retry will fix. Callers tell
 * that apart from a request that never completed.
 */
private fun decodeSampled(endpoint: String, bytes: ByteArray, maxWidth: Int, maxHeight: Int): Bitmap {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    return try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (maxWidth > 0 && maxHeight > 0) {
                val (targetWidth, targetHeight) = scaleToCover(
                    sourceWidth = info.size.width,
                    sourceHeight = info.size.height,
                    maxWidth = maxWidth,
                    maxHeight = maxHeight
                )
                decoder.setTargetSize(targetWidth, targetHeight)
            }
        }
    } catch (e: IOException) {
        throw BauhausDecodeException(endpoint, e)
    }
}

/**
 * Smallest size that still covers [maxWidth] x [maxHeight], keeping the source
 * aspect ratio. Never upscales — a source that does not cover the target is
 * returned at its own size, because inventing pixels only costs memory.
 *
 * Cover, not fit: [WallpaperManager][android.app.WallpaperManager] scales a
 * bitmap until it fills the screen and crops the overflow. A bitmap that only
 * fits inside the target is stretched back up by the system. A 3995x2303
 * artwork fitted into a 1080x2400 phone was 1080x623, so the wallpaper was 623
 * rows stretched across 2400.
 */
internal fun scaleToCover(sourceWidth: Int, sourceHeight: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
    if (sourceWidth <= 0 || sourceHeight <= 0) return maxWidth to maxHeight
    val scale = maxOf(
        maxWidth.toDouble() / sourceWidth,
        maxHeight.toDouble() / sourceHeight
    )
    return if (scale >= 1.0) {
        sourceWidth to sourceHeight
    } else {
        maxOf(1, (sourceWidth * scale).roundToInt()) to maxOf(1, (sourceHeight * scale).roundToInt())
    }
}
