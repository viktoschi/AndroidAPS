package app.aaps.pump.ypsopump.basal

import app.aaps.pump.ypsopump.history.PumpClockReading
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.SystemStatus
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/** The rules on what the driver holds, with the pump clock and status given as the pump would report them. */
class YpsoBasalTest {

    private var reboot: Long? = 7L
    private var phone = at(6)
    private var elapsed: Long? = null
    private val basal = YpsoBasal({ reboot }, { phone }, { elapsed ?: phone })

    /** Phone time of 2026-12-15 [hour]:[minute]:[second] UTC. */
    private fun at(hour: Int, minute: Int = 30, second: Int = 0): Long = LocalDateTime.of(2026, 12, 15, hour, minute, second).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun clock(pumpAhead: Long = 0, phone: Long = at(6)) =
        PumpClockReading(LocalDateTime.ofEpochSecond(Math.floorDiv(phone + pumpAhead, 1000L), ((phone + pumpAhead) % 1000).toInt() * 1_000_000, ZoneOffset.UTC), phone, 50, phone)

    private fun read(rates: List<Int> = A, program: BasalProgram = BasalProgram.A, pumpAhead: Long = 0, phone: Long = this.phone) =
        basal.finished(ScheduleRead.Read(PumpSchedule(program, rates, phone, reboot!!, clock(pumpAhead, phone))), basal.begin())

    /** [block] with monotonic time at [time], on the time base of the readings' phone times. */
    private fun <T> carriedTo(time: Long, block: () -> T): T {
        elapsed = time
        return block().also { elapsed = null }
    }

    private fun minutes(minutes: Double) {
        phone += (minutes * 60_000).toLong()
    }

    private fun profile(rates: List<Int>) = rates.mapIndexed { hour, rate -> hour * 3600 to rate / 100.0 }

    /** A profile no schedule of these tests has. */
    private val asked = profile(List(24) { 300 })

    private fun status(basal: Long, percent: Long = 100, mode: PumpMode = PumpMode.RUNNING, reservoir: Reservoir = Reservoir.Level(10_000)) =
        SystemStatus(mode, reservoir, 3, basal, percent, if (percent == 100L) 0 else 30)

    private fun row(type: Int) = HistoryRow(0, type, 0, 0, 0, 1, 0)

    @Test
    fun `nothing read reports no profile set, no rate and wants a read`() {
        assertThat(basal.check(profile(A))).isEqualTo(ProfileCheck.NotRead)
        assertThat(basal.confirmedRate(3)).isNull()
        assertThat(carriedTo(at(6)) { basal.pumpHour() }).isNull()
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a confirmed schedule equal to the profile is set, and one that differs names its hours`() {
        read()
        assertThat(basal.wanted).isFalse()
        assertThat(basal.check(profile(A))).isEqualTo(ProfileCheck.Set)
        assertThat(basal.check(profile(A.mapIndexed { hour, rate -> if (hour == 3 || hour == 20) rate + 1 else rate }))).isEqualTo(ProfileCheck.Differs(BasalProgram.A, listOf(3, 20)))
    }

    @Test
    fun `a profile rate matches the pump rate nearest to it, and no other`() {
        read()
        fun off(by: Double) = basal.check(A.mapIndexed { hour, rate -> hour * 3600 to rate / 100.0 + if (hour == 4) by else 0.0 })
        assertThat(basal.check(profile(A))).isEqualTo(ProfileCheck.Set)
        assertThat(basal.check(A.mapIndexed { hour, rate -> hour * 3600 to (rate - 30) / 100.0 + 0.1 + 0.2 })).isEqualTo(ProfileCheck.Set)
        assertThat(off(0.004)).isEqualTo(ProfileCheck.Set)
        assertThat(off(-0.004)).isEqualTo(ProfileCheck.Set)
        assertThat(off(0.005)).isEqualTo(ProfileCheck.Set)
        assertThat(off(-0.005)).isEqualTo(ProfileCheck.Set)
        assertThat(off(0.006)).isEqualTo(ProfileCheck.Differs(BasalProgram.A, listOf(4)))
        assertThat(off(-0.006)).isEqualTo(ProfileCheck.Differs(BasalProgram.A, listOf(4)))
        assertThat(off(0.01)).isEqualTo(ProfileCheck.Differs(BasalProgram.A, listOf(4)))
    }

    @Test
    fun `a profile whose rate changes off the full hour, or that does not start at 00 00, cannot be held`() {
        read(List(24) { 100 })
        assertThat(basal.check(listOf(0 to 1.0, 5 * 3600 + 1800 to 1.2, 6 * 3600 to 1.0))).isEqualTo(ProfileCheck.Unfit(UnfitProfile.OffTheHour(listOf(5 * 3600 + 1800))))
        assertThat(basal.check(listOf(0 to 1.0, 23 * 3600 + 1800 to 0.9))).isEqualTo(ProfileCheck.Unfit(UnfitProfile.OffTheHour(listOf(23 * 3600 + 1800))))
        assertThat(basal.check(listOf(3600 to 1.0))).isEqualTo(ProfileCheck.Unfit(UnfitProfile.NotFromMidnight))
        assertThat(basal.check(emptyList())).isEqualTo(ProfileCheck.Unfit(UnfitProfile.NotFromMidnight))
        assertThat(basal.check(listOf(0 to 1.0, 1800 to 1.0, 7200 to 1.0))).isEqualTo(ProfileCheck.Set)
        assertThat(basal.check(listOf(0 to 1.0, 7200 to 1.2))).isEqualTo(ProfileCheck.Differs(BasalProgram.A, (2 until 24).toList()))
    }

    @Test
    fun `a profile outside 0 to 40 U per hour cannot be held, and 0 and 40 can`() {
        read(List(24) { if (it < 12) 0 else 4000 })
        assertThat(basal.check(listOf(0 to 0.0, 12 * 3600 to 40.0))).isEqualTo(ProfileCheck.Set)
        assertThat(basal.check(listOf(0 to 0.0, 12 * 3600 to 40.01))).isEqualTo(ProfileCheck.Unfit(UnfitProfile.OutOfRange(listOf(40.01))))
        assertThat(basal.check(listOf(0 to -0.01, 12 * 3600 to 40.0))).isEqualTo(ProfileCheck.Unfit(UnfitProfile.OutOfRange(listOf(-0.01))))
    }

    @Test
    fun `a profile the pump cannot hold is refused for that reason, whatever is held`() {
        val unfit = listOf(0 to 1.0, 1800 to 1.2)
        assertThat(basal.check(unfit)).isEqualTo(ProfileCheck.Unfit(UnfitProfile.OffTheHour(listOf(1800))))
        read()
        basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin())
        assertThat(basal.check(unfit)).isEqualTo(ProfileCheck.Unfit(UnfitProfile.OffTheHour(listOf(1800))))
    }

    @Test
    fun `a pump clock that is off leaves an equal profile set, as the pump gives the rates by its own hours`() {
        read(pumpAhead = 3 * 3_600_000L)
        assertThat(basal.check(profile(A))).isEqualTo(ProfileCheck.Set)
        read(pumpAhead = -7 * 60_000L)
        assertThat(basal.check(profile(A))).isEqualTo(ProfileCheck.Set)
    }

    @Test
    fun `the newest clock reading gives the pump's hour, whether a history scan or a schedule read took it`() {
        read(phone = at(6))
        basal.scanned(emptyList(), clock(pumpAhead = 3_600_000L, phone = at(7)))
        assertThat(carriedTo(at(7)) { basal.pumpHour() }).isEqualTo(8)
        basal.scanned(emptyList(), clock(pumpAhead = 0, phone = at(5)))
        assertThat(carriedTo(at(7)) { basal.pumpHour() }).isEqualTo(8)
        read(phone = at(8))
        assertThat(carriedTo(at(8)) { basal.pumpHour() }).isEqualTo(8)
    }

    @Test
    fun `the pump's clock goes on with monotonic time when the phone's clock is set back`() {
        phone = at(10)
        elapsed = MONOTONIC
        basal.scanned(emptyList(), PumpClockReading(LocalDateTime.of(2026, 12, 15, 10, 30), at(10), 50, MONOTONIC))
        phone = at(9, 40)
        elapsed = MONOTONIC + 10 * 60_000L
        assertThat(basal.pumpHour()).isEqualTo(10)
        assertThat(basal.pumpWallClock()).isEqualTo(LocalDateTime.of(2026, 12, 15, 10, 40))
    }

    @Test
    fun `of two clock readings the one taken later by monotonic time is held, whatever their phone times`() {
        val newer = PumpClockReading(LocalDateTime.of(2026, 12, 15, 10, 40, 30), at(9, 40), 50, MONOTONIC + 10 * 60_000L)
        basal.scanned(emptyList(), PumpClockReading(LocalDateTime.of(2026, 12, 15, 10, 30), at(10), 50, MONOTONIC))
        phone = newer.phoneMillis
        elapsed = newer.elapsedMillis
        basal.scanned(emptyList(), newer)
        assertThat(basal.pumpWallClock()).isEqualTo(newer.pumpWallClock)
        basal.scanned(emptyList(), PumpClockReading(LocalDateTime.of(2026, 12, 15, 10, 35), at(10, 35), 50, MONOTONIC + 5 * 60_000L))
        assertThat(basal.pumpWallClock()).isEqualTo(newer.pumpWallClock)
    }

    @Test
    fun `the rate is the confirmed schedule's at the pump's hour, not the phone's`() {
        read(pumpAhead = 3 * 3_600_000L)
        assertThat(carriedTo(at(10)) { basal.pumpHour() }).isEqualTo(13)
        assertThat(basal.confirmedRate(carriedTo(at(10)) { basal.pumpHour() }!!)).isEqualTo(A[13])
    }

    @Test
    fun `a read that does not complete keeps the schedule held before, unconfirmed, and is retried after the first interval`() {
        listOf(ScheduleRead.ChangedDuringRead("switched"), ScheduleRead.AnswerLost("lost"), ScheduleRead.NotRead("refused")).forEach { failed ->
            read()
            val held = basal.schedule!!.schedule
            basal.finished(failed, basal.begin())
            assertThat(basal.schedule).isEqualTo(HeldSchedule(held, confirmed = false))
            assertThat(basal.check(profile(A))).isEqualTo(ProfileCheck.NotConfirmed)
            assertThat(basal.confirmedRate(3)).isNull()
            assertThat(basal.wanted).isFalse()
            minutes(3.9)
            assertThat(basal.wanted).isFalse()
            minutes(0.1)
            assertThat(basal.wanted).isTrue()
        }
        read()
        basal.finished(ScheduleRead.Abandoned, basal.begin())
        assertThat(basal.schedule?.confirmed).isTrue()
        assertThat(basal.wanted).isFalse()
    }

    @Test
    fun `failed reads in a row are retried at 5, 5, 5, 10, 20, 40 and then every 60 minutes, and a read that succeeds starts them again`() {
        val waits = mutableListOf<Int>()
        repeat(9) {
            basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin())
            var waited = 0
            while (!basal.wanted) {
                minutes(1.0)
                waited++
            }
            waits += waited
        }
        assertThat(waits).containsExactly(4, 4, 4, 9, 19, 39, 59, 59, 59).inOrder()
        read()
        basal.finished(ScheduleRead.NotRead("refused"), basal.begin())
        minutes(4.0)
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a failed read before any was read is retried at the intervals too`() {
        assertThat(basal.wanted).isTrue()
        basal.finished(ScheduleRead.NotRead("refused"), basal.begin())
        assertThat(basal.wanted).isFalse()
        assertThat(basal.check(profile(A))).isEqualTo(ProfileCheck.NotRead)
        minutes(4.0)
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a trigger during a read keeps a read wanted after it`() {
        val began = basal.begin()
        basal.want()
        basal.finished(ScheduleRead.Read(PumpSchedule(BasalProgram.A, A, at(6), 7, clock())), began)
        assertThat(basal.schedule?.confirmed).isTrue()
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a pump restart after the read unconfirms the schedule and wants a read`() {
        read()
        reboot = 8
        assertThat(basal.schedule?.confirmed).isFalse()
        assertThat(basal.wanted).isTrue()
        assertThat(basal.check(profile(A))).isEqualTo(ProfileCheck.NotConfirmed)
        read()
        assertThat(basal.schedule?.confirmed).isTrue()
        assertThat(basal.wanted).isFalse()
    }

    @Test
    fun `a read that fails after a restart is retried at the intervals, and another restart wants one at once`() {
        read()
        reboot = 8
        basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin())
        assertThat(basal.wanted).isFalse()
        minutes(4.0)
        assertThat(basal.wanted).isTrue()
        basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin())
        assertThat(basal.wanted).isFalse()
        reboot = 9
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a program change row unconfirms and wants a read, a clock change row and other rows neither`() {
        read()
        basal.scanned(listOf(row(2), row(9), row(12), row(13), row(14), row(23)), clock())
        assertThat(basal.wanted).isFalse()
        assertThat(basal.schedule?.confirmed).isTrue()
        basal.scanned(listOf(row(6)), clock())
        assertThat(basal.wanted).isTrue()
        assertThat(basal.schedule?.confirmed).isFalse()
        read()
        basal.scanned(emptyList(), clock(), rowsLost = true)
        assertThat(basal.wanted).isTrue()
        assertThat(basal.schedule?.confirmed).isFalse()
    }

    @Test
    fun `while the schedule differs a read again is due at 5, 5, 5, 10, 20, 40 and then every 60 minutes after the last read`() {
        read()
        val gaps = mutableListOf<Int>()
        repeat(9) {
            var waited = 0
            while (!basal.recheckDue(asked)) {
                minutes(1.0)
                waited++
            }
            gaps += waited
            read()
        }
        assertThat(gaps).containsExactly(4, 4, 4, 9, 19, 39, 59, 59, 59).inOrder()
    }

    @Test
    fun `a read again is counted once when due, and asking again does not make it due`() {
        read()
        minutes(4.0)
        assertThat(basal.recheckDue(asked)).isTrue()
        repeat(100) { assertThat(basal.recheckDue(asked)).isFalse() }
        read()
        minutes(3.9)
        assertThat(basal.recheckDue(asked)).isFalse()
        minutes(0.1)
        assertThat(basal.recheckDue(asked)).isTrue()
    }

    @Test
    fun `the intervals start again when a read gives other rates or another program, and not when it gives the same`() {
        read()
        repeat(6) {
            minutes(60.0)
            assertThat(basal.recheckDue(asked)).isTrue()
            read()
        }
        minutes(19.0)
        assertThat(basal.recheckDue(asked)).isFalse()
        repeat(3) {
            read(A.mapIndexed { hour, rate -> if (hour == 3) rate + 1 else rate })
            minutes(4.0)
            assertThat(basal.recheckDue(asked)).isTrue()
        }
        read(A.mapIndexed { hour, rate -> if (hour == 3) rate + 1 else rate })
        minutes(4.0)
        assertThat(basal.recheckDue(asked)).isFalse()
        read(A.mapIndexed { hour, rate -> if (hour == 3) rate + 1 else rate }, program = BasalProgram.B)
        minutes(4.0)
        assertThat(basal.recheckDue(asked)).isTrue()
    }

    @Test
    fun `the intervals start again when another profile is asked for, and not when the same is asked again`() {
        read()
        repeat(6) {
            minutes(60.0)
            assertThat(basal.recheckDue(asked)).isTrue()
            read()
        }
        minutes(19.0)
        assertThat(basal.recheckDue(profile(List(24) { 300 }))).isFalse()
        assertThat(basal.recheckDue(profile(List(24) { 301 }))).isTrue()
        read()
        minutes(3.9)
        assertThat(basal.recheckDue(profile(List(24) { 301 }))).isFalse()
        minutes(0.1)
        assertThat(basal.recheckDue(profile(List(24) { 301 }))).isTrue()
    }

    @Test
    fun `a profile the pump cannot hold is never due for a read again`() {
        read()
        minutes(120.0)
        assertThat(basal.recheckDue(listOf(0 to 1.0, 1800 to 2.0))).isFalse()
        assertThat(basal.recheckDue(asked)).isTrue()
    }

    @Test
    fun `a read not tried for want of a key leaves the schedule unconfirmed and a read wanted at once, unlike one that failed`() {
        read()
        basal.notTried()
        assertThat(basal.schedule?.confirmed).isFalse()
        assertThat(basal.wanted).isTrue()
        read()
        basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin())
        assertThat(basal.schedule?.confirmed).isFalse()
        assertThat(basal.wanted).isFalse()
    }

    @Test
    fun `nothing confirmed is never due for a read again`() {
        assertThat(basal.recheckDue(asked)).isFalse()
        read()
        basal.scanned(listOf(row(6)), clock())
        minutes(120.0)
        assertThat(basal.recheckDue(asked)).isFalse()
    }

    @Test
    fun `a status the schedule explains triggers nothing, with or without a temporary basal, whichever way it rounds`() {
        read(List(24) { 101 })
        carriedTo(at(9)) { basal.statusRead(status(101)) }
        carriedTo(at(9)) { basal.statusRead(status(50, percent = 50)) }
        carriedTo(at(9)) { basal.statusRead(status(51, percent = 50)) }
        carriedTo(at(9)) { basal.statusRead(status(152, percent = 150)) }
        assertThat(basal.wanted).isFalse()
        carriedTo(at(9)) { basal.statusRead(status(153, percent = 150)) }
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a status the schedule does not explain at the pump's hour unconfirms it and wants a read`() {
        read(pumpAhead = 2 * 3_600_000L)
        carriedTo(at(9)) { basal.statusRead(status(A[9].toLong())) }
        assertThat(basal.wanted).isTrue()
        assertThat(basal.schedule?.confirmed).isFalse()

        read(pumpAhead = 2 * 3_600_000L)
        carriedTo(at(9)) { basal.statusRead(status(A[11].toLong())) }
        assertThat(basal.wanted).isFalse()
    }

    @Test
    fun `a status in Stop, at a level of 0 or unknown, or under a 0 percent temporary basal says nothing`() {
        read()
        carriedTo(at(9)) { basal.statusRead(status(0, mode = PumpMode.STOPPED)) }
        carriedTo(at(9)) { basal.statusRead(status(0, reservoir = Reservoir.Level(0))) }
        carriedTo(at(9)) { basal.statusRead(status(0, reservoir = Reservoir.Unknown)) }
        carriedTo(at(9)) { basal.statusRead(status(0, percent = 0)) }
        assertThat(basal.wanted).isFalse()
        carriedTo(at(9)) { basal.statusRead(status(0)) }
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `near a full hour of the pump's clock either hour's rate explains a status`() {
        read()
        carriedTo(at(9, 58, 30)) { basal.statusRead(status(A[10].toLong())) }
        carriedTo(at(9, 1, 30)) { basal.statusRead(status(A[8].toLong())) }
        assertThat(basal.wanted).isFalse()
        carriedTo(at(9, 57, 30)) { basal.statusRead(status(A[10].toLong())) }
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a read that gives back the same schedule is not repeated for the same rate in the same hour, and is for another rate, hour or schedule`() {
        read()
        carriedTo(at(9)) { basal.statusRead(status(999)) }
        assertThat(basal.wanted).isTrue()
        read()
        carriedTo(at(9, 45)) { basal.statusRead(status(999)) }
        assertThat(basal.wanted).isFalse()
        assertThat(basal.schedule?.confirmed).isTrue()
        carriedTo(at(9, 50)) { basal.statusRead(status(998)) }
        assertThat(basal.wanted).isTrue()
        read()
        carriedTo(at(10)) { basal.statusRead(status(999)) }
        assertThat(basal.wanted).isTrue()
        read(A.map { it + 1 })
        carriedTo(at(9)) { basal.statusRead(status(999)) }
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a reset forgets the schedule and the clock and wants a read`() {
        read()
        basal.reset()
        assertThat(basal.schedule).isNull()
        assertThat(carriedTo(at(9)) { basal.pumpHour() }).isNull()
        assertThat(basal.wanted).isTrue()
    }

    @Test
    fun `a reset forgets failed reads and reads again`() {
        repeat(5) { basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin()) }
        read()
        repeat(5) {
            minutes(60.0)
            assertThat(basal.recheckDue(asked)).isTrue()
            read()
        }
        basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin())
        basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin())
        basal.reset()
        basal.finished(ScheduleRead.AnswerLost("lost"), basal.begin())
        minutes(4.0)
        assertThat(basal.wanted).isTrue()
        read()
        minutes(4.0)
        assertThat(basal.recheckDue(asked)).isTrue()
    }

    private class Alerts : YpsoBasalAlerts {

        val posted = mutableListOf<List<Int>>()
        var taken = 0

        override fun differs(program: BasalProgram, hours: List<Int>) {
            posted += hours
        }

        override fun matches() {
            taken++
        }
    }

    @Test
    fun `the mismatch is posted once per cause and taken back once a confirmed schedule matches or nothing is held`() {
        val alerts = Alerts()
        val board = MismatchBoard(alerts)
        board.review(ProfileCheck.Set)
        assertThat(alerts.taken).isEqualTo(0)
        board.review(ProfileCheck.Differs(BasalProgram.A, listOf(3)))
        board.review(ProfileCheck.Differs(BasalProgram.A, listOf(3)))
        board.review(ProfileCheck.NotConfirmed)
        assertThat(alerts.posted).containsExactly(listOf(3))
        board.review(ProfileCheck.Differs(BasalProgram.A, listOf(3, 4)))
        assertThat(alerts.posted).containsExactly(listOf(3), listOf(3, 4)).inOrder()
        board.review(ProfileCheck.Set)
        board.review(ProfileCheck.Set)
        assertThat(alerts.taken).isEqualTo(1)
        board.review(ProfileCheck.Differs(BasalProgram.B, listOf(1)))
        board.review(ProfileCheck.NotRead)
        assertThat(alerts.taken).isEqualTo(2)
        assertThat(alerts.posted).hasSize(3)
        board.review(ProfileCheck.Differs(BasalProgram.B, listOf(1)))
        board.review(ProfileCheck.Unfit(UnfitProfile.NotFromMidnight))
        assertThat(alerts.taken).isEqualTo(3)
    }

    private companion object {

        val A = List(24) { 50 + 5 * it }

        /** A monotonic time far from the phone times, as time since boot is. */
        const val MONOTONIC = 7_200_000L
    }
}
