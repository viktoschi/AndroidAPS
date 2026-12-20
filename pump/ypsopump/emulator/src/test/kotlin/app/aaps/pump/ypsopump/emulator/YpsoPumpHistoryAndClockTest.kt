package app.aaps.pump.ypsopump.emulator

import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.HistoryEvent
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoClock
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoReadStatus
import app.aaps.pump.ypsopump.protocol.YpsoSafeVariable
import app.aaps.pump.ypsopump.protocol.YpsoSettings
import app.aaps.pump.ypsopump.protocol.ble.MessageRead
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.readMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset

class YpsoPumpHistoryAndClockTest {

    private suspend fun Phone.date(): LocalDate = YpsoClock.decodeDate(read(YpsoCharacteristic.SYSTEM_DATE)).ok()
    private suspend fun Phone.time(): LocalTime = YpsoClock.decodeTime(read(YpsoCharacteristic.SYSTEM_TIME)).ok()
    private suspend fun Phone.setDate(date: LocalDate): MessageWrite = send(YpsoCharacteristic.SYSTEM_DATE, Bodies.date(date))
    private suspend fun Phone.setTime(time: LocalTime): MessageWrite = send(YpsoCharacteristic.SYSTEM_TIME, Bodies.time(time))
    private suspend fun Phone.eventIndex(): Long = YpsoHistory.decodeIndex(read(YpsoCharacteristic.EVENT_INDEX)).ok()
    private suspend fun Phone.selectSetting(id: Int): MessageWrite = send(YpsoCharacteristic.SETTING_ID, YpsoCommands.selectSetting(id).ok())
    private suspend fun Phone.setting(): Long = YpsoSettings.decodeValue(read(YpsoCharacteristic.SETTING_VALUE)).ok()
    private suspend fun Phone.writeSetting(value: Long): MessageWrite = send(YpsoCharacteristic.SETTING_VALUE, YpsoSafeVariable.encode(value).ok())

    private fun phoneWallClock(phone: Phone): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(phone.now()), ZoneOffset.UTC)

    @Test
    fun `the pump clock is the phone clock`() = runTest {
        val phone = Phone(this)
        phone.connect()
        delay(3_600_000)
        val date = phone.date()
        val time = phone.time()
        val phoneClock = phoneWallClock(phone)
        assertThat(date).isEqualTo(phoneClock.toLocalDate())
        assertThat(Math.abs(time.toSecondOfDay() - phoneClock.toLocalTime().toSecondOfDay())).isAtMost(1)
    }

    @Test
    fun `the captured clock change rows come out byte for byte, stamped with the clock they replaced`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.pump.configure { nextSequence = 56012 }
        phone.setPumpClock(LocalDateTime.of(2026, 10, 27, 19, 22, 17))
        assertThat(phone.setDate(LocalDate.of(2026, 10, 28))).isEqualTo(MessageWrite.Accepted)
        delay(41_000)
        assertThat(phone.setTime(LocalTime.of(19, 23, 0))).isEqualTo(MessageWrite.Accepted)
        phone.transport.suspendOnPump(true)
        delay(8_000)
        assertThat(phone.setDate(LocalDate.of(2026, 10, 27))).isEqualTo(MessageWrite.Accepted)
        phone.transport.suspendOnPump(false)

        val rows = listOf(4, 3, 1).map { index ->
            phone.select(index)
            phone.read(YpsoCharacteristic.EVENT_VALUE).toHex()
        }
        assertThat(rows).containsExactly(
            "69b673320c1c000a001a00ccda00000400c6e6",
            "120875320d130017000000cdda00000300bbc3",
            "1c0875320c1b000a001a00cfda000001004826"
        ).inOrder()
    }

    @Test
    fun `a time write keeps the date and a date write keeps the time`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val today = phone.date()
        assertThat(phone.setTime(LocalTime.of(23, 59, 50))).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.date()).isEqualTo(today)
        assertThat(phone.setDate(LocalDate.of(2027, 2, 3))).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.time().hour).isEqualTo(23)
        assertThat(phone.date()).isEqualTo(LocalDate.of(2027, 2, 3))
    }

    @Test
    fun `a date write of the date the pump holds adds no row`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val rows = phone.rowsWritten()
        assertThat(phone.setDate(phone.date())).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
    }

    @Test
    fun `a clock write with a checksum appended gets 138 and changes nothing`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val rows = phone.rowsWritten()
        val date = phone.date()
        assertThat(phone.send(YpsoCharacteristic.SYSTEM_TIME, YpsoChecksum.append(Bodies.time(LocalTime.of(3, 4, 5)))).code).isEqualTo(138)
        assertThat(phone.send(YpsoCharacteristic.SYSTEM_DATE, YpsoChecksum.append(Bodies.date(LocalDate.of(2027, 1, 1)))).code).isEqualTo(138)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.date()).isEqualTo(date)
        assertThat(phone.time().hour).isNotEqualTo(3)
    }

    @Test
    fun `a clock set on the pump writes the time row and then the date row, each stamped with the clock it replaced`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.setPumpClock(LocalDateTime.of(2026, 12, 15, 23, 50, 0))
        val sequence = phone.newestRow().sequence
        assertThat(phone.pump.setClockOnPump(LocalDateTime.of(2026, 12, 16, 0, 10, 0))).isTrue()
        val (date, time) = phone.rows(2)
        assertThat(time.sequence).isEqualTo(sequence + 1)
        assertThat(YpsoHistory.classify(time).ok()).isEqualTo(HistoryEvent.TimeSet(time = LocalTime.of(0, 10, 0)))
        assertThat(time.pumpWallClock.toLocalDate()).isEqualTo(LocalDate.of(2026, 12, 15))
        assertThat(time.pumpWallClock.toLocalTime().hour).isEqualTo(23)
        assertThat(YpsoHistory.classify(date).ok()).isEqualTo(HistoryEvent.DateSet(LocalDate.of(2026, 12, 16)))
        assertThat(date.pumpWallClock.toLocalDate()).isEqualTo(LocalDate.of(2026, 12, 15))
        assertThat(date.pumpWallClock.toLocalTime().hour).isEqualTo(0)
        assertThat(phone.date()).isEqualTo(LocalDate.of(2026, 12, 16))
    }

    @Test
    fun `a clock set on the pump to the time it holds writes no time row`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.setPumpClock(LocalDateTime.of(2026, 12, 15, 12, 0, 0))
        val rows = phone.rowsWritten()
        assertThat(phone.pump.setClockOnPump(LocalDateTime.of(2026, 12, 15, 12, 0, 0))).isTrue()
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.pump.setClockOnPump(LocalDateTime.of(2100, 1, 1, 0, 0, 0))).isFalse()
    }

    @Test
    fun `a pump clock that drifts moves off the phone clock and writes no row`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.setPumpClock(LocalDateTime.of(2026, 12, 15, 12, 0, 0))
        val rows = phone.rowsWritten()
        assertThat(phone.transport.shiftPumpClock(90_000L)).isTrue()
        assertThat(phone.time()).isEqualTo(LocalTime.of(12, 1, 30))
        assertThat(phone.transport.shiftPumpClock(-3_600_000L)).isTrue()
        assertThat(phone.time()).isEqualTo(LocalTime.of(11, 1, 30))
        assertThat(phone.date()).isEqualTo(LocalDate.of(2026, 12, 15))
        assertThat(phone.rowsWritten()).isEqualTo(rows)
    }

    @Test
    fun `history timestamps are the pump's wall clock`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.setPumpClock(LocalDateTime.of(2026, 9, 15, 14, 2, 16))
        phone.transport.suspendOnPump(true)
        assertThat(phone.newestRow().pumpSeconds).isEqualTo(842796136)
    }

    @Test
    fun `each value read moves the selector one row older, and each row carries the index it was read at`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val rows = phone.rows(3)
        assertThat(rows.map { it.ringIndex }).containsExactly(0, 1, 2).inOrder()
        assertThat(rows.map { it.sequence }).isInStrictOrder(Comparator.reverseOrder<Long>())
        assertThat(phone.eventIndex()).isEqualTo(3)
    }

    @Test
    fun `the selector is pump state that keeps its place across a reconnect`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.select(2)
        phone.transport.gatt.close()
        phone.connect()
        assertThat(phone.eventIndex()).isEqualTo(2)
    }

    @Test
    fun `when the pump appends a row the indexes shift, so the selector then names a newer row`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.select(0)
        val first = YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.EVENT_VALUE)).ok()
        phone.transport.suspendOnPump(true)
        val next = YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.EVENT_VALUE)).ok()
        assertThat(next.sequence).isEqualTo(first.sequence)
        assertThat(next.ringIndex).isEqualTo(1)
    }

    @Test
    fun `the ring holds 3000 rows and stays at 3000 when a row is added, dropping the oldest`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(YpsoHistory.decodeCount(phone.read(YpsoCharacteristic.EVENT_COUNT)).ok()).isEqualTo(3000)
        phone.select(2998)
        val secondOldest = YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.EVENT_VALUE)).ok()
        val written = phone.rowsWritten()
        phone.transport.suspendOnPump(true)
        assertThat(YpsoHistory.decodeCount(phone.read(YpsoCharacteristic.EVENT_COUNT)).ok()).isEqualTo(3000)
        val newest = phone.newestRow()
        phone.select(2999)
        assertThat(YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.EVENT_VALUE)).ok().sequence).isEqualTo(secondOldest.sequence)
        assertThat(newest.sequence).isEqualTo(written)
    }

    @Test
    fun `a new pump holds a full ring of past weeks, in rising sequences with gaps, written by the pump's own rules`() = runTest {
        val phone = Phone(this)
        val created = phoneWallClock(phone)
        val ring = phone.pump.inspect { history.mapIndexed { i, row -> YpsoHistory.decodeRow(Bodies.historyRow(row, history.size - 1 - i)).ok() } }
        assertThat(ring).hasSize(3000)
        val steps = ring.zipWithNext { older, newer -> newer to newer.sequence - older.sequence }
        assertThat(steps.map { it.second }.toSet()).containsExactly(1L, 2L)
        assertThat(steps.filter { it.second == 2L }.map { YpsoHistory.classify(it.first).ok() }.toSet()).containsExactly(HistoryEvent.PumpStopped)
        assertThat(ring.last().sequence).isEqualTo(phone.rowsWritten() - 1)
        assertThat(ring.maxOf { it.pumpWallClock }).isLessThan(created)
        assertThat(ring.first().pumpWallClock).isLessThan(created.minusWeeks(2))

        val programs = ring.filter { it.type == PumpRules.PROGRAM_CHANGED }
        assertThat(listOf(BasalProgram.A.wire.toInt(), BasalProgram.B.wire.toInt())).containsAtLeastElementsIn(programs.map { it.value1 }.toSet())
        programs.lastOrNull()?.let { assertThat(it.value1).isEqualTo(BasalProgram.A.wire.toInt()) }
        val events = ring.filter { it.type != PumpRules.DAILY_TOTAL && it.type != PumpRules.PROGRAM_CHANGED }.map { YpsoHistory.classify(it).ok() }
        assertThat(events.map { it::class }.toSet()).containsAtLeast(
            HistoryEvent.StandardBolusDone::class, HistoryEvent.TempBasalEnded::class, HistoryEvent.PumpStopped::class,
            HistoryEvent.PumpRunning::class, HistoryEvent.RewindFinished::class, HistoryEvent.PrimingFinished::class
        )
        assertThat(events.filterIsInstance<HistoryEvent.TempBasalStarted>()).isEmpty()
        assertThat(events.filterIsInstance<HistoryEvent.BolusRunning>()).isEmpty()
        assertThat(events.last { it is HistoryEvent.PumpStopped || it is HistoryEvent.PumpRunning }).isEqualTo(HistoryEvent.PumpRunning)

        val midnights = ring.filter { it.type == PumpRules.DAILY_TOTAL }
        assertThat(midnights.map { it.pumpWallClock.toLocalTime() }.toSet()).containsExactly(LocalTime.MIDNIGHT)
        val firstDay = ring.first().pumpWallClock.toLocalDate().plusDays(1)
        assertThat(midnights.map { it.pumpWallClock.toLocalDate() })
            .containsExactlyElementsIn(generateSequence(firstDay) { it.plusDays(1) }.takeWhile { it <= created.toLocalDate() }.toList()).inOrder()
        assertThat(midnights.map { listOf(it.value1, it.value2, it.value3) }.toSet()).containsExactly(listOf(0, 0, 0))
        assertThat(phone.transport.state().boluses).isEmpty()
    }

    @Test
    fun `alarm and system history counts read 200 and 600`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(YpsoHistory.decodeCount(phone.read(YpsoCharacteristic.ALARM_COUNT)).ok()).isEqualTo(200)
        assertThat(YpsoHistory.decodeCount(phone.read(YpsoCharacteristic.SYSTEM_HISTORY_COUNT)).ok()).isEqualTo(600)
    }

    @Test
    fun `alarm and system history rows use the event row layout and reading advances their selector`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val (alarms, systems) = phone.pump.inspect { alarmHistory to systemHistory }
        assertThat(alarms).hasSize(200)
        assertThat(systems).hasSize(600)
        phone.send(YpsoCharacteristic.ALARM_INDEX, YpsoCommands.selectAlarm(0).ok())
        val newestAlarm = YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.ALARM_VALUE)).ok()
        val olderAlarm = YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.ALARM_VALUE)).ok()
        assertThat(newestAlarm.ringIndex).isEqualTo(0)
        assertThat(olderAlarm.ringIndex).isEqualTo(1)
        assertThat(newestAlarm.sequence).isEqualTo(alarms.last().sequence)
        assertThat(olderAlarm.sequence).isEqualTo(alarms[alarms.size - 2].sequence)
        assertThat(newestAlarm.pumpWallClock).isLessThan(phone.rows(1).single().pumpWallClock)
        assertThat(YpsoHistory.decodeIndex(phone.read(YpsoCharacteristic.ALARM_INDEX)).ok()).isEqualTo(2)
        phone.send(YpsoCharacteristic.SYSTEM_HISTORY_INDEX, YpsoCommands.selectSystemHistory(0).ok())
        val newestSystem = YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.SYSTEM_HISTORY_VALUE)).ok()
        val olderSystem = YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.SYSTEM_HISTORY_VALUE)).ok()
        assertThat(newestSystem.ringIndex).isEqualTo(0)
        assertThat(olderSystem.ringIndex).isEqualTo(1)
        assertThat(newestSystem.sequence).isEqualTo(systems.last().sequence)
        assertThat(olderSystem.sequence).isEqualTo(systems[systems.size - 2].sequence)
        assertThat(YpsoHistory.decodeIndex(phone.read(YpsoCharacteristic.SYSTEM_HISTORY_INDEX)).ok()).isEqualTo(2)
    }

    @Test
    fun `alarm and system history selectors refuse an index outside the ring, and a read past the oldest row is refused`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.send(YpsoCharacteristic.ALARM_INDEX, YpsoSafeVariable.encode(200).ok()).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.send(YpsoCharacteristic.SYSTEM_HISTORY_INDEX, YpsoSafeVariable.encode(600).ok()).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        phone.send(YpsoCharacteristic.ALARM_INDEX, YpsoCommands.selectAlarm(199).ok())
        assertThat(YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.ALARM_VALUE)).ok().ringIndex).isEqualTo(199)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.ALARM_VALUE)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
        phone.send(YpsoCharacteristic.SYSTEM_HISTORY_INDEX, YpsoCommands.selectSystemHistory(599).ok())
        assertThat(YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.SYSTEM_HISTORY_VALUE)).ok().ringIndex).isEqualTo(599)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.SYSTEM_HISTORY_VALUE)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
    }

    @Test
    fun `a day that ends adds a row the driver does not know`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.setPumpClock(LocalDateTime.of(2026, 12, 15, 23, 59, 0))
        val sequence = phone.newestRow().sequence
        delay(2 * 60_000L)
        val row = phone.newestRow()
        assertThat(row.sequence).isEqualTo(sequence + 1)
        assertThat(row.type).isEqualTo(PumpRules.DAILY_TOTAL)
        assertThat(row.pumpWallClock).isEqualTo(LocalDateTime.of(2026, 12, 16, 0, 0))
        assertThat(YpsoHistory.classify(row)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `the programs and the active one read as settings`() = runTest {
        val phone = Phone(this)
        phone.pump.configure {
            programA[7] = 85
            programB[23] = 40
        }
        phone.connect()
        assertThat(phone.selectSetting(YpsoSettings.ACTIVE_PROGRAM)).isEqualTo(MessageWrite.Accepted)
        assertThat(YpsoSettings.decodeSelectedId(phone.read(YpsoCharacteristic.SETTING_ID)).ok()).isEqualTo(1)
        assertThat(YpsoSettings.decodeActiveProgram(phone.read(YpsoCharacteristic.SETTING_VALUE)).ok()).isEqualTo(BasalProgram.A)
        phone.selectSetting(YpsoSettings.hourlyRateId(BasalProgram.A, 7).ok())
        assertThat(phone.setting()).isEqualTo(85)
        phone.selectSetting(YpsoSettings.hourlyRateId(BasalProgram.B, 23).ok())
        assertThat(phone.setting()).isEqualTo(40)
    }

    @Test
    fun `a setting the pump does not hold reads as 131`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.send(YpsoCharacteristic.SETTING_ID, YpsoSafeVariable.encode(70).ok())
        assertThat(phone.transport.readMessage(YpsoCharacteristic.SETTING_VALUE)).isEqualTo(MessageRead.ReadStatus(1, YpsoReadStatus.INVALID_ID))
    }

    @Test
    fun `every setting value write gets 8 on its final frame and changes nothing, in Run and in Stop`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val rows = phone.rowsWritten()
        phone.selectSetting(YpsoSettings.ACTIVE_PROGRAM)
        assertThat(phone.writeSetting(BasalProgram.B.wire)).isEqualTo(MessageWrite.UnknownOutcome(4, 8))
        assertThat(phone.writeSetting(BasalProgram.A.wire)).isEqualTo(MessageWrite.UnknownOutcome(4, 8))
        phone.selectSetting(YpsoSettings.hourlyRateId(BasalProgram.B, 3).ok())
        assertThat(phone.writeSetting(200)).isEqualTo(MessageWrite.UnknownOutcome(4, 8))
        phone.transport.suspendOnPump(true)
        val stopped = phone.rowsWritten()
        assertThat(phone.writeSetting(200)).isEqualTo(MessageWrite.UnknownOutcome(4, 8))
        assertThat(phone.rowsWritten()).isEqualTo(stopped)
        assertThat(stopped).isEqualTo(rows + 1)
        assertThat(phone.setting()).isEqualTo(50)
        phone.selectSetting(YpsoSettings.ACTIVE_PROGRAM)
        assertThat(phone.setting()).isEqualTo(BasalProgram.A.wire)
    }

    @Test
    fun `reading a setting value does not move the setting selector`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.selectSetting(YpsoSettings.hourlyRateId(BasalProgram.A, 5).ok())
        phone.setting()
        phone.setting()
        assertThat(YpsoSettings.decodeSelectedId(phone.read(YpsoCharacteristic.SETTING_ID)).ok()).isEqualTo(19)
    }

    @Test
    fun `the user switches to the program that holds the rates, which writes one row`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val rows = phone.rowsWritten()
        assertThat(phone.transport.programBasalOnPump(List(24) { 0.5 })).isTrue()
        assertThat(phone.rowsWritten()).isEqualTo(rows + 1)
        val row = phone.newestRow()
        assertThat(row.type).isEqualTo(6)
        assertThat(row.value1).isEqualTo(10)
        assertThat(phone.transport.state().basal).isEqualTo(List(24) { 0.5 })
    }

    @Test
    fun `the user types other rates into the active program, and the menu switches no program while a temporary basal runs`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok())
        val rows = phone.rowsWritten()
        assertThat(phone.transport.programBasalOnPump(List(24) { 0.5 })).isTrue()
        assertThat(phone.transport.programBasalOnPump(List(24) { if (it < 12) 0.75 else 1.2 })).isTrue()
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        phone.selectSetting(YpsoSettings.ACTIVE_PROGRAM)
        assertThat(phone.setting()).isEqualTo(BasalProgram.A.wire)
        phone.selectSetting(YpsoSettings.hourlyRateId(BasalProgram.A, 13).ok())
        assertThat(phone.setting()).isEqualTo(120)
        assertThat(phone.transport.programBasalOnPump(List(24) { 0.005 })).isFalse()
        assertThat(phone.transport.programBasalOnPump(List(23) { 1.0 })).isFalse()
    }

    @Test
    fun `a program switch on the menu writes one row and the pump gives the other program, and none while a temporary basal runs`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.pump.configure { programA.fill(100); programB.fill(60) }
        val rows = phone.rowsWritten()
        assertThat(phone.pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        assertThat(phone.rowsWritten()).isEqualTo(rows + 1)
        assertThat(YpsoHistory.classify(phone.newestRow()).ok()).isEqualTo(HistoryEvent.ProgramChanged(BasalProgram.B))
        assertThat(phone.systemStatus().basalCentiUnitsPerHour).isEqualTo(60)
        phone.selectSetting(YpsoSettings.ACTIVE_PROGRAM)
        assertThat(phone.setting()).isEqualTo(BasalProgram.B.wire)
        assertThat(phone.pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        assertThat(phone.rowsWritten()).isEqualTo(rows + 1)
        phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok())
        val withTemp = phone.rowsWritten()
        assertThat(phone.pump.switchProgramOnPump(BasalProgram.A)).isFalse()
        assertThat(phone.rowsWritten()).isEqualTo(withTemp)
        phone.selectSetting(YpsoSettings.ACTIVE_PROGRAM)
        assertThat(phone.setting()).isEqualTo(BasalProgram.B.wire)
    }

    @Test
    fun `an hourly rate typed on the menu writes no row, reads back and is given in its hour`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val hour = phone.pump.inspect { rules -> rules.pumpClock(phone.now()).hour }
        val rows = phone.rowsWritten()
        assertThat(phone.pump.setHourlyRateOnPump(BasalProgram.A, hour, 1.37)).isTrue()
        assertThat(phone.pump.setHourlyRateOnPump(BasalProgram.B, 3, 0.25)).isTrue()
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.systemStatus().basalCentiUnitsPerHour).isEqualTo(137)
        phone.selectSetting(YpsoSettings.hourlyRateId(BasalProgram.A, hour).ok())
        assertThat(phone.setting()).isEqualTo(137)
        phone.selectSetting(YpsoSettings.hourlyRateId(BasalProgram.B, 3).ok())
        assertThat(phone.setting()).isEqualTo(25)
        assertThat(phone.pump.setHourlyRateOnPump(BasalProgram.A, 24, 1.0)).isFalse()
        assertThat(phone.pump.setHourlyRateOnPump(BasalProgram.A, 0, 0.005)).isFalse()
        assertThat(phone.pump.setHourlyRateOnPump(BasalProgram.A, 0, -0.1)).isFalse()
    }

    @Test
    fun `an event index outside the ring is refused`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val index = phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoSafeVariable.encode(3000).ok())
        assertThat(index.code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
    }

    @Test
    fun `the selector passes the oldest row, and the read after it is refused`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.select(2999)
        assertThat(YpsoHistory.decodeRow(phone.read(YpsoCharacteristic.EVENT_VALUE)).ok().ringIndex).isEqualTo(2999)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.EVENT_VALUE)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
    }

    @Test
    fun `a time write equal to the pump's current second writes no row and keeps the clock`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.setPumpClock(LocalDateTime.of(2026, 12, 15, 12, 0, 0))
        val rows = phone.rowsWritten()
        assertThat(phone.setTime(LocalTime.of(12, 0, 0))).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.time()).isEqualTo(LocalTime.of(12, 0, 0))
    }
}
