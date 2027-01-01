package com.cascadiacollections.bauhaus.data

import java.time.LocalDate

/**
 * The service's archive index (`/api/archive`), read lazily from the top down.
 *
 * Publishing is daily but has gaps — a failed pipeline run leaves a day with no
 * artwork — so the pager cannot assume that the day before a published day was
 * published too. This answers "which days exist" from the index instead, reading
 * a page only when the pager needs dates older than any it has seen.
 *
 * Everything read is kept: the dates before a given day never change (publishing
 * is write-once), so a later question about an older day only costs a request
 * if it reaches past what has already been read.
 *
 * Not thread-safe; callers serialize access (the ViewModel holds `archiveMutex`).
 *
 * Every page also carries the archive's first day (`oldest`). The index keeps
 * the last one that passes [parseArchiveStart] as [reportedStart], so the date
 * picker learns its lower bound from the reads the pager makes anyway.
 *
 * @param fetchPage Reads the published dates strictly before its argument, newest
 *   first — [BauhausApiClient.fetchArchivePage].
 * @param today The service's current day, the latest start [reportedStart] accepts.
 * @param onStartReported Called with each valid start a page reports.
 */
class ArchiveIndex(
    private val fetchPage: suspend (before: LocalDate) -> ArchiveIndexPage,
    private val today: () -> LocalDate = ::serviceToday,
    private val onStartReported: (LocalDate) -> Unit = {}
) {
    /** Published dates read so far, newest first, all before [readFrom]. */
    private val known = mutableListOf<LocalDate>()

    /**
     * The archive's first day as the service last reported it, validated, or
     * `null` until a page has carried a believable one. Callers fall back to
     * [ARCHIVE_START].
     */
    var reportedStart: LocalDate? = null
        private set

    /** `true` once any page has been read, whether or not it reported a start. */
    private var anyPageRead = false

    /** Exclusive upper bound of the span read; `null` before the first read. */
    private var readFrom: LocalDate? = null

    /** `true` once the oldest page has been read. */
    private var exhausted = false

    /** The newest published date before [date], or `null` when [date] is at or before the archive's start. */
    suspend fun newestBefore(date: LocalDate): LocalDate? {
        readDownTo(date) { known.any { it.isBefore(date) } }
        return known.firstOrNull { it.isBefore(date) }
    }

    /** Every published date in [`from`, `until`), newest first. */
    suspend fun publishedBetween(from: LocalDate, until: LocalDate): List<LocalDate> {
        readDownTo(until) { known.lastOrNull()?.let { !it.isAfter(from) } == true }
        return known.filter { !it.isBefore(from) && it.isBefore(until) }
    }

    /**
     * The archive's first day ([reportedStart]), reading the newest page below
     * [top] only if no page has been read yet. That is the same page, and the same
     * cacheable URL, the pager's first swipe reads, so it is not an extra request
     * over a session. Once any page has been read this never asks again, even if
     * that page had no valid start: the service would only give the same answer.
     *
     * @throws BauhausDataException when the read fails; [reportedStart] is unchanged.
     */
    suspend fun start(top: LocalDate): LocalDate? {
        if (!anyPageRead) readDownTo(top) { anyPageRead }
        return reportedStart
    }

    /**
     * Reads pages until [satisfied] or the archive's start, covering everything
     * before [until]. A question about a span newer than what has been read
     * restarts the read from there.
     */
    private suspend fun readDownTo(until: LocalDate, satisfied: () -> Boolean) {
        val top = readFrom
        if (top == null || until.isAfter(top)) {
            // Fetch before clearing so a failed restart keeps the cached pages.
            val page = fetchPage(until)
            known.clear()
            readFrom = until
            exhausted = false
            recordPage(page, before = until)
        }
        while (!exhausted && !satisfied()) {
            // Continue below what has been read, so the span stays gap-free even
            // when an earlier read failed part-way.
            val before = known.lastOrNull() ?: readFrom ?: until
            recordPage(fetchPage(before), before = before)
        }
    }

    private fun recordPage(page: ArchiveIndexPage, before: LocalDate) {
        anyPageRead = true
        page.archiveStart(today())?.let { start ->
            reportedStart = start
            onStartReported(start)
        }
        val dates = page.publishedDates.filter { it.isBefore(before) }
        known += dates
        // An empty page with a `next` link would otherwise loop forever.
        if (!page.hasMore || dates.isEmpty()) exhausted = true
    }
}
