package app.aaps.pump.ypsopump.history

import app.aaps.pump.ypsopump.protocol.HistoryRow
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Cases the emulator does not produce, built from the rows the protocol document describes. */
class HistoryPlacingTest {

    private var sequence = 5_000L

    private fun row(type: Int, wall: LocalDateTime, value1: Int = 0, value2: Int = 0, value3: Int = 0) =
        HistoryRow(Duration.between(HistoryRow.PUMP_EPOCH, wall).seconds, type, value1, value2, value3, sequence--, ringIndex = 0)

    private fun phone(wall: LocalDateTime): Long = wall.toInstant(ZoneOffset.UTC).toEpochMilli()

    private val dayOne: LocalDateTime = LocalDateTime.of(2026, 10, 27, 9, 0)
    private val dayTwo: LocalDateTime = dayOne.plusDays(1)

    @Test
    fun `a daily total stamped with the new day after the date was moved ahead neither breaks the chain nor anchors it`() {
        val clock = PumpClockReading(dayTwo.plusHours(2), phone(dayOne.plusHours(2)), 0, 0)
        val rows = listOf(
            row(2, dayTwo.plusHours(1), value1 = 100),
            row(HistoryPlacing.DAILY_TOTAL, dayTwo.toLocalDate().atStartOfDay()),
            row(12, dayOne.plusMinutes(59), value1 = dayTwo.dayOfMonth, value2 = dayTwo.monthValue, value3 = dayTwo.year - 2000),
            row(2, dayOne, value1 = 200)
        )

        val placed = HistoryPlacing.place(rows, HistoryPlacing.offsetOf(clock), null, HistoryPlacing.notAfter(clock))

        assertThat(placed.map { it.time }).containsExactly(
            phone(dayOne.plusHours(1)), phone(dayOne.toLocalDate().atStartOfDay()), phone(dayOne.plusMinutes(59)), phone(dayOne)
        ).inOrder()
    }

    @Test
    fun `a clock change row that does not decode leaves it and every older row without a time`() {
        val clock = PumpClockReading(dayOne.plusHours(2), phone(dayOne.plusHours(2)), 0, 0)
        val rows = listOf(
            row(2, dayOne.plusHours(1), value1 = 100),
            row(13, dayOne.plusMinutes(30), value1 = 25),
            row(2, dayOne, value1 = 200)
        )

        val offset = HistoryPlacing.offsetOf(clock)

        val placed = HistoryPlacing.place(rows, offset, null, HistoryPlacing.notAfter(clock))

        assertThat(placed).containsExactly(Placement(phone(dayOne.plusHours(1)), offset), Placement(null, null), Placement(null, null)).inOrder()
    }

    @Test
    fun `no offset places nothing`() {
        val placed = HistoryPlacing.place(listOf(row(2, dayOne)), null, null, Long.MAX_VALUE)

        assertThat(placed).containsExactly(Placement(null, null))
    }
}
