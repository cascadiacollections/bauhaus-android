package com.cascadiacollections.bauhaus.data

import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The date the bauhaus service would currently call "today".
 *
 * The service keys every artwork by **UTC** date — `datePath()` in the Worker
 * splits a `YYYY-MM-DD` key straight out of the pipeline's `utc_today()`. A
 * device-local `LocalDate.now()` therefore names a different day than the service
 * does for part of every day: it runs ahead east of UTC and behind west of it. In
 * UTC+13 that meant thirteen hours a day where `/api/<local today>.json` was a
 * guaranteed `404`.
 *
 * This is the best guess available before the service has answered. Once
 * `/api/today.json` returns, [ArtworkMetadata.publishedDate] is authoritative and
 * should replace it — it also accounts for the window between 00:00 UTC and the
 * 04:00 UTC publish run, which no clock arithmetic can predict.
 */
fun serviceToday(): LocalDate = LocalDate.now(ZoneOffset.UTC)

/**
 * The first day the service has artwork for, when the service has not said: the
 * oldest date `/api/archive` listed on 2026-12-15. `/api/2026-11-08.json` and
 * every earlier day are `404`.
 *
 * The Worker reports the real start as `oldest` on every `/api/archive` page
 * (bauhaus#229), and the app prefers that ([parseArchiveStart],
 * [ArchiveIndex.reportedStart]). This is the fallback for when no page has been
 * read yet, the request failed, or the field is missing or fails validation.
 */
val ARCHIVE_START: LocalDate = LocalDate.of(2026, 11, 9)

/**
 * No artwork can be older than the service: the bauhaus repository was created
 * on 2026-03-14. A reported archive start before this is not believed.
 */
val ARCHIVE_START_FLOOR: LocalDate = LocalDate.of(2026, 3, 14)

/** Exactly `yyyy-MM-dd` in ASCII digits: no sign, no time, no surrounding space. */
private val ISO_DAY = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

/**
 * The `oldest` field of an `/api/archive` page as the archive's first day, or
 * `null` when it should not be believed:
 *
 * - missing, or not exactly `yyyy-MM-dd`;
 * - not a real day (`2026-02-30`);
 * - before [ARCHIVE_START_FLOOR];
 * - after [today], the service's UTC day ([serviceToday]). The archive cannot
 *   start in the future, so a later value is a bad response or a device clock
 *   that is behind; either way the fallback is safer.
 *
 * Callers fall back to [ARCHIVE_START] on `null`.
 */
fun parseArchiveStart(value: String?, today: LocalDate): LocalDate? = value
    ?.takeIf { ISO_DAY.matches(it) }
    ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    ?.takeIf { !it.isBefore(ARCHIVE_START_FLOOR) && !it.isAfter(today) }
