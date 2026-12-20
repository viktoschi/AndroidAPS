package app.aaps.pump.ypsopump

import app.aaps.core.data.model.TE
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.HistoryPhone
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ALARM_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_HISTORY_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoPumpRingsPluginTest {

    private val context = RuntimeEnvironment.getApplication()
    private val rig = TempBasalRig(context, List(24) { 80 }, FILE)

    @After
    fun tearDown() = rig.close()

    private fun readHistory() {
        val command = YpsoReadHistory("test")
        rig.command { executeCustomCommand(command) }
        assertThat(command.outcome).isInstanceOf(HistoryOutcome.Read::class.java)
    }

    private fun readRings(): YpsoReadRings {
        val command = YpsoReadRings("test")
        rig.command { executeCustomCommand(command) }
        return command
    }

    @Test
    fun `reading the rings imports the newest alarm rows as therapy events and reads the system rows`() {
        rig.ready()
        readHistory()

        val command = readRings()

        val outcome = command.outcome!!
        assertThat(outcome.success).isTrue()
        assertThat(outcome.alarmRows).isEqualTo(20)
        assertThat(outcome.importedAlarms).isEqualTo(20)
        assertThat(outcome.systemRows).isEqualTo(20)
        assertThat(rig.aaps.events).hasSize(20)
        assertThat(rig.aaps.events.map { it.type }.toSet()).containsExactly(TE.Type.BATTERY_EMPTY, TE.Type.RESERVOIR_EMPTY)
        assertThat(rig.aaps.events.map { it.pumpId }).doesNotContain(null)
    }

    @Test
    fun `reading the rings again imports no duplicate alarm event`() {
        rig.ready()
        readHistory()
        readRings()
        val before = rig.aaps.events.size

        val again = readRings()

        assertThat(again.outcome!!.success).isTrue()
        assertThat(again.outcome!!.alarmRows).isEqualTo(20)
        assertThat(again.outcome!!.importedAlarms).isEqualTo(0)
        assertThat(rig.aaps.events).hasSize(before)
    }

    @Test
    fun `an occlusion alarm row becomes an occlusion therapy event with its value`() {
        rig.ready()
        readHistory()
        rig.radio.rewrite = { characteristic, _, body ->
            if (characteristic == ALARM_VALUE) {
                val row = (YpsoHistory.decodeRow(body) as? YpsoDecoding.Ok)?.value
                if (row?.type == 101) HistoryPhone.encode(row.copy(type = 105, value1 = 12)) else null
            } else null
        }

        val command = readRings()

        assertThat(command.outcome!!.success).isTrue()
        val occlusion = rig.aaps.events.filter { it.type == TE.Type.OCCLUSION }
        assertThat(occlusion).isNotEmpty()
        assertThat(occlusion.map { it.note }.toSet()).containsExactly("Occlusion (12)")
    }

    @Test
    fun `known system ring rows become therapy events and are not imported twice`() {
        rig.ready()
        readHistory()
        rig.radio.rewrite = { characteristic, _, body ->
            val row = if (characteristic == SYSTEM_HISTORY_VALUE) (YpsoHistory.decodeRow(body) as? YpsoDecoding.Ok)?.value else null
            if (row == null) null else when (row.ringIndex) {
                0 -> HistoryPhone.encode(row.copy(type = 24, value1 = 0, value2 = 0, value3 = 0))
                1 -> HistoryPhone.encode(row.copy(type = 25, value1 = 100, value2 = 2))
                2 -> HistoryPhone.encode(row.copy(type = 12, value1 = 20, value2 = 12, value3 = 26))
                3 -> HistoryPhone.encode(row.copy(type = 13, value1 = 10, value2 = 15, value3 = 30))
                4 -> HistoryPhone.encode(row.copy(type = 150, value1 = 10, value2 = 0, value3 = 0))
                5 -> HistoryPhone.encode(row.copy(type = 105, value1 = 7, value2 = 0, value3 = 0))
                else -> null
            }
        }

        val first = readRings()
        assertThat(first.outcome!!.success).isTrue()
        assertThat(first.outcome!!.systemRows).isEqualTo(20)
        assertThat(first.outcome!!.importedSystem).isEqualTo(6)
        assertThat(rig.aaps.events.filter { it.type == TE.Type.NOTE }.map { it.note })
            .containsAtLeast("Pump battery removed", "Pump date set to 2026-12-20", "Pump time set to 10:15:30")
        assertThat(rig.aaps.events.count { it.type == TE.Type.NOTE }).isEqualTo(4)
        assertThat(rig.aaps.events.map { it.type }).contains(TE.Type.PUMP_STARTED)
        assertThat(rig.aaps.events.map { it.type }).contains(TE.Type.OCCLUSION)
        val afterFirst = rig.aaps.events.size

        val again = readRings()
        assertThat(again.outcome!!.success).isTrue()
        assertThat(again.outcome!!.importedSystem).isEqualTo(0)
        assertThat(rig.aaps.events).hasSize(afterFirst)
    }

    @Test
    fun `reading the rings without a pump reports no pump`() {
        val command = YpsoReadRings("test")
        runBlocking { rig.plugin.executeCustomCommand(command) }

        assertThat(command.outcome!!.success).isFalse()
        assertThat(command.outcome!!.notRead).contains("no pump")
    }

    private companion object {

        const val FILE = "ypso_pump_rings_plugin_test.db"
    }
}
