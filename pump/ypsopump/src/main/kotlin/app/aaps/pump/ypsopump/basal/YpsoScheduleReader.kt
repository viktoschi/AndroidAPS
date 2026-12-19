package app.aaps.pump.ypsopump.basal

import app.aaps.pump.ypsopump.history.PumpClockReading
import app.aaps.pump.ypsopump.link.EncryptedRead
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.YpsoLink
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoClock
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoSettings
import app.aaps.pump.ypsopump.session.YpsoSession
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.LocalTime

/**
 * A basal program as read from the pump: [rates] are its hourly rates in centi-units per hour, from 00:00 to 23:00 on
 * the pump's clock. [readAt] is the phone time the read ended, [rebootCounter] the pump's while it was read, and
 * [clock] the pump clock read with it.
 */
data class PumpSchedule(val program: BasalProgram, val rates: List<Int>, val readAt: Long, val rebootCounter: Long, val clock: PumpClockReading)

/** What one schedule read found. Only [Read] says what the pump runs. */
sealed interface ScheduleRead {

    data class Read(val schedule: PumpSchedule) : ScheduleRead

    /** The active program differed before and after the rates: what was read may mix two programs. */
    data class ChangedDuringRead(val reason: String) : ScheduleRead

    /** The link went down during the read, or a step's answer did not come: what that step did on the pump is unknown. */
    data class AnswerLost(val reason: String) : ScheduleRead

    /** The pump refused a step, answered what does not decode, or was not reached before the read began. */
    data class NotRead(val reason: String) : ScheduleRead

    /** The driver was stopped, the pump forgotten or the key changed during the read: nothing was kept. */
    data object Abandoned : ScheduleRead
}

/**
 * Reads the active program, its 24 hourly rates and the pump clock, then the active program again, over [link] with
 * selector writes and reads only. A setting is read only after the pump accepted the write that selects it.
 */
class YpsoScheduleReader(
    private val link: YpsoLink,
    private val session: YpsoSession,
    private val now: () -> Long,
    private val deadlineMillis: Long = DEADLINE_MILLIS
) {

    suspend fun read(): ScheduleRead =
        withTimeoutOrNull(deadlineMillis) {
            try {
                Pass().run()
            } catch (stop: Stop) {
                stop.result
            }
        } ?: ScheduleRead.AnswerLost("the read did not end within $deadlineMillis ms")

    private class Stop(val result: ScheduleRead) : Exception(null, null, false, false)

    private fun stop(result: ScheduleRead): Nothing = throw Stop(result)

    private inner class Pass {

        private var answered = false

        suspend fun run(): ScheduleRead {
            val before = program()
            val rates = (0 until HOURS).map { hour -> rate(before, hour) }
            val clock = clock()
            val after = program()
            if (after != before) return ScheduleRead.ChangedDuringRead("the active program was $before before the rates and $after after them")
            val counter = session.rebootCounter ?: return ScheduleRead.NotRead("no reboot counter")
            return ScheduleRead.Read(PumpSchedule(before, rates, now(), counter, clock))
        }

        private suspend fun program(): BasalProgram = decoded(setting(YpsoSettings.ACTIVE_PROGRAM), "active program", YpsoSettings::decodeActiveProgram)

        private suspend fun rate(program: BasalProgram, hour: Int): Int {
            val id = (YpsoSettings.hourlyRateId(program, hour) as YpsoEncoding.Ok).value
            return decoded(setting(id), "rate of $program at $hour:00", YpsoSettings::decodeHourlyRate).toInt()
        }

        private suspend fun setting(id: Int): ByteArray {
            val select = (YpsoCommands.selectSetting(id) as YpsoEncoding.Ok).value
            when (val written = link.write(YpsoCharacteristic.SETTING_ID, select)) {
                EncryptedWrite.Accepted     -> Unit
                EncryptedWrite.NotConnected -> stop(notConnected("selecting setting $id"))
                is EncryptedWrite.Unknown   -> stop(ScheduleRead.AnswerLost("selecting setting $id: ${written.reason}"))
                EncryptedWrite.KeyRejected  -> stop(ScheduleRead.NotRead("the pump rejected the key"))
                else                        -> stop(failed("selecting setting $id: $written"))
            }
            return body(YpsoCharacteristic.SETTING_VALUE)
        }

        private suspend fun clock(): PumpClockReading {
            val dateBefore = date()
            var time = time()
            val date = date()
            if (date != dateBefore) {
                time = time()
                if (date() != date) stop(ScheduleRead.NotRead("the pump's date changed twice during the clock read"))
            }
            val (wall, phone) = time
            return PumpClockReading(date.atTime(wall), phone.first + (phone.last - phone.first) / 2, (phone.last - phone.first + 1) / 2)
        }

        private suspend fun date(): LocalDate = decoded(body(YpsoCharacteristic.SYSTEM_DATE), "pump date", YpsoClock::decodeDate)

        private suspend fun time(): Pair<LocalTime, LongRange> {
            val before = now()
            val time = decoded(body(YpsoCharacteristic.SYSTEM_TIME), "pump time", YpsoClock::decodeTime)
            return time to before..now()
        }

        private fun <T> decoded(body: ByteArray, what: String, decode: (ByteArray) -> YpsoDecoding<T>): T = when (val decoded = decode(body)) {
            is YpsoDecoding.Ok      -> decoded.value
            is YpsoDecoding.Failure -> stop(ScheduleRead.NotRead("$what: ${decoded.reason}"))
        }

        private suspend fun body(characteristic: YpsoCharacteristic): ByteArray = when (val read = link.read(characteristic)) {
            is EncryptedRead.Body      -> {
                answered = true
                read.body
            }

            EncryptedRead.KeyRejected  -> stop(ScheduleRead.NotRead("the pump rejected the key"))
            EncryptedRead.NotConnected -> stop(notConnected("reading $characteristic"))
            is EncryptedRead.NotRead   -> stop(failed("reading $characteristic: ${read.reason}"))
        }

        private fun notConnected(step: String): ScheduleRead =
            if (answered) ScheduleRead.AnswerLost("$step: the link went down") else ScheduleRead.NotRead("$step: not connected")

        /** A step that ended with the link down lost its answer; with the link up the pump answered and refused. */
        private fun failed(reason: String): ScheduleRead = if (link.isReady) ScheduleRead.NotRead(reason) else ScheduleRead.AnswerLost(reason)
    }

    companion object {

        const val HOURS = 24

        /** Chosen, as the history scan's deadline: a read that has not ended by then is cut, which closes the link. */
        const val DEADLINE_MILLIS = 90_000L
    }
}
