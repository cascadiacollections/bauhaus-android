package com.cascadiacollections.bauhaus.ui

import android.content.Context
import androidx.compose.ui.unit.IntSize
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.cascadiacollections.bauhaus.data.BauhausApi
import java.time.LocalDate

/**
 * How to request [date]'s image, or `null` while it should not be requested yet.
 *
 * [latestDate] is the newest date the *service* has published, not the device's
 * idea of today — see [UiState.latestDate].
 *
 * Every day the service has confirmed loads from its own `/api/<date>` URL, which
 * is immutable, so the cache key `/api/<date>#<revision>` always names the same bytes.
 * The newest page used to load `/api/today` under that key, and `/api/today`
 * is whatever day the service is on *now* — before the day's publish, yesterday's
 * artwork. Coil kept it under today's key for good, so the day's real artwork
 * never appeared on that page.
 *
 * While the newest date is still the clock's guess ([LatestDateStatus.RESOLVING])
 * the page waits rather than load a URL it would load again moments later. If
 * the service cannot confirm it, the page falls back to `/api/today` — kept out
 * of Coil's disk cache, and left to the HTTP cache, which honours its 5-minute TTL.
 */
internal fun archiveImageRequest(
    date: LocalDate,
    latestDate: LocalDate,
    latestDateStatus: LatestDateStatus,
    imageRevision: Int
): ArchiveImageRequest? = when {
    (date != latestDate) || (latestDateStatus == LatestDateStatus.CONFIRMED) -> BauhausApi.imagePath(date).let { path ->
        // Keyed by the URL itself. The old `<date>-<revision>` keys are never read
        // again: entries written under them by earlier builds may hold the wrong
        // day's image, and Coil would serve those forever.
        ArchiveImageRequest(imagePath = path, cacheKey = "$path#$imageRevision")
    }

    latestDateStatus == LatestDateStatus.RESOLVING -> null

    else -> ArchiveImageRequest(
        imagePath = "/api/today",
        cacheKey = "today-$imageRevision",
        diskCacheable = false
    )
}

internal fun neighborPrefetchRequests(
    dates: List<LocalDate>,
    settledPage: Int,
    latestDate: LocalDate,
    latestDateStatus: LatestDateStatus,
    imageRevision: Int
): List<ArchiveImageRequest> {
    if (dates.isEmpty()) return emptyList()
    return sequenceOf(settledPage - 1, settledPage + 1)
        .filter { it in dates.indices }
        .map { dates[it] }
        .distinct()
        .mapNotNull { date ->
            archiveImageRequest(date, latestDate, latestDateStatus, imageRevision)
        }
        .toList()
}

/** A Coil request for [request], sized for the preview card. */
internal fun coilRequest(context: Context, request: ArchiveImageRequest, size: IntSize): ImageRequest =
    ImageRequest.Builder(context)
        .data("${BauhausApi.BASE_URL}${request.imagePath}")
        .size(size.width, size.height)
        .memoryCacheKey(request.cacheKey)
        .apply {
            val diskKey = request.diskCacheKey
            if (diskKey != null) {
                diskCacheKey(diskKey)
            } else {
                diskCachePolicy(CachePolicy.DISABLED)
            }
        }
        .build()
