package com.cascadiacollections.bauhaus.ui

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.data.ARCHIVE_START
import com.cascadiacollections.bauhaus.data.ARCHIVE_START_FLOOR
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Test

/** The date picker offers the archive's days and no others. */
class ArchiveDateRangeTest {

    private val newest = LocalDate.of(2026, 12, 15)

    private fun LocalDate.utcMillis(): Long = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun `the range runs from the archive's first day to the newest published day`() {
        val span = archiveDateRange(newest)

        assertThat(span).isEqualTo(DateSpan(first = ARCHIVE_START, last = newest))
        assertThat(ARCHIVE_START).isEqualTo(LocalDate.of(2026, 11, 9))
    }

    @Test
    fun `the range never reaches past the browse depth`() {
        val farFuture = LocalDate.of(2040, 1, 1)

        val span = archiveDateRange(farFuture)

        assertThat(span.first).isEqualTo(farFuture.minusDays(BauhausViewModel.MAX_BROWSE_DEPTH_DAYS))
        assertThat(span.last).isEqualTo(farFuture)
    }

    @Test
    fun `a clock before the archive's start still offers the newest day`() {
        val early = LocalDate.of(2026, 1, 1)

        assertThat(archiveDateRange(early)).isEqualTo(DateSpan(early, early))
    }

    @Test
    fun `UiState offers the range ending at its latest date`() {
        // Before the publish the newest day is yesterday on the UTC clock; the
        // picker follows latestDate, so it cannot offer the unpublished day.
        val state = UiState(latestDate = newest.minusDays(1))

        assertThat(state.pickableDates.last).isEqualTo(newest.minusDays(1))
        assertThat(state.pickableDates.first).isEqualTo(ARCHIVE_START)
    }

    @Test
    fun `the picker allows exactly the days in the range`() {
        val selectable = archiveSelectableDates(archiveDateRange(newest))

        assertThat(selectable.isSelectableDate(ARCHIVE_START.utcMillis())).isTrue()
        assertThat(selectable.isSelectableDate(newest.utcMillis())).isTrue()
        assertThat(selectable.isSelectableDate(ARCHIVE_START.minusDays(1).utcMillis())).isFalse()
        assertThat(selectable.isSelectableDate(newest.plusDays(1).utcMillis())).isFalse()
        assertThat(selectable.isSelectableDate(newest.minusYears(10).utcMillis())).isFalse()
        assertThat(selectable.isSelectableYear(2026)).isTrue()
        assertThat(selectable.isSelectableYear(2025)).isFalse()
        assertThat(selectable.isSelectableYear(2027)).isFalse()
    }

    @Test
    fun `every day of the archive's first year is checked against the range`() {
        val span = archiveDateRange(newest)
        val selectable = archiveSelectableDates(span)
        var day = LocalDate.of(2026, 1, 1)
        while (day.year == 2026) {
            val expected = !day.isBefore(ARCHIVE_START) && !day.isAfter(newest)
            assertThat(selectable.isSelectableDate(day.utcMillis()), day.toString()).isEqualTo(expected)
            assertThat(day in span, day.toString()).isEqualTo(expected)
            day = day.plusDays(1)
        }
    }

    @Test
    fun `clamp keeps a day inside the range`() {
        val span = archiveDateRange(newest)

        assertThat(span.clamp(LocalDate.of(2020, 5, 5))).isEqualTo(ARCHIVE_START)
        assertThat(span.clamp(newest.plusDays(3))).isEqualTo(newest)
        assertThat(span.clamp(LocalDate.of(2026, 12, 1))).isEqualTo(LocalDate.of(2026, 12, 1))
    }

    @Test
    fun `UiState's reported start moves the range's first day`() {
        val state = UiState(latestDate = newest, archiveStart = LocalDate.of(2026, 10, 1))

        assertThat(state.pickableDates).isEqualTo(DateSpan(LocalDate.of(2026, 10, 1), newest))
    }

    @Test
    fun `a reported start after the newest day still offers the newest day`() {
        val state = UiState(latestDate = newest, archiveStart = newest.plusDays(5))

        assertThat(state.pickableDates).isEqualTo(DateSpan(newest, newest))
    }

    @Test
    fun `the year list reaches back to the floor's year so a late start is listed`() {
        assertThat(pickerYearRange(archiveDateRange(newest))).isEqualTo(ARCHIVE_START_FLOOR.year..2026)
        assertThat(pickerYearRange(DateSpan(LocalDate.of(2026, 5, 1), LocalDate.of(2028, 1, 1))))
            .isEqualTo(2026..2028)
        // A clock before the floor still gives a non-empty range.
        assertThat(pickerYearRange(DateSpan(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 1))))
            .isEqualTo(2025..2025)
    }
}
