package app.aaps.pump.ypsopump

import app.aaps.core.data.model.TE
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.HistoryPhone
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ALARM_VALUE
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
