package app.aaps.pump.ypsopump.history

import app.aaps.pump.ypsopump.protocol.HistoryEvent
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import java.time.Duration
import java.time.LocalDateTime

/**
 * A row's phone time [time], and the [offset] (phone time minus pump wall clock) in force for it and the rows below it.
 * Both are null once the chain is broken.
 */
internal data class Placement(val time: Long?, val offset: Long?)

/**
 * Places rows, newest first, from one offset chained down through the clock-change rows: a type 12 or 13 row is stamped
 * with the clock it replaced and carries the clock it set, so the offset below it differs by the size of the change.
 *
 * The chain breaks, leaving that row and every older one unplaced, at a change row that does not decode, at a row placed
 * after [notAfter], and at a row placed after the newer row before it: either shows a clock change the history does not
 * record. A daily total row (type 23) is stamped with its day, not its moment, so it is placed but never breaks the chain.
 */
internal object HistoryPlacing {

    const val DAILY_TOTAL = 23
    private const val DATE_SET = 12
    private const val TIME_SET = 13

    fun offsetOf(clock: PumpClockReading): Long = clock.phoneMillis - pumpMillis(clock.pumpWallClock)

    fun notAfter(clock: PumpClockReading): Long = clock.phoneMillis + clock.uncertaintyMillis

    /** [newerTime] is the time of the row above [rows], when one is known. */
    fun place(rows: List<HistoryRow>, offset: Long?, newerTime: Long?, notAfter: Long): List<Placement> {
        var current = offset
        var newer = newerTime
        return rows.map { row ->
            val stamp = row.pumpSeconds * 1_000L
            val rowOffset = current?.let { above -> if (row.type == DATE_SET || row.type == TIME_SET) changeOffset(row, above) else above }
            val time = rowOffset?.let { stamp + it }
            when {
                time == null                                       -> {
                    current = null
                    Placement(null, null)
                }

                row.type == DAILY_TOTAL                            -> Placement(time.takeIf { it <= notAfter }, rowOffset)

                time > notAfter || (newer != null && time > newer) -> {
                    current = null
                    Placement(null, null)
                }

                else                                               -> {
                    current = rowOffset
                    newer = time
                    Placement(time, rowOffset)
                }
            }
        }
    }

    private fun changeOffset(row: HistoryRow, above: Long): Long? {
        val stamped = row.pumpWallClock
        val set = when (val event = (YpsoHistory.classify(row) as? YpsoDecoding.Ok)?.value) {
            is HistoryEvent.DateSet -> LocalDateTime.of(event.date, stamped.toLocalTime())
            is HistoryEvent.TimeSet -> LocalDateTime.of(stamped.toLocalDate(), event.time)
            else                    -> return null
        }
        return above + pumpMillis(set) - row.pumpSeconds * 1_000L
    }

    private fun pumpMillis(wall: LocalDateTime): Long = Duration.between(HistoryRow.PUMP_EPOCH, wall).toMillis()
}
