package com.cascadiacollections.bauhaus.data

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.random.Random
import org.junit.Test

/**
 * The service's dates are parsed strictly: an exact `yyyy-MM-dd`, or a
 * timestamp that starts with one. `java.time` alone reads a signed year of up to
 * nine digits, so `+12026-12-16` would anchor browsing ten thousand years ahead.
 *
 * The junk cases mirror bauhaus-tv#11, where fuzzing found
 * `ISO8601DateFormatter` accepting `20E6-12-16T24:00:00Z`. The fuzz loops are
 * seeded, so a failure message names a reproducible case.
 */
class StrictDateParsingTest {

    // ── parseIsoDay ───────────────────────────────────────────────────────────

    @Test
    fun `an exact ISO day parses`() {
        assertThat(parseIsoDay("2026-12-16")).isEqualTo(LocalDate.of(2026, 12, 16))
        assertThat(parseIsoDay("2028-02-29")).isEqualTo(LocalDate.of(2028, 2, 29))
    }

    @Test
    fun `days java time would read with a sign or extra year digits are refused`() {
        for (junk in listOf("+12026-12-16", "-2026-12-16", "+999999999-12-31", "12026-12-16", "20E6-12-16")) {
            assertThat(parseIsoDay(junk), junk).isNull()
        }
    }

    @Test
    fun `days that are not real or not exactly the format are refused`() {
        val junk = listOf(
            null, "", "2026-02-30", "2026-13-01", "2026-12-16T00:00:00Z", " 2026-12-16",
            "2026-12-16 ", "2026-1-16", "2026/12/16", "٢٠٢٦-12-16"
        )
        for (value in junk) {
            assertThat(parseIsoDay(value), "$value").isNull()
        }
    }

    // ── parseUtcDayOfTimestamp ────────────────────────────────────────────────

    @Test
    fun `a UTC timestamp names its own day`() {
        assertThat(parseUtcDayOfTimestamp("2026-12-16T04:12:09Z")).isEqualTo(LocalDate.of(2026, 12, 16))
        assertThat(parseUtcDayOfTimestamp("2026-12-16T04:12:09.123456Z")).isEqualTo(LocalDate.of(2026, 12, 16))
    }

    @Test
    fun `an offset timestamp names the UTC day of its instant`() {
        assertThat(parseUtcDayOfTimestamp("2026-12-16T01:00:00+05:00")).isEqualTo(LocalDate.of(2026, 12, 15))
        assertThat(parseUtcDayOfTimestamp("2026-12-15T20:00:00-05:00")).isEqualTo(LocalDate.of(2026, 12, 16))
    }

    @Test
    fun `the bauhaus-tv fuzz finds and their java time cousins are refused`() {
        val junk = listOf(
            "20E6-12-16T24:00:00Z",
            "2026-12-16T24:00:00Z",
            "+12026-12-16T04:00:00Z",
            "-2026-12-16T04:00:00Z",
            "+999999999-12-31T23:59:59Z",
            "2026-12-16t04:00:00z",
            "2026-12-16T04:00:00",
            "2026-02-30T04:00:00Z",
            "2026-12-16",
            "2026-12-16T",
            "T04:00:00Z",
            ""
        )
        for (value in junk) {
            assertThat(parseUtcDayOfTimestamp(value), value).isNull()
        }
    }

    // ── the fields that use them ──────────────────────────────────────────────

    @Test
    fun `a junk published_date falls through to generated_at`() {
        val metadata = ArtworkMetadata(publishedDateRaw = "+12026-12-16", generatedAt = "2026-12-16T04:12:09Z")
        assertThat(metadata.publishedDate).isEqualTo(LocalDate.of(2026, 12, 16))
    }

    @Test
    fun `a junk generated_at falls through to an ISO date`() {
        val metadata = ArtworkMetadata(generatedAt = "+12026-12-16T04:00:00Z", date = "2026-12-15")
        assertThat(metadata.publishedDate).isEqualTo(LocalDate.of(2026, 12, 15))
    }

    @Test
    fun `only junk leaves the publish day unknown`() {
        val metadata = ArtworkMetadata(
            publishedDateRaw = "-2026-12-16",
            generatedAt = "20E6-12-16T24:00:00Z",
            date = "+2026-12-16"
        )
        assertThat(metadata.publishedDate).isNull()
    }

    @Test
    fun `a published_date with surrounding space is still read`() {
        // Trimmed before the strict check, as before.
        assertThat(ArtworkMetadata(publishedDateRaw = " 2026-12-16\n").publishedDate)
            .isEqualTo(LocalDate.of(2026, 12, 16))
    }

    @Test
    fun `a health report with a signed year has no latest date`() {
        assertThat(ServiceHealth(status = "stale", date = "+12026-12-16").latestDate).isNull()
        assertThat(ServiceHealth(status = "stale", date = "2026-12-15").latestDate)
            .isEqualTo(LocalDate.of(2026, 12, 15))
    }

    @Test
    fun `archive entries with a signed year are dropped`() {
        val page = ArchiveIndexPage(dates = listOf("2026-12-16", "+12026-12-15", "-2026-12-14", "2026-12-13"))
        assertThat(page.publishedDates).containsExactly(LocalDate.of(2026, 12, 16), LocalDate.of(2026, 12, 13))
    }

    // ── fuzz ──────────────────────────────────────────────────────────────────

    @Test
    fun `fuzzed timestamps either name a day next to their written date or nothing`() {
        val random = Random(SEED)
        repeat(FUZZ_CASES) { case ->
            val input = fuzzTimestamp(random)
            val day = parseUtcDayOfTimestamp(input) ?: return@repeat
            val written = LocalDate.parse(input.substring(0, ISO_DAY_LENGTH))
            assertThat(input[ISO_DAY_LENGTH] == 'T', "case $case: $input").isTrue()
            // An offset moves the instant at most 18 hours, so at most one day.
            assertThat(
                !day.isBefore(written.minusDays(1)) && !day.isAfter(written.plusDays(1)),
                "case $case: $input -> $day"
            ).isTrue()
        }
    }

    @Test
    fun `fuzzed days parse only when they print back the same`() {
        val random = Random(SEED + 1)
        repeat(FUZZ_CASES) { case ->
            val input = mutate(random, VALID_DAY_SEEDS.random(random))
            val day = parseIsoDay(input) ?: return@repeat
            assertThat(day.toString(), "case $case: $input").isEqualTo(input)
        }
    }

    @Test
    fun `every well-formed timestamp in the four-digit years parses to its UTC day`() {
        val random = Random(SEED + 2)
        repeat(FUZZ_CASES) { case ->
            val instant = Instant.ofEpochSecond(random.nextLong(MIN_EPOCH_SECOND, MAX_EPOCH_SECOND))
            val offset = ZoneOffset.ofTotalSeconds(random.nextInt(-MAX_OFFSET_SECONDS, MAX_OFFSET_SECONDS + 1))
            val written = instant.atOffset(offset).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            assertThat(parseUtcDayOfTimestamp(written), "case $case: $written")
                .isEqualTo(instant.atOffset(ZoneOffset.UTC).toLocalDate())
        }
    }

    private fun fuzzTimestamp(random: Random): String = if (random.nextInt(4) == 0) {
        buildString { repeat(random.nextInt(1, 30)) { append(ALPHABET.random(random)) } }
    } else {
        mutate(random, VALID_TIMESTAMP_SEEDS.random(random))
    }

    /** One to three character edits: replace, insert, or delete. */
    private fun mutate(random: Random, seed: String): String {
        val chars = seed.toMutableList()
        repeat(random.nextInt(1, 4)) {
            val at = random.nextInt(chars.size + 1)
            when (random.nextInt(3)) {
                0 -> if (at < chars.size) chars[at] = ALPHABET.random(random)
                1 -> chars.add(at, ALPHABET.random(random))
                else -> if (at < chars.size && chars.size > 1) chars.removeAt(at)
            }
        }
        return chars.joinToString("")
    }

    private companion object {
        const val SEED = 20261216
        const val FUZZ_CASES = 20_000
        const val ISO_DAY_LENGTH = 10
        const val MAX_OFFSET_SECONDS = 18 * 3600
        val MIN_EPOCH_SECOND = LocalDate.of(1, 1, 2).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
        val MAX_EPOCH_SECOND = LocalDate.of(9999, 12, 30).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
        const val ALPHABET = "0123456789-+:.TtZzE ٠ /"
        val VALID_TIMESTAMP_SEEDS = listOf(
            "2026-12-16T04:12:09Z",
            "2026-12-16T04:12:09.481516Z",
            "2026-12-16T04:12:09+00:00",
            "2026-12-31T23:59:59-18:00",
            "2026-01-01T00:00:00+18:00",
            "2028-02-29T12:00:00+05:30"
        )
        val VALID_DAY_SEEDS = listOf("2026-12-16", "2028-02-29", "2026-11-09", "0001-01-01", "9999-12-31")
    }
}
