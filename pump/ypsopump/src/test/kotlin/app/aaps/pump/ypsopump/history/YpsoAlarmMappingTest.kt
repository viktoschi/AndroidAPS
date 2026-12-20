package app.aaps.pump.ypsopump.history

import app.aaps.core.data.model.TE
import app.aaps.pump.ypsopump.protocol.HistoryAlarm
import app.aaps.pump.ypsopump.protocol.HistoryEvent
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class YpsoAlarmMappingTest {

    @Test
    fun `every pump alarm maps to the therapy event type AAPS knows`() {
        assertThat(teType(HistoryAlarm.BATTERY_REMOVED)).isEqualTo(TE.Type.NOTE)
        assertThat(teType(HistoryAlarm.BATTERY_EMPTY)).isEqualTo(TE.Type.BATTERY_EMPTY)
        assertThat(teType(HistoryAlarm.REUSABLE_ERROR)).isEqualTo(TE.Type.NOTE)
        assertThat(teType(HistoryAlarm.NO_CARTRIDGE)).isEqualTo(TE.Type.RESERVOIR_EMPTY)
        assertThat(teType(HistoryAlarm.CARTRIDGE_EMPTY)).isEqualTo(TE.Type.RESERVOIR_EMPTY)
        assertThat(teType(HistoryAlarm.OCCLUSION)).isEqualTo(TE.Type.OCCLUSION)
        assertThat(teType(HistoryAlarm.AUTO_STOP)).isEqualTo(TE.Type.PUMP_STOPPED)
        assertThat(teType(HistoryAlarm.LIPO_DISCHARGED)).isEqualTo(TE.Type.BATTERY_EMPTY)
        assertThat(teType(HistoryAlarm.BATTERY_REJECTED)).isEqualTo(TE.Type.NOTE)
    }

    @Test
    fun `alarm notes name the alarm and carry the parameters it uses`() {
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.BATTERY_REMOVED))).isEqualTo("Pump battery removed")
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.BATTERY_EMPTY, 65535))).isEqualTo("Pump battery empty (65535)")
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.REUSABLE_ERROR, 1, 2, 3))).isEqualTo("Pump error (1 2 3)")
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.NO_CARTRIDGE))).isNull()
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.CARTRIDGE_EMPTY))).isNull()
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.OCCLUSION, 12))).isEqualTo("Occlusion (12)")
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.AUTO_STOP))).isNull()
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.LIPO_DISCHARGED, 5))).isEqualTo("Pump internal battery discharged (5)")
        assertThat(alarmNote(HistoryEvent.Alarm(HistoryAlarm.BATTERY_REJECTED, 9))).isEqualTo("Pump battery rejected (9)")
    }
}
