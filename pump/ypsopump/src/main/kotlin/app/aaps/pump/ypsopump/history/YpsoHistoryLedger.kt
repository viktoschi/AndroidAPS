package app.aaps.pump.ypsopump.history

import app.aaps.pump.ypsopump.bolus.BolusAttempts
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.YpsoLimits
import app.aaps.pump.ypsopump.tempbasal.TempBasalAttempts

/** What the importer did with a row. */
enum class RowHandling { IMPORTED, IGNORED }

/** A row's identity. The pump has no generation: the ledger raises it when the ring is no longer the one it stored. */
data class RowKey(val serial: String, val generation: Int, val sequence: Long)

/**
 * A row as the ledger holds it. [row]'s ring index is 0: a stored row has no place in the ring. [time] is the phone
 * time the row happened at, or null when it cannot be established; it never moves once set. [revision] rises each time
 * the pump rewrites the row. [importedType] is the row's type when a revision of it was last marked
 * [RowHandling.IMPORTED], or null when none was.
 */
data class LedgerRow(val key: RowKey, val row: HistoryRow, val time: Long?, val revision: Int, val importedType: Int? = null)

enum class LedgerNote {

    /**
     * The ledger anchored at the scan's newest row, or at an older bolus the pump delivered: no row below the anchor is
     * importable, and a row at or above it only when it still runs or is that bolus.
     */
    ANCHORED,

    /** A bolus the pump delivered when the ledger anchored lies below the anchor, too deep for the scan: it is not imported. */
    BOLUS_BELOW_ANCHOR,

    /** The ring is no longer the one stored. Rows the ledger had not read yet are lost to it, and the next scan anchors. */
    GENERATION_CHANGED,

    /** The scan did not start where [YpsoHistoryLedger.next] said: nothing was recorded. */
    STALE,

    /** A row below the recorded ones does not decode. The cursor stays above it until it does. */
    UNREADABLE,

    /** A new or changed row has no time. */
    TIME_UNKNOWN
}

/** Rows first seen and rows rewritten since the last call, oldest first, and where the next scan starts. */
data class Recorded(val new: List<LedgerRow>, val changed: List<LedgerRow>, val next: ScanFrom, val notes: Set<LedgerNote>)

/**
 * The driver's account of the pump's event history, between [YpsoHistoryScanner] and the imports.
 *
 * The cursor is the newest row at or below which no row can change any more; every scan reads the rows above it again.
 * The pump rewrites a running row into a finished one the moment the delivery ends, and a finished row is final. So only
 * a running row holds the cursor, until [settled]: for a bounded time, also when the pump never finishes it. A row
 * without a time cannot be imported and holds nothing.
 *
 * Each call is one transaction. A row is reported by [record] once when first seen and once per rewrite; one whose
 * import was cut short stays in [unhandled] until [markHandled]. The table keeps the rows above each pump's cursor, which
 * the ring bounds, [keepBelowCursor] rows below it, and as many of its earlier generations.
 */
class YpsoHistoryLedger internal constructor(private val database: YpsoHistoryDatabase, private val keepBelowCursor: Int) {

    constructor(database: YpsoHistoryDatabase) : this(database, KEEP_BELOW_CURSOR)

    private val dao = database.ledgerDao()

    /** The temporary basals the driver sent that wait for their row; forgotten with the pump. */
    val tempBasalAttempts = TempBasalAttempts(database)

    /** The standard boluses the driver sent that wait for their row; forgotten with the pump. */
    val bolusAttempts = BolusAttempts(database)

    fun next(serial: String): ScanFrom = nextOf(dao.pump(serial))

    fun record(serial: String, from: ScanFrom, scan: HistoryScan): Recorded = database.runInTransaction<Recorded> {
        val pump = dao.pump(serial)
        if (from != nextOf(pump)) return@runInTransaction Recorded(emptyList(), emptyList(), nextOf(pump), setOf(LedgerNote.STALE))
        when (scan) {
            is HistoryScan.Read       -> Recording(serial, pump, from, scan).run()
            is HistoryScan.ResumeLost -> {
                val restarted = pump?.withoutResume()
                restarted?.let(dao::savePump)
                Recorded(emptyList(), emptyList(), nextOf(restarted), emptySet())
            }

            else                      -> Recorded(emptyList(), emptyList(), nextOf(pump), emptySet())
        }
    }

    /**
     * False when [revision] is no longer the row's: the pump rewrote it since, and [record] reported it again. Otherwise
     * the bolus attempt of [boundAttempt], which the row bound, is done with in the same transaction.
     */
    fun markHandled(key: RowKey, revision: Int, handling: RowHandling, boundAttempt: Long? = null): Boolean = database.runInTransaction<Boolean> {
        val marked = dao.markHandled(key.serial, key.generation, key.sequence, revision, handling) == 1
        if (marked && boundAttempt != null) bolusAttempts.done(key.serial, boundAttempt)
        marked
    }

    /** The oldest row of [type] newer than [key] in its generation. */
    fun nextOfType(key: RowKey, type: Int): LedgerRow? = dao.nextOfType(key.serial, key.generation, key.sequence, type)?.toLedgerRow()

    /** The newest row of any of [types] in the generation the ledger holds now. */
    fun newestOfTypes(serial: String, types: List<Int>): LedgerRow? =
        dao.pump(serial)?.let { pump -> dao.newestOfTypes(serial, pump.generation, types)?.toLedgerRow() }

    /** The newest row the ledger holds in its generation now. */
    fun newest(serial: String): RowKey? =
        dao.pump(serial)?.let { pump -> dao.newest(serial, pump.generation)?.let { RowKey(serial, it.generation, it.sequence) } }

    /** Whether a standard bolus row newer than [key] has no time, or a bolus-aborted row is newer than it: AAPS took neither. */
    fun uncountedBolusAbove(key: RowKey): Boolean = dao.uncountedBolusAbove(key.serial, key.generation, key.sequence) > 0

    /** The newest row, by sequence, of the generation the ledger holds now that a scan before [time] first recorded. */
    fun newestSeenBefore(serial: String, time: Long): RowKey? =
        dao.pump(serial)?.let { pump -> dao.newestSeenBefore(serial, pump.generation, time)?.let { RowKey(serial, it.generation, it.sequence) } }

    /** Whether a square, combination or bolus-aborted row is newer than [key]. */
    fun slowAbove(key: RowKey): Boolean = dao.slowAbove(key.serial, key.generation, key.sequence) > 0

    /**
     * Whether such a row newer than [key] is not settled in its current revision: settled is imported, or finished having
     * given 0 U. A bolus-aborted row is never imported.
     */
    fun unsettledSlowAbove(key: RowKey): Boolean = dao.unsettledSlowAbove(key.serial, key.generation, key.sequence) > 0

    /** Every row and the state of the pump of [serial]: a pump paired again after this anchors afresh. */
    fun forget(serial: String) {
        database.runInTransaction {
            dao.forgetRows(serial)
            dao.forgetPump(serial)
            tempBasalAttempts.forget(serial)
            bolusAttempts.forget(serial)
        }
    }

    /** Importable rows whose current revision is not handled, oldest first. */
    fun unhandled(serial: String, limit: Int = UNHANDLED_PAGE): List<LedgerRow> = dao.pending(serial, limit).map { it.toLedgerRow() }

    private inner class Recording(private val serial: String, private val pump: LedgerPumpEntity?, private val from: ScanFrom, private val scan: HistoryScan.Read) {

        private val now = scan.clock.phoneMillis
        private val notAfter = HistoryPlacing.notAfter(scan.clock)

        fun run(): Recorded {
            if (pump == null || pump.cursor == UNANCHORED) return anchor(pump?.generation ?: 1)
            return when (val end = scan.end) {
                is ScanEnd.Anchored       -> stale()
                is ScanEnd.CursorMissing  -> renew()
                is ScanEnd.ReachedCursor  -> {
                    if (dao.row(serial, pump.generation, pump.cursor) == null) renew()
                    else merge(scan.rows + end.row, pump.withoutResume(), advance = true)
                }

                is ScanEnd.Backlog        -> merge(
                    scan.rows,
                    pump.copy(resumeCursor = end.resume.cursor, resumeHead = end.resume.headSequence, resumeRow = end.resume.rowSequence, resumeIndex = end.resume.ringIndex),
                    advance = false
                )

                is ScanEnd.Unreadable     -> merge(scan.rows, pump.withoutResume(), advance = false, LedgerNote.UNREADABLE)
            }
        }

        private fun stale() = Recorded(emptyList(), emptyList(), nextOf(pump), setOf(LedgerNote.STALE))

        /** Only a scan from the newest row reads which bolus the pump delivers, so the next scan anchors the new generation. */
        private fun renew(): Recorded {
            val renewed = LedgerPumpEntity(serial, pump!!.generation + 1, UNANCHORED, null, null, null, null)
            dao.savePump(renewed)
            return Recorded(emptyList(), emptyList(), nextOf(renewed), setOf(LedgerNote.GENERATION_CHANGED))
        }

        private fun anchor(generation: Int): Recorded {
            val end = scan.end as ScanEnd.Anchored
            val rows = scan.rows + end.row
            val placements = HistoryPlacing.place(rows, HistoryPlacing.offsetOf(scan.clock), null, notAfter)
            val entities = rows.zip(placements).map { (row, placed) ->
                entity(row, generation, placed, importable = row.type in RUNNING || row.sequence == end.delivering)
            }
            dao.insert(entities)
            val anchored = LedgerPumpEntity(serial, generation, end.row.sequence, null, null, null, null)
            dao.savePump(anchored)
            prune(anchored)
            val new = entities.filter { it.importable }.sortedBy { it.sequence }.map { it.toLedgerRow() }
            val below = if (end.delivering != null && end.delivering < end.row.sequence) setOf(LedgerNote.BOLUS_BELOW_ANCHOR) else emptySet()
            return Recorded(new, emptyList(), nextOf(anchored), setOf(LedgerNote.ANCHORED) + below + timeUnknown(new))
        }

        /** [rows] are newest first; with [advance] the last is the cursor's row, read afresh, which must still be the stored one. */
        private fun merge(rows: List<HistoryRow>, saved: LedgerPumpEntity, advance: Boolean, vararg notes: LedgerNote): Recorded {
            val generation = saved.generation
            val placements = placements(rows)
            val stored = if (rows.isEmpty()) emptyMap()
            else dao.rowsBetween(serial, generation, rows.minOf { it.sequence }, rows.maxOf { it.sequence }).associateBy { it.sequence }
            if (rows.any { row -> stored[row.sequence]?.let { !sameRow(it, row) } == true }) return renew()

            val inserted = ArrayList<LedgerRowEntity>()
            val updated = ArrayList<LedgerRowEntity>()
            rows.zip(placements).forEach { (row, placed) ->
                val old = stored[row.sequence]
                when {
                    old == null                                 -> inserted += entity(row, generation, placed, importable = true)
                    content(old) != content(row)                -> updated += rewritten(old, row, placed)
                    old.placedAt == null && placed.time != null -> updated += rewritten(old, row, placed)
                }
            }
            dao.insert(inserted)
            dao.update(updated)

            val cursor = if (advance) advanceCursor(saved) else saved.cursor
            val next = saved.copy(cursor = cursor)
            dao.savePump(next)
            prune(next)

            val new = inserted.filter { it.importable }.sortedBy { it.sequence }.map { it.toLedgerRow() }
            val changed = updated.filter { it.importable }.sortedBy { it.sequence }.map { it.toLedgerRow() }
            return Recorded(new, changed, nextOf(next), notes.toSet() + timeUnknown(new + changed))
        }

        /** After a resume, the rows below the earlier head go on from the row the earlier scan stopped at. */
        private fun placements(rows: List<HistoryRow>): List<Placement> {
            val clockOffset = HistoryPlacing.offsetOf(scan.clock)
            val point = (from as? ScanFrom.Resume)?.point ?: return HistoryPlacing.place(rows, clockOffset, null, notAfter)
            val (above, below) = rows.partition { it.sequence > point.headSequence }
            val resumed = dao.row(serial, pump!!.generation, point.rowSequence)
            val newer = dao.lowestPlacingFrom(serial, pump.generation, point.rowSequence)
            return HistoryPlacing.place(above, clockOffset, null, notAfter) +
                HistoryPlacing.place(below, resumed?.offsetMillis, newer?.placedAt, notAfter)
        }

        /** The cursor stays at a row that can still change: only the anchor can be one. */
        private fun advanceCursor(pump: LedgerPumpEntity): Long {
            if (dao.row(serial, pump.generation, pump.cursor)?.let { settled(it, now) } == false) return pump.cursor
            var cursor = pump.cursor
            for (row in dao.rowsAbove(serial, pump.generation, pump.cursor, ROWS_ABOVE_LIMIT)) {
                if (!settled(row, now)) break
                cursor = row.sequence
            }
            return cursor
        }

        private fun entity(row: HistoryRow, generation: Int, placed: Placement, importable: Boolean) = LedgerRowEntity(
            serial = serial, generation = generation, sequence = row.sequence,
            pumpSeconds = row.pumpSeconds, type = row.type, value1 = row.value1, value2 = row.value2, value3 = row.value3,
            placedAt = placed.time, offsetMillis = placed.offset,
            importable = importable, revision = 0, handledRevision = null, handling = null, pending = importable,
            firstSeenAt = now
        )

        private fun rewritten(old: LedgerRowEntity, row: HistoryRow, placed: Placement) = old.copy(
            type = row.type, value1 = row.value1, value2 = row.value2, value3 = row.value3,
            placedAt = old.placedAt ?: placed.time, offsetMillis = old.offsetMillis ?: placed.offset,
            revision = old.revision + 1, pending = old.importable
        )
    }

    /** Keeps [keepBelowCursor] rows below the cursor, as many of the earlier generations, and every row still waiting for its import. */
    private fun prune(pump: LedgerPumpEntity) {
        dao.firstPrunableBelowCursor(pump.serial, pump.generation, pump.cursor, keepBelowCursor)?.let { dao.pruneGenerationFrom(pump.serial, it.generation, it.sequence) }
        dao.firstPrunableOlder(pump.serial, pump.generation, keepBelowCursor)?.let {
            dao.pruneGenerationsBelow(pump.serial, it.generation)
            dao.pruneGenerationFrom(pump.serial, it.generation, it.sequence)
        }
    }

    internal fun rowCount(serial: String): Int = dao.count(serial)

    internal fun pumpState(serial: String): LedgerPumpEntity? = dao.pump(serial)

    internal fun storedRow(key: RowKey): LedgerRowEntity? = dao.row(key.serial, key.generation, key.sequence)

    internal companion object {

        /** Room for the rows below the cursor, which the scans no longer read, to stay visible for a few days. */
        const val KEEP_BELOW_CURSOR = 1_000

        const val UNHANDLED_PAGE = 100

        /** The rows above the cursor are all in the ring. */
        private const val ROWS_ABOVE_LIMIT = YpsoLimits.EVENT_RING_SIZE

        /** Chosen: how long past the latest end it could have a running row that the pump never rewrote still holds the cursor. */
        const val SETTLE_MILLIS = 60 * 60_000L

        /** The longest a delivery can run: a temporary basal of 1440 minutes. */
        const val LONGEST_RUN_MILLIS = YpsoLimits.HISTORY_MAX_MINUTES * 60_000L

        /** A cursor no row has: the next scan anchors. */
        private const val UNANCHORED = -1L

        private const val TEMP_BASAL_STARTED = 9
        private val RUNNING = setOf(1, TEMP_BASAL_STARTED, 17, 19)

        /**
         * The pump rewrites a row in place, keeping its sequence and timestamp. The type is not compared: a rewrite into a
         * type not known here would otherwise pass for another ring, and rows not read yet would be dropped.
         */
        private fun sameRow(stored: LedgerRowEntity, row: HistoryRow): Boolean =
            stored.sequence == row.sequence && stored.pumpSeconds == row.pumpSeconds

        private fun timeUnknown(rows: List<LedgerRow>): Set<LedgerNote> = if (rows.any { it.time == null }) setOf(LedgerNote.TIME_UNKNOWN) else emptySet()

        /** Whether the pump can no longer rewrite [row] at phone time [now]. */
        internal fun settled(row: LedgerRowEntity, now: Long): Boolean {
            val time = row.placedAt ?: return true
            val holds = when (row.type) {
                TEMP_BASAL_STARTED -> row.value2 * 60_000L
                in RUNNING         -> LONGEST_RUN_MILLIS
                else               -> return true
            }
            return now >= time + holds + SETTLE_MILLIS
        }

        private fun content(row: LedgerRowEntity) = listOf(row.type, row.value1, row.value2, row.value3)
        private fun content(row: HistoryRow) = listOf(row.type, row.value1, row.value2, row.value3)

        private fun LedgerPumpEntity.withoutResume() = copy(resumeCursor = null, resumeHead = null, resumeRow = null, resumeIndex = null)

        private fun nextOf(pump: LedgerPumpEntity?): ScanFrom = when {
            pump == null || pump.cursor == UNANCHORED -> ScanFrom.Newest
            pump.resumeCursor != null                 -> ScanFrom.Resume(ResumePoint(pump.resumeCursor, pump.resumeHead!!, pump.resumeRow!!, pump.resumeIndex!!))
            else                                      -> ScanFrom.Cursor(pump.cursor)
        }

        private fun LedgerRowEntity.toLedgerRow() = LedgerRow(
            RowKey(serial, generation, sequence),
            HistoryRow(pumpSeconds, type, value1, value2, value3, sequence, ringIndex = 0),
            placedAt,
            revision,
            importedType
        )
    }
}
