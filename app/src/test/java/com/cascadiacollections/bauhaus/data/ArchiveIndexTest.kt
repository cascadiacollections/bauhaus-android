package com.cascadiacollections.bauhaus.data

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ArchiveIndexTest {

    private val oct4 = LocalDate.of(2026, 10, 4)

    /** The live archive's newest stretch: no 2026-10-02. */
    private val published = listOf(
        LocalDate.of(2026, 10, 4),
        LocalDate.of(2026, 10, 3),
        LocalDate.of(2026, 10, 1),
        LocalDate.of(2026, 9, 30),
        LocalDate.of(2026, 9, 29)
    )

    /** Serves [published] in pages of [pageSize], recording each `before`. */
    private class FakeArchive(
        private val dates: List<LocalDate>,
        private val pageSize: Int,
        var oldest: String? = null
    ) {
        val requests = mutableListOf<LocalDate>()
        var failNext = false

        suspend fun page(before: LocalDate): ArchiveIndexPage {
            requests += before
            if (failNext) {
                failNext = false
                throw BauhausNetworkException("/api/archive", IOException("offline"))
            }
            val eligible = dates.filter { it.isBefore(before) }
            val page = eligible.take(pageSize)
            return ArchiveIndexPage(
                dates = page.map(LocalDate::toString),
                next = if (eligible.size > page.size) "/api/archive?before=${page.last()}" else null,
                oldest = oldest
            )
        }
    }

    @Test
    fun `the newest day before a gap is the day before the gap`() = runTest {
        val index = ArchiveIndex(FakeArchive(published, pageSize = 100)::page)

        assertThat(index.newestBefore(LocalDate.of(2026, 10, 3))).isEqualTo(LocalDate.of(2026, 10, 1))
    }

    @Test
    fun `nothing before the archive's first day`() = runTest {
        val index = ArchiveIndex(FakeArchive(published, pageSize = 100)::page)

        assertThat(index.newestBefore(LocalDate.of(2026, 9, 29))).isNull()
    }

    @Test
    fun `walking back costs one request while the read pages cover it`() = runTest {
        val archive = FakeArchive(published, pageSize = 100)
        val index = ArchiveIndex(archive::page)

        var cursor: LocalDate? = oct4
        val walked = mutableListOf<LocalDate>()
        while (cursor != null) {
            cursor = index.newestBefore(cursor)?.also { walked += it }
        }

        assertThat(walked).containsExactly(*published.drop(1).toTypedArray())
        assertThat(archive.requests).containsExactly(oct4)
    }

    @Test
    fun `pages are followed down as far as the question needs`() = runTest {
        val archive = FakeArchive(published, pageSize = 2)
        val index = ArchiveIndex(archive::page)

        val span = index.publishedBetween(from = LocalDate.of(2026, 9, 29), until = oct4)

        assertThat(span).containsExactly(*published.drop(1).toTypedArray())
        assertThat(archive.requests).containsExactly(oct4, LocalDate.of(2026, 10, 1))
    }

    @Test
    fun `a span excludes days that were never published`() = runTest {
        val index = ArchiveIndex(FakeArchive(published, pageSize = 100)::page)

        val span = index.publishedBetween(from = LocalDate.of(2026, 10, 1), until = oct4)

        assertThat(span).containsExactly(LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 1))
    }

    @Test
    fun `a failed read is retried from where it stopped`() = runTest {
        val archive = FakeArchive(published, pageSize = 2)
        val index = ArchiveIndex(archive::page)
        index.newestBefore(oct4)
        archive.failNext = true

        assertFailure { index.newestBefore(LocalDate.of(2026, 10, 1)) }.isInstanceOf<BauhausNetworkException>()
        val next = index.newestBefore(LocalDate.of(2026, 10, 1))

        assertThat(next).isEqualTo(LocalDate.of(2026, 9, 30))
        assertThat(archive.requests).hasSize(3)
    }

    @Test
    fun `a failed restart from a newer date keeps previously cached pages`() = runTest {
        val archive = FakeArchive(published, pageSize = 100)
        val index = ArchiveIndex(archive::page)
        assertThat(index.newestBefore(oct4)).isEqualTo(LocalDate.of(2026, 10, 3))

        val oct5 = LocalDate.of(2026, 10, 5)
        archive.failNext = true
        assertFailure { index.publishedBetween(from = oct4, until = oct5) }
            .isInstanceOf<BauhausNetworkException>()

        assertThat(index.newestBefore(LocalDate.of(2026, 10, 3))).isEqualTo(LocalDate.of(2026, 10, 1))
        assertThat(archive.requests).containsExactly(oct4, oct5)
    }

    @Test
    fun `a page with a next link but no dates does not loop forever`() = runTest {
        val index = ArchiveIndex(fetchPage = { ArchiveIndexPage(dates = emptyList(), next = "/api/archive?before=x") })

        assertThat(index.newestBefore(oct4)).isNull()
    }

    // ── the archive's start (`oldest`) ───────────────────────────────────────

    private val today = LocalDate.of(2026, 12, 16)

    @Test
    fun `the pager's read also yields the archive's start, with no extra request`() = runTest {
        val archive = FakeArchive(published, pageSize = 100, oldest = "2026-09-29")
        val reported = mutableListOf<LocalDate>()
        val index = ArchiveIndex(archive::page, today = { today }, onStartReported = { reported += it })

        index.newestBefore(oct4)

        assertThat(index.reportedStart).isEqualTo(LocalDate.of(2026, 9, 29))
        assertThat(reported).containsExactly(LocalDate.of(2026, 9, 29))
        assertThat(index.start(top = oct4)).isEqualTo(LocalDate.of(2026, 9, 29))
        assertThat(archive.requests).containsExactly(oct4)
    }

    @Test
    fun `start reads the newest page once when nothing has read one`() = runTest {
        val archive = FakeArchive(published, pageSize = 2, oldest = "2026-09-29")
        val index = ArchiveIndex(archive::page, today = { today })

        assertThat(index.start(top = oct4)).isEqualTo(LocalDate.of(2026, 9, 29))
        assertThat(index.start(top = oct4)).isEqualTo(LocalDate.of(2026, 9, 29))
        // The page start read is the one the pager would read first; it is kept.
        assertThat(index.newestBefore(oct4)).isEqualTo(LocalDate.of(2026, 10, 3))

        assertThat(archive.requests).containsExactly(oct4)
    }

    @Test
    fun `a page without a believable start is not asked again`() = runTest {
        for (oldest in listOf(null, "", "2026-9-29", "2026-02-30", "2099-01-01", "1999-01-01")) {
            val archive = FakeArchive(published, pageSize = 100, oldest = oldest)
            val index = ArchiveIndex(archive::page, today = { today })

            assertThat(index.start(top = oct4), "oldest=$oldest").isNull()
            assertThat(index.start(top = oct4), "oldest=$oldest").isNull()
            assertThat(archive.requests, "oldest=$oldest").hasSize(1)
        }
    }

    @Test
    fun `a failed read leaves the start unknown and is retried on the next ask`() = runTest {
        val archive = FakeArchive(published, pageSize = 100, oldest = "2026-09-29")
        val index = ArchiveIndex(archive::page, today = { today })
        archive.failNext = true

        assertFailure { index.start(top = oct4) }.isInstanceOf<BauhausNetworkException>()
        assertThat(index.reportedStart).isNull()

        assertThat(index.start(top = oct4)).isEqualTo(LocalDate.of(2026, 9, 29))
        assertThat(archive.requests).hasSize(2)
    }

    @Test
    fun `a later bad value does not erase a good one`() = runTest {
        val archive = FakeArchive(published, pageSize = 2, oldest = "2026-09-29")
        val index = ArchiveIndex(archive::page, today = { today })
        index.newestBefore(oct4)
        archive.oldest = "not a date"

        index.publishedBetween(from = LocalDate.of(2026, 9, 29), until = oct4)

        assertThat(archive.requests).hasSize(2)
        assertThat(index.reportedStart).isEqualTo(LocalDate.of(2026, 9, 29))
    }

    @Test
    fun `the newest valid start wins when the service moves it`() = runTest {
        val archive = FakeArchive(published, pageSize = 2, oldest = "2026-09-29")
        val index = ArchiveIndex(archive::page, today = { today })
        index.newestBefore(oct4)
        archive.oldest = "2026-09-30"

        index.publishedBetween(from = LocalDate.of(2026, 9, 29), until = oct4)

        assertThat(index.reportedStart).isEqualTo(LocalDate.of(2026, 9, 30))
    }

    @Test
    fun `a start after the index's today is refused`() = runTest {
        val archive = FakeArchive(published, pageSize = 100, oldest = "2026-12-17")
        val index = ArchiveIndex(archive::page, today = { today })

        assertThat(index.start(top = oct4)).isNull()
    }
}
