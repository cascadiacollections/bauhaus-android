package com.cascadiacollections.bauhaus.data

import java.time.LocalDate
import java.time.OffsetDateTime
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
fun parseArchiveStart(value: String?, today: LocalDate): LocalDate? = parseIsoDay(value)
    ?.takeIf { !it.isBefore(ARCHIVE_START_FLOOR) && !it.isAfter(today) }

/**
 * [value] as a day when it is exactly `yyyy-MM-dd` in ASCII digits and names a
 * real day; `null` otherwise.
 *
 * `LocalDate.parse` alone is too lenient for service data: its year field takes
 * a sign and up to nine digits, so `+12026-12-16` and `-2026-12-16` parse. A
 * publish day like that would re-anchor browsing thousands of years away.
 */
fun parseIsoDay(value: String?): LocalDate? = value
    ?.takeIf { ISO_DAY.matches(it) }
    ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

/** Starts with an exact `yyyy-MM-dd` date followed by the `T` that opens the time. */
private val ISO_TIMESTAMP_DAY = Regex("([0-9]{4}-[0-9]{2}-[0-9]{2})T.*", RegexOption.DOT_MATCHES_ALL)

/**
 * The UTC calendar day of [value], an ISO-8601 timestamp with an offset
 * (`2026-12-16T04:12:09Z`, `2026-12-16T05:12:09+01:00`), or `null` when it is
 * not one.
 *
 * The timestamp must start with an exact `yyyy-MM-ddT`, and the date the parser
 * reads must be that same date, before the offset moves it to UTC. Without the
 * first check `OffsetDateTime.parse` reads a signed, nine-digit year
 * (`+12026-12-16T04:00:00Z`) or a lowercase `t`; the second rules out anything a
 * parser might read differently from the text. This is the `generated_at`
 * counterpart of bauhaus-tv#11, where fuzzing found `ISO8601DateFormatter`
 * accepting `20E6-12-16T24:00:00Z`.
 */
fun parseUtcDayOfTimestamp(value: String?): LocalDate? {
    val day = value?.let { ISO_TIMESTAMP_DAY.matchEntire(it) }?.groupValues?.get(1)
    val parsed = day?.let { runCatching { OffsetDateTime.parse(value) }.getOrNull() }
    return parsed
        ?.takeIf { it.toLocalDate().toString() == day }
        ?.withOffsetSameInstant(ZoneOffset.UTC)
        ?.toLocalDate()
}
