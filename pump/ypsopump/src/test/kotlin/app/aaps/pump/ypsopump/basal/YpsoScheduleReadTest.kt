package app.aaps.pump.ypsopump.basal

import app.aaps.pump.ypsopump.driver.KeyOffer
import app.aaps.pump.ypsopump.driver.checkOfferedKey
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.HistoryPhone
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTING_ID
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTING_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_DATE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_TIME
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * The schedule read against the emulated pump in virtual time, each GATT frame taking the 60 ms one takes over the
 * air, with the driver's own session and link. Program A gives 0.50 U/h at 00:00 rising by 0.05 U/h each hour, B 0.40 U/h.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoScheduleReadTest {

    private val context = RuntimeEnvironment.getApplication()
    private val phones = mutableListOf<HistoryPhone>()

    @After
    fun tearDown() {
        phones.forEach { it.close() }
        context.deleteDatabase(FILE)
    }

    private suspend fun TestScope.phone(): HistoryPhone = HistoryPhone(this, context, FILE).also { phones += it }.also {
        it.rig.pump.switchProgramOnPump(BasalProgram.A)
        repeat(24) { hour -> it.rig.pump.setHourlyRateOnPump(BasalProgram.A, hour, A[hour] / 100.0) }
        repeat(24) { hour -> it.rig.pump.setHourlyRateOnPump(BasalProgram.B, hour, 0.4) }
        it.pair()
    }

    private val HistoryPhone.radioReads: Int get() = radio!!.readsOf(SETTING_VALUE)

    private suspend fun HistoryPhone.schedule(): ScheduleRead {
        if (!driver.isConnected) connect()
        return driver.readSchedule()
    }

    private fun profile(rates: List<Int>): List<Pair<Int, Double>> = rates.mapIndexed { hour, rate -> hour * 3600 to rate / 100.0 }

    @Test
    fun `a full read gives the active program, its rates and the pump clock in 55 operations, the same every time`() = runTest {
        val phone = phone()
        val ops = mutableListOf<Int>()
        val durations = mutableListOf<Long>()
        repeat(10) {
            val before = phone.radio!!.reads.values.sum() + phone.radio!!.writes.values.sum()
            val started = testScheduler.currentTime
            val read = phone.schedule()
            durations += testScheduler.currentTime - started
            ops += phone.radio!!.reads.values.sum() + phone.radio!!.writes.values.sum() - before
            assertThat(read).isInstanceOf(ScheduleRead.Read::class.java)
            val schedule = (read as ScheduleRead.Read).schedule
            assertThat(schedule.program).isEqualTo(BasalProgram.A)
            assertThat(schedule.rates).isEqualTo(A)
            assertThat(schedule.clock.pumpWallClock.toLocalDate()).isEqualTo(LocalDateTime.ofEpochSecond(phone.now() / 1000, 0, ZoneOffset.UTC).toLocalDate())
            delay(3_600_000L)
        }
        println("schedule read: operations $ops, virtual ms $durations")
        assertThat(ops.drop(1).toSet()).containsExactly(55)
        assertThat(ops.first()).isAtLeast(55)
        assertThat(phone.radio!!.readsOf(SETTING_ID)).isEqualTo(0)
        assertThat(phone.radio!!.writesOf(SETTING_ID)).isAtLeast(260)
        assertThat(phone.radioReads).isEqualTo(260)
        assertThat(phone.radio!!.readsOf(SYSTEM_DATE)).isEqualTo(20)
        assertThat(phone.radio!!.readsOf(SYSTEM_TIME)).isEqualTo(10)
        assertThat(durations.drop(1).toSet()).hasSize(1)
        assertThat(phone.driver.basal.schedule).isEqualTo(HeldSchedule((phone.driver.basal.schedule!!).schedule, confirmed = true))
    }

    @Test
    fun `a program switch on the pump during a read is seen, and the schedule held before stays, no longer confirmed`() = runTest {
        val phone = phone()
        val first = (phone.schedule() as ScheduleRead.Read).schedule
        val base = phone.radioReads
        phone.radio!!.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 6) assertThat(phone.rig.pump.switchProgramOnPump(BasalProgram.B)).isTrue() }

        assertThat(phone.schedule()).isInstanceOf(ScheduleRead.ChangedDuringRead::class.java)
        assertThat(phone.driver.basal.schedule).isEqualTo(HeldSchedule(first, confirmed = false))
        assertThat(phone.driver.basal.wanted).isFalse()
        delay(YpsoBasal.waitBefore(0))
        assertThat(phone.driver.basal.wanted).isTrue()

        phone.radio!!.afterRead = { _, _ -> }
        val again = (phone.schedule() as ScheduleRead.Read).schedule
        assertThat(again.program).isEqualTo(BasalProgram.B)
        assertThat(again.rates).isEqualTo(List(24) { 40 })
        assertThat(phone.driver.basal.wanted).isFalse()
    }

    @Test
    fun `a rate changed on the pump between two reads is read`() = runTest {
        val phone = phone()
        assertThat((phone.schedule() as ScheduleRead.Read).schedule.rates[7]).isEqualTo(A[7])
        assertThat(phone.rig.pump.setHourlyRateOnPump(BasalProgram.A, 7, 2.0)).isTrue()

        val second = (phone.schedule() as ScheduleRead.Read).schedule

        assertThat(second.rates[7]).isEqualTo(200)
        assertThat(second.rates.filterIndexed { hour, _ -> hour != 7 }).isEqualTo(A.filterIndexed { hour, _ -> hour != 7 })
        assertThat(phone.driver.basal.check(profile(A))).isEqualTo(ProfileCheck.Differs(BasalProgram.A, listOf(7)))
    }

    @Test
    fun `a read interrupted by link loss keeps the schedule held before, no longer confirmed`() = runTest {
        val phone = phone()
        val first = (phone.schedule() as ScheduleRead.Read).schedule
        val base = phone.radioReads
        phone.radio!!.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 10) phone.rig.emulator.breakLink() }

        assertThat(phone.schedule()).isInstanceOf(ScheduleRead.AnswerLost::class.java)

        assertThat(phone.driver.basal.schedule).isEqualTo(HeldSchedule(first, confirmed = false))
        assertThat(phone.driver.basal.check(profile(A))).isEqualTo(ProfileCheck.NotConfirmed)
        assertThat(phone.driver.basal.confirmedRate(3)).isNull()
        assertThat(phone.driver.basal.wanted).isFalse()
        delay(YpsoBasal.waitBefore(0))
        assertThat(phone.driver.basal.wanted).isTrue()
    }

    @Test
    fun `a selector write whose answer is lost is an answer lost`() = runTest {
        val phone = phone()
        phone.schedule()
        val base = phone.radio!!.writesOf(SETTING_ID)
        phone.radio!!.stallWrite = { c, n -> c == SETTING_ID && n == base + 3 }

        assertThat(phone.schedule()).isInstanceOf(ScheduleRead.AnswerLost::class.java)
        assertThat(phone.driver.basal.schedule?.confirmed).isFalse()
    }

    @Test
    fun `a read on a link that is not up reads nothing and sends nothing`() = runTest {
        val phone = phone()
        phone.schedule()
        phone.driver.disconnect()
        val commands = phone.rig.commands()

        assertThat(phone.driver.readSchedule()).isInstanceOf(ScheduleRead.NotRead::class.java)

        assertThat(phone.rig.commands()).isEqualTo(commands)
        assertThat(phone.driver.basal.schedule?.confirmed).isFalse()
    }

    @Test
    fun `a pump restart during a read ends it as a lost answer, and one after it leaves the schedule unconfirmed until read again`() = runTest {
        val phone = phone()
        phone.schedule()
        val base = phone.radio!!.readsOf(SETTING_VALUE)
        phone.radio!!.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 4) phone.rig.emulator.reboot() }
        assertThat(phone.schedule()).isInstanceOf(ScheduleRead.AnswerLost::class.java)

        phone.radio!!.afterRead = { _, _ -> }
        assertThat(phone.schedule()).isInstanceOf(ScheduleRead.Read::class.java)
        assertThat(phone.driver.basal.schedule?.confirmed).isTrue()
        assertThat(phone.driver.basal.wanted).isFalse()

        phone.rig.emulator.reboot()
        assertThat(phone.status()).isInstanceOf(StatusRead.Read::class.java)

        assertThat(phone.driver.basal.schedule?.confirmed).isFalse()
        assertThat(phone.driver.basal.wanted).isTrue()
        assertThat(phone.schedule()).isInstanceOf(ScheduleRead.Read::class.java)
        assertThat(phone.driver.basal.schedule?.confirmed).isTrue()
    }

    @Test
    fun `a stop of the driver during a read keeps nothing`() = runTest {
        val phone = phone()
        val base = phone.radioReads
        phone.radio!!.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 3) phone.driver.stop() }

        assertThat(phone.schedule()).isEqualTo(ScheduleRead.Abandoned)

        assertThat(phone.driver.basal.schedule).isNull()
    }

    @Test
    fun `a pump forgotten during a read keeps nothing`() = runTest {
        val phone = phone()
        phone.schedule()
        val base = phone.radioReads
        phone.radio!!.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 3) phone.driver.forgetPump() }

        assertThat(phone.schedule()).isEqualTo(ScheduleRead.Abandoned)

        assertThat(phone.driver.basal.schedule).isNull()
    }

    @Test
    fun `a new key installed during a read keeps nothing of it`() = runTest {
        val phone = phone()
        val first = (phone.schedule() as ScheduleRead.Read).schedule
        assertThat(phone.rig.pump.setHourlyRateOnPump(BasalProgram.A, 2, 1.5)).isTrue()
        val base = phone.radioReads
        phone.radio!!.afterRead = { c, n ->
            if (c == SETTING_VALUE && n == base + 3) {
                assertThat(phone.driver.offerKey(phone.rig.pump.exchangeKey())).isEqualTo(KeyOffer.Pending)
                launch { phone.driver.checkOfferedKey() }
                yield()
            }
        }

        assertThat(phone.schedule()).isEqualTo(ScheduleRead.Abandoned)

        assertThat(phone.driver.basal.schedule?.schedule).isEqualTo(first)
    }

    @Test
    fun `a history read running at the same time leaves both whole`() = runTest {
        val phone = phone()
        assertThat(phone.read()).isInstanceOf(HistoryOutcome.Read::class.java)
        phone.bolus(1.0)
        assertThat(phone.status()).isInstanceOf(StatusRead.Read::class.java)

        val history = async { phone.driver.readHistory(phone.serial, phone.sync) }
        val schedule = async { phone.driver.readSchedule() }

        assertThat(history.await()).isEqualTo(HistoryOutcome.Read(1, true))
        assertThat((schedule.await() as ScheduleRead.Read).schedule.rates).isEqualTo(A)
    }

    @Test
    fun `a status read adds no pump traffic, also when it triggers a read`() = runTest {
        val phone = phone()
        phone.schedule()
        val reads = phone.radio!!.reads.toMap()
        val writes = phone.radio!!.writes.toMap()
        assertThat(phone.rig.pump.setHourlyRateOnPump(BasalProgram.A, phone.pumpHour(), 3.0)).isTrue()

        assertThat(phone.status()).isInstanceOf(StatusRead.Read::class.java)

        assertThat(phone.driver.basal.wanted).isTrue()
        assertThat(phone.radio!!.writes).isEqualTo(writes)
        assertThat(phone.radio!!.reads).isEqualTo(reads + (SYSTEM_STATUS to (reads[SYSTEM_STATUS] ?: 0) + 1))
    }

    @Test
    fun `history with a clock change row or other rows does not doubt the schedule`() = runTest {
        val phone = phone()
        assertThat(phone.read()).isInstanceOf(HistoryOutcome.Read::class.java)
        phone.schedule()

        phone.bolus(0.5)
        phone.read()
        assertThat(phone.driver.basal.wanted).isFalse()
        assertThat(phone.driver.basal.schedule?.confirmed).isTrue()

        assertThat(phone.rig.pump.setClockOnPump(LocalDateTime.ofEpochSecond(phone.now() / 1000 + 30, 0, ZoneOffset.UTC))).isTrue()
        phone.read()
        assertThat(phone.driver.basal.wanted).isFalse()
        assertThat(phone.driver.basal.schedule?.confirmed).isTrue()
    }

    @Test
    fun `a program change row and a clock change row read again above a held cursor trigger nothing more`() = runTest {
        val phone = phone()
        assertThat(phone.read()).isInstanceOf(HistoryOutcome.Read::class.java)
        assertThat(phone.rig.pump.squareBolusOnPump(2.0, 120)).isTrue()
        assertThat(phone.rig.pump.setClockOnPump(LocalDateTime.ofEpochSecond(phone.now() / 1000 + 30, 0, ZoneOffset.UTC))).isTrue()
        assertThat(phone.rig.pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        phone.read()
        assertThat(phone.driver.basal.wanted).isTrue()
        phone.schedule()
        assertThat(phone.driver.basal.wanted).isFalse()

        val rowsReadBefore = phone.radio!!.reads[EVENT_VALUE] ?: 0
        phone.read()

        assertThat((phone.radio!!.reads[EVENT_VALUE] ?: 0) - rowsReadBefore).isAtLeast(4)
        assertThat(phone.driver.basal.wanted).isFalse()
        assertThat(phone.driver.basal.schedule?.confirmed).isTrue()
    }

    @Test
    fun `with the pump clock off the profile is set by the pump's hours, and the rate follows the pump's hour`() = runTest {
        val phone = phone()
        assertThat(phone.rig.pump.driftClock(4 * 60_000L)).isTrue()
        phone.schedule()
        assertThat(phone.driver.basal.check(profile(A))).isEqualTo(ProfileCheck.Set)

        assertThat(phone.rig.pump.driftClock(3 * 3_600_000L)).isTrue()
        phone.schedule()

        assertThat(phone.driver.basal.check(profile(A))).isEqualTo(ProfileCheck.Set)
        val pumpHour = phone.driver.basal.pumpHour(phone.now())!!
        assertThat(pumpHour).isEqualTo(phone.pumpHour(184 * 60_000L))
        assertThat(pumpHour).isNotEqualTo(LocalDateTime.ofEpochSecond(phone.now() / 1000, 0, ZoneOffset.UTC).hour)
        assertThat(phone.driver.basal.confirmedRate(pumpHour)).isEqualTo(A[pumpHour])
    }

    @Test
    fun `a clock read across the pump's midnight reads the time again, and a date that keeps moving is not read`() = runTest {
        val phone = phone()
        val dates = phone.radio!!.readsOf(SYSTEM_DATE)
        phone.radio!!.afterRead = { c, n -> if (c == SYSTEM_DATE && n == dates + 1) phone.rig.pump.setClockOnPump(LocalDateTime.of(2027, 1, 1, 0, 0, 1)) }
        val read = phone.schedule() as ScheduleRead.Read
        assertThat(read.schedule.clock.pumpWallClock.toLocalDate()).isEqualTo(java.time.LocalDate.of(2027, 1, 1))
        assertThat(read.schedule.clock.pumpWallClock.hour).isEqualTo(0)

        val again = phone.radio!!.readsOf(SYSTEM_DATE)
        phone.radio!!.afterRead = { c, n ->
            if (c == SYSTEM_DATE && n == again + 1) phone.rig.pump.setClockOnPump(LocalDateTime.of(2027, 2, 1, 0, 0, 1))
            if (c == SYSTEM_DATE && n == again + 2) phone.rig.pump.setClockOnPump(LocalDateTime.of(2027, 3, 1, 0, 0, 1))
        }
        assertThat(phone.schedule()).isEqualTo(ScheduleRead.NotRead("the pump's date changed twice during the clock read"))
    }

    @Test
    fun `a read that does not end within its deadline is cut as a lost answer`() = runTest {
        val phone = phone()
        phone.schedule()
        phone.radio!!.afterRead = { c, _ -> if (c == SETTING_VALUE) delay(4_000) }

        assertThat(phone.schedule()).isEqualTo(ScheduleRead.AnswerLost("the read did not end within ${YpsoScheduleReader.DEADLINE_MILLIS} ms"))
        assertThat(phone.driver.basal.schedule?.confirmed).isFalse()
    }

    @Test
    fun `a key the pump rejects during a read ends it, unconfirmed, with the key problem raised, and no read is tried without a key`() = runTest {
        val phone = phone()
        phone.schedule()
        val base = phone.radioReads
        phone.radio!!.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 3) phone.rig.pump.expireKey() }

        assertThat(phone.schedule()).isInstanceOf(ScheduleRead.NotRead::class.java)
        assertThat(phone.driver.problem.value).isEqualTo(app.aaps.pump.ypsopump.driver.YpsoProblem.KEY_REJECTED)
        assertThat(phone.driver.basal.schedule?.confirmed).isFalse()

        val reads = phone.radioReads
        assertThat(phone.driver.readSchedule()).isEqualTo(ScheduleRead.NotRead("no usable key"))
        assertThat(phone.radioReads).isEqualTo(reads)
    }

    @Test
    fun `a read whose answer does not come is an answer lost`() = runTest {
        val phone = phone()
        phone.schedule()
        val base = phone.radioReads
        phone.radio!!.stall = { c, n -> c == SETTING_VALUE && n == base + 4 }

        assertThat(phone.schedule()).isInstanceOf(ScheduleRead.AnswerLost::class.java)
        assertThat(phone.driver.basal.schedule?.confirmed).isFalse()
    }

    @Test
    fun `a key rejected on a read during a schedule read ends it as not read`() = runTest {
        val phone = phone()
        val base = phone.radio!!.readsOf(SETTING_VALUE)
        phone.radio!!.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 3) phone.rig.pump.expireKey() }

        assertThat(phone.schedule()).isEqualTo(ScheduleRead.NotRead("the pump rejected the key"))
    }

    @Test
    fun `a key rejected before a read leaves the schedule unconfirmed without a read`() = runTest {
        val phone = phone()
        phone.schedule()
        phone.rig.pump.expireKey()
        assertThat(phone.status()).isEqualTo(StatusRead.KeyRejected)
        assertThat(phone.driver.basal.schedule?.confirmed).isTrue()

        assertThat(phone.driver.readSchedule()).isEqualTo(ScheduleRead.NotRead("no usable key"))

        assertThat(phone.driver.basal.schedule?.confirmed).isFalse()
    }

    private fun HistoryPhone.pumpHour(driftMillis: Long = 0): Int = LocalDateTime.ofEpochSecond(Math.floorDiv(now() + driftMillis, 1000L), 0, ZoneOffset.UTC).hour

    private companion object {

        const val FILE = "ypso_schedule_read_test.db"
        val A = List(24) { 50 + 5 * it }
    }
}
