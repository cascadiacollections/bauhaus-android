package com.cascadiacollections.bauhaus.data

import coil3.annotation.ExperimentalCoilApi
import coil3.network.CacheStrategy
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.Options

/**
 * Coil's disk-cache strategy for artwork: keep only images that loaded.
 *
 * Coil 3.6's network fetcher writes the response to its disk cache *before*
 * checking the status code, and [CacheStrategy.DEFAULT] keeps any response that
 * HTTP's rules call cacheable, a `404` included. A kept error is then replayed for
 * that key, with no request, from then on. The preview used to get past one only
 * because its disk key carried the refresh revision, which also stored every
 * page again after each refresh; the key is now the URL alone
 * ([ArchiveImageRequest.diskCacheKey][com.cascadiacollections.bauhaus.ui.ArchiveImageRequest.diskCacheKey]),
 * so errors must not be kept in the first place.
 *
 * This refuses to write anything but a 2xx (or the `304` that refreshes a kept
 * entry), and treats a non-2xx entry already on disk (written by an earlier
 * build) as a miss, so the next view of the page asks the service again.
 */
@OptIn(ExperimentalCoilApi::class)
object SuccessOnlyCacheStrategy : CacheStrategy {

    override suspend fun read(
        cacheResponse: NetworkResponse,
        networkRequest: NetworkRequest,
        options: Options
    ): CacheStrategy.ReadResult = if (cacheResponse.isSuccess()) {
        CacheStrategy.DEFAULT.read(cacheResponse, networkRequest, options)
    } else {
        CacheStrategy.ReadResult(networkRequest)
    }

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options
    ): CacheStrategy.WriteResult = if (networkResponse.isSuccess() || networkResponse.code == HTTP_NOT_MODIFIED) {
        CacheStrategy.DEFAULT.write(cacheResponse, networkRequest, networkResponse, options)
    } else {
        CacheStrategy.WriteResult.DISABLED
    }

    private fun NetworkResponse.isSuccess() = code in HTTP_OK_RANGE

    private val HTTP_OK_RANGE = 200..299
    private const val HTTP_NOT_MODIFIED = 304
}
