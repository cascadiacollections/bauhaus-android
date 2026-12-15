package com.cascadiacollections.bauhaus.data

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isIn
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import kotlin.random.Random
import org.junit.After
import org.junit.Test

/**
 * Property checks for the UTC publish-day contract, over every time zone the
 * JVM knows and many instants, with extra weight near midnight UTC, the 04:00
 * publish, and each zone's DST transitions.
 *
 * Seeded, so a failure names a reproducible case.
 */
class PublishedDayPropertyTest {

    private val originalZone = TimeZone.getDefault()

    @After
    fun restoreZone() {
        TimeZone.setDefault(originalZone)
    }

    @Test
    fun `generated_at names the UTC day of its instant whatever offset it was written in`() {
        val random = Random(SEED)
        for (zoneId in ZONES) {
            val zone = ZoneId.of(zoneId)
            repeat(INSTANTS_PER_ZONE) {
                val instant = interestingInstant(random, zone)
                val written = instant.atZone(zone).toOffsetDateTime()
                val metadata = ArtworkMetadata(
                    date = "ca. 1750",
                    generatedAt = written.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                )

                assertThat(metadata.publishedDate, "generated_at=${metadata.generatedAt} ($zoneId)")
                    .isEqualTo(instant.atOffset(ZoneOffset.UTC).toLocalDate())
            }
        }
    }

    @Test
    fun `published_date wins over a generated_at whose local day differs`() {
        val random = Random(SEED + 1)
        for (zoneId in ZONES) {
            val zone = ZoneId.of(zoneId)
            repeat(INSTANTS_PER_ZONE / 4) {
                val instant = interestingInstant(random, zone)
                val utcDay = instant.atOffset(ZoneOffset.UTC).toLocalDate()
                // An ISO-dated artwork one day off, as a decoy for the last-resort branch.
                val metadata = ArtworkMetadata(
                    date = utcDay.minusDays(1).toString(),
                    generatedAt = instant.atZone(zone).toOffsetDateTime().toString(),
                    publishedDateRaw = utcDay.toString()
                )

                assertThat(metadata.publishedDate, "$instant in $zoneId").isEqualTo(utcDay)
            }
        }
    }

    @Test
    fun `the generated_at day is the UTC day, not the day in the zone it was written in`() {
        // Spot-check the two ends of the offset range around a UTC midnight: a
        // naive LocalDate read of the text would name the wrong day in both.
        val instant = Instant.parse("2026-12-15T00:30:00Z")
        val kiritimati = instant.atZone(ZoneId.of("Pacific/Kiritimati")).toOffsetDateTime().toString()
        val niue = Instant.parse("2026-12-15T23:30:00Z").atZone(ZoneId.of("Pacific/Niue")).toOffsetDateTime().toString()

        assertThat(ArtworkMetadata(generatedAt = kiritimati).publishedDate).isEqualTo(LocalDate.of(2026, 12, 15))
        assertThat(ArtworkMetadata(generatedAt = niue).publishedDate).isEqualTo(LocalDate.of(2026, 12, 15))
    }

    @Test
    fun `serviceToday is the UTC day in every default zone`() {
        for (zoneId in ZONES) {
            TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
            val before = LocalDate.now(ZoneOffset.UTC)
            val actual = serviceToday()
            val after = LocalDate.now(ZoneOffset.UTC)

            assertThat(actual, zoneId).isIn(before, after)
        }
    }

    internal companion object {
        const val SEED = 20261215L
        const val INSTANTS_PER_ZONE = 200

        /** Every region zone the JVM knows, sorted so the seeded walk is stable. */
        val ZONES: List<String> = ZoneId.getAvailableZoneIds().sorted()

        private val START = Instant.parse("2020-01-01T00:00:00Z")
        private val END = Instant.parse("2032-01-01T00:00:00Z")

        /**
         * An instant between 2020 and 2032, half of them within an hour of a
         * boundary that matters: UTC midnight, the 04:00–04:30 UTC publish
         * window, or one of [zone]'s DST transitions.
         */
        fun interestingInstant(random: Random, zone: ZoneId): Instant {
            val uniform = Instant.ofEpochSecond(random.nextLong(START.epochSecond, END.epochSecond))
            val jitter = random.nextLong(-3_600, 3_600)
            return when (random.nextInt(4)) {
                0 -> uniform

                1 -> uniform.atOffset(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant()
                    .plusSeconds(jitter)

                2 -> uniform.atOffset(ZoneOffset.UTC).toLocalDate().atTime(4, 15).toInstant(ZoneOffset.UTC)
                    .plusSeconds(jitter)

                else -> zone.rules.nextTransition(uniform)?.instant?.plusSeconds(jitter) ?: uniform
            }
        }
    }
}
