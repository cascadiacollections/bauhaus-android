package com.cascadiacollections.bauhaus.data

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import java.time.LocalDate
import java.time.YearMonth
import kotlin.random.Random
import org.junit.Test

/**
 * Validation of `/api/archive`'s `oldest` ([parseArchiveStart]): examples, then
 * seeded property loops whose failure messages name the case.
 */
class ArchiveStartTest {

    private val today = LocalDate.of(2026, 12, 16)

    // ── examples ─────────────────────────────────────────────────────────────

    @Test
    fun `the live value is accepted`() {
        assertThat(parseArchiveStart("2026-11-09", today)).isEqualTo(LocalDate.of(2026, 11, 9))
    }

    @Test
    fun `the floor and today are both accepted`() {
        assertThat(parseArchiveStart(ARCHIVE_START_FLOOR.toString(), today)).isEqualTo(ARCHIVE_START_FLOOR)
        assertThat(parseArchiveStart(today.toString(), today)).isEqualTo(today)
    }

    @Test
    fun `a missing value is not a start`() {
        assertThat(parseArchiveStart(null, today)).isNull()
        assertThat(parseArchiveStart("", today)).isNull()
    }

    @Test
    fun `values that are not exactly yyyy-MM-dd are refused`() {
        listOf(
            "2026-11-9",
            "2026-1-09",
            "26-11-09",
            "2026/11/09",
            "11/09/2026",
            "20261109",
            " 2026-11-09",
            "2026-11-09 ",
            "2026-11-09\n",
            "+2026-11-09",
            "2026-11-09T00:00:00Z",
            "2026-11-09Z",
            "２０２６-１１-０９",
            "٢٠٢٦-١١-٠٩",
            "null",
            "garbage"
        ).forEach { assertThat(parseArchiveStart(it, today), it).isNull() }
    }

    @Test
    fun `days that do not exist are refused`() {
        listOf("2026-02-29", "2026-02-30", "2026-04-31", "2026-13-01", "2026-00-10", "2026-11-00", "2026-11-32")
            .forEach { assertThat(parseArchiveStart(it, today), it).isNull() }
    }

    @Test
    fun `a start before the service existed is refused`() {
        assertThat(parseArchiveStart(ARCHIVE_START_FLOOR.minusDays(1).toString(), today)).isNull()
        assertThat(parseArchiveStart("1970-01-01", today)).isNull()
        assertThat(parseArchiveStart("0000-01-01", today)).isNull()
    }

    @Test
    fun `a start in the future is refused`() {
        assertThat(parseArchiveStart(today.plusDays(1).toString(), today)).isNull()
        assertThat(parseArchiveStart("9999-12-31", today)).isNull()
    }

    @Test
    fun `the fallback itself passes validation`() {
        assertThat(parseArchiveStart(ARCHIVE_START.toString(), today)).isEqualTo(ARCHIVE_START)
    }

    // ── properties ───────────────────────────────────────────────────────────

    @Test
    fun `property - a well-formed day is accepted exactly when it lies between the floor and today`() {
        val random = Random(SEED)
        repeat(CASES) {
            val now = randomDay(random)
            val day = randomDay(random)
            val expected = day.takeIf { !it.isBefore(ARCHIVE_START_FLOOR) && !it.isAfter(now) }

            assertThat(parseArchiveStart(day.toString(), now), "day=$day today=$now").isEqualTo(expected)
        }
    }

    @Test
    fun `property - every day around the window's edges is classified correctly`() {
        // Exhaustive across both edges rather than sampled.
        var day = ARCHIVE_START_FLOOR.minusDays(EDGE_DAYS)
        val last = today.plusDays(EDGE_DAYS)
        while (!day.isAfter(last)) {
            val inWindow = !day.isBefore(ARCHIVE_START_FLOOR) && !day.isAfter(today)
            assertThat(parseArchiveStart(day.toString(), today), day.toString())
                .isEqualTo(if (inWindow) day else null)
            day = day.plusDays(1)
        }
    }

    @Test
    fun `property - every month-day pair is accepted exactly when the calendar has it`() {
        // Years after the floor: common, leap, and a century that is not a leap year.
        val farFuture = LocalDate.of(2101, 1, 1)
        for (year in listOf(2027, 2028, 2100)) {
            for (month in 0..13) {
                for (dayOfMonth in 0..32) {
                    val text = "%04d-%02d-%02d".format(year, month, dayOfMonth)
                    val exists = month in 1..12 && dayOfMonth in 1..YearMonth.of(year, month).lengthOfMonth()
                    val expected = if (exists) LocalDate.of(year, month, dayOfMonth) else null

                    assertThat(parseArchiveStart(text, farFuture), text).isEqualTo(expected)
                }
            }
        }
    }

    @Test
    fun `property - anything accepted is in the window and is exactly the text it came from`() {
        val random = Random(SEED + 1)
        repeat(CASES) {
            val now = randomDay(random)
            val text = mutate(randomDay(random).toString(), random)
            val parsed = parseArchiveStart(text, now) ?: return@repeat

            val case = "text='$text' today=$now"
            assertThat(parsed.toString(), case).isEqualTo(text)
            assertThat(parsed.isBefore(ARCHIVE_START_FLOOR), case).isEqualTo(false)
            assertThat(parsed.isAfter(now), case).isEqualTo(false)
        }
    }

    @Test
    fun `property - a start accepted today stays accepted on every later day`() {
        val random = Random(SEED + 2)
        repeat(CASES) {
            val now = randomDay(random)
            val text = randomDay(random).toString()
            if (parseArchiveStart(text, now) == null) return@repeat

            val later = now.plusDays(random.nextLong(0, 4_000))
            assertThat(parseArchiveStart(text, later), "text=$text today=$now later=$later").isNotNull()
        }
    }

    @Test
    fun `property - random text never throws and is only accepted when it is a canonical day`() {
        val random = Random(SEED + 3)
        val alphabet = "0123456789-+/: TZ٠０x"
        repeat(CASES) {
            val length = random.nextInt(0, 14)
            val text = buildString {
                repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) }
            }
            val parsed = parseArchiveStart(text, LocalDate.MAX)

            if (parsed != null) assertThat(parsed.toString(), "text='$text'").isEqualTo(text)
        }
    }

    /** A day from a decade before the floor to a decade after the live archive. */
    private fun randomDay(random: Random): LocalDate = LocalDate.ofEpochDay(random.nextLong(FIRST_DAY, LAST_DAY))

    /** [text] with one character replaced, inserted or removed, or unchanged. */
    private fun mutate(text: String, random: Random): String {
        val chars = "0123456789- /+T"
        val at = random.nextInt(text.length)
        return when (random.nextInt(4)) {
            0 -> text.substring(0, at) + chars[random.nextInt(chars.length)] + text.substring(at + 1)
            1 -> text.substring(0, at) + chars[random.nextInt(chars.length)] + text.substring(at)
            2 -> text.removeRange(at, at + 1)
            else -> text
        }
    }

    private companion object {
        const val SEED = 20_261_216
        const val CASES = 20_000
        const val EDGE_DAYS = 400L
        val FIRST_DAY = LocalDate.of(2016, 1, 1).toEpochDay()
        val LAST_DAY = LocalDate.of(2036, 12, 31).toEpochDay()
    }
}
