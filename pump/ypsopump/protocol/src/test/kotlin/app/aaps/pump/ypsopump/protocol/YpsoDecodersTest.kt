package app.aaps.pump.ypsopump.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class YpsoDecodersTest {

    private val runningStatus = hex("0a06100000023c00000064000000000000004fa9")

    private fun withChecksum(data: String) = YpsoChecksum.append(hex(data))

    @Test
    fun `system status rejects wrong length and checksum`() {
        assertThat(YpsoStatus.decodeSystemStatus(runningStatus.copyOf(19))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoStatus.decodeSystemStatus(runningStatus + 0)).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoStatus.decodeSystemStatus(runningStatus.copyOf().also { it[1] = 7 })).isInstanceOf(YpsoDecoding.Malformed::class.java)
    }

    @Test
    fun `system status does not guess unseen modes, battery or temporary basal values`() {
        listOf(
            "0006100000023c0000006400000000000000",
            "0706100000023c0000006400000000000000",
            "0a06100000063c0000006400000000000000",
            "0a06100000023c000000f501000000000000",
            "0a06100000023c0000006400000000a10500"
        ).forEach { assertThat(YpsoStatus.decodeSystemStatus(withChecksum(it))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java) }
    }

    @Test
    fun `bolus status reads finished and suspended blocks and rejects states it does not know`() {
        val idle = "00" + "00".repeat(12) + "00" + "00".repeat(28)
        assertThat(YpsoStatus.decodeBolusStatus(withChecksum(idle)).ok().fast.state).isEqualTo(BolusState.IDLE)
        assertThat(YpsoStatus.decodeBolusStatus(withChecksum("03" + idle.drop(2)))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(YpsoStatus.decodeBolusStatus(withChecksum("04" + idle.drop(2))).ok().fast.state).isEqualTo(BolusState.FINISHED)
        assertThat(YpsoStatus.decodeBolusStatus(withChecksum("05" + idle.drop(2)))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        val slowSuspended = idle.take(26) + "02" + idle.drop(28)
        val slowFinished = idle.take(26) + "04" + idle.drop(28)
        assertThat(YpsoStatus.decodeBolusStatus(withChecksum(slowSuspended)).ok().slow.state).isEqualTo(BolusState.SUSPENDED)
        assertThat(YpsoStatus.decodeBolusStatus(withChecksum(slowFinished)).ok().slow.state).isEqualTo(BolusState.FINISHED)
        assertThat(YpsoStatus.decodeBolusStatus(withChecksum(idle.take(26) + "05" + idle.drop(28)))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(YpsoStatus.decodeBolusStatus(withChecksum(idle).copyOf(43))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(BolusState.entries.filter { it.active }).containsExactly(BolusState.DELIVERING, BolusState.SUSPENDED, BolusState.IMMEDIATE_PART_FINISHED)
    }

    @Test
    fun `notification status 3 is not understood and a bad checksum is malformed`() {
        assertThat(YpsoStatus.decodeBolusNotification(withChecksum("000000000003ecbb00005e")))
            .isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(YpsoStatus.decodeBolusNotification(withChecksum("030000000000ecbb00005e")))
            .isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(YpsoStatus.decodeBolusNotification(hex("000000000003ecbb00005e543c"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoStatus.decodeBolusNotification(hex("000000000004ecbb"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
    }

    @Test
    fun `history rows decode every field little endian`() {
        // Synthetic row, packed with Python struct.
        assertThat(YpsoHistory.decodeRow(hex("785634129abc00efbe3412efcdab8988774ead")).ok())
            .isEqualTo(HistoryRow(0x12345678, 0x9a, 0x00bc, 0xbeef, 0x1234, 0x89abcdefL, 0x7788))
        assertThat(YpsoHistory.decodeRow(hex("785634129abc00efbe3412efcdab8988774eae"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoHistory.decodeRow(hex("785634129abc00efbe3412efcdab8988774e"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
    }

    @Test
    fun `transformed pump rows classify`() {
        // Real rows from firmware V05.00.52, with time and sequence replaced and the checksum recomputed.
        mapOf(
            "7856341202960000000000650000000000ac4d" to HistoryEvent.StandardBolusDone(150),
            "78563412032c010f0000006600000000001989" to HistoryEvent.ExtendedBolusDone(300, 15),
            "78563412046400002eef2c670000000000dbc6" to HistoryEvent.PrimingFinished,
            "785634120996000f000000680000000000d6e4" to HistoryEvent.TempBasalStarted(150, 15),
            "785634120ac8001e000000690000000000808d" to HistoryEvent.TempBasalEnded(200, 30),
            "785634120e0a00000000006a0000000000ce63" to HistoryEvent.PumpRunning,
            "785634120e030000000000efcdab89000094fe" to HistoryEvent.PumpStopped,
            "785634121091ff0000c9006b0000000000f3e8" to HistoryEvent.RewindFinished
        ).forEach { (row, event) -> assertThat(YpsoHistory.classify(YpsoHistory.decodeRow(hex(row)).ok()).ok()).isEqualTo(event) }
    }

    @Test
    fun `history types and values graded seen classify, others are not understood`() {
        fun row(type: Int, v1: Int = 0, v2: Int = 0, v3: Int = 0) = HistoryRow(0, type, v1, v2, v3, 1, 0)
        assertThat(YpsoHistory.classify(row(18, 40, 40, 2)).ok()).isEqualTo(HistoryEvent.CombinationBolusDone(40, 40, 2))
        assertThat(YpsoHistory.classify(row(19)).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.STANDARD))
        assertThat(YpsoHistory.classify(row(1)).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.EXTENDED))
        assertThat(YpsoHistory.classify(row(17)).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.COMBINATION))
        assertThat(YpsoHistory.classify(row(100)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.BATTERY_REMOVED))
        assertThat(YpsoHistory.classify(row(101, 65535)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.BATTERY_EMPTY, 65535))
        assertThat(YpsoHistory.classify(row(102, 1, 2, 3)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.REUSABLE_ERROR, 1, 2, 3))
        assertThat(YpsoHistory.classify(row(103)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.NO_CARTRIDGE))
        assertThat(YpsoHistory.classify(row(104)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.CARTRIDGE_EMPTY))
        assertThat(YpsoHistory.classify(row(105, 7)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.OCCLUSION, 7))
        assertThat(YpsoHistory.classify(row(106)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.AUTO_STOP))
        assertThat(YpsoHistory.classify(row(107, 5)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.LIPO_DISCHARGED, 5))
        assertThat(YpsoHistory.classify(row(108, 9)).ok()).isEqualTo(HistoryEvent.Alarm(HistoryAlarm.BATTERY_REJECTED, 9))
        assertThat(YpsoHistory.classify(row(23, 0x1234, 0x5678)).ok()).isEqualTo(HistoryEvent.DailyTotalInsulin(0x56781234L))
        assertThat(YpsoHistory.classify(row(24)).ok()).isEqualTo(HistoryEvent.BatteryRemoved)
        assertThat(YpsoHistory.classify(row(25, 100, 2)).ok()).isEqualTo(HistoryEvent.CannulaPrimingFinished(100, 2))
        assertThat(YpsoHistory.classify(row(150, 10)).ok()).isEqualTo(HistoryEvent.DeliveryStatusChanged(true))
        assertThat(YpsoHistory.classify(row(150, 3)).ok()).isEqualTo(HistoryEvent.DeliveryStatusChanged(false))
        assertThat(YpsoHistory.classify(row(6, 3)).ok()).isEqualTo(HistoryEvent.ProgramChanged(BasalProgram.A))
        assertThat(YpsoHistory.classify(row(6, 10)).ok()).isEqualTo(HistoryEvent.ProgramChanged(BasalProgram.B))
        listOf(
            row(6, 4), row(6, 3, 1), row(6, 10, 0, 1), row(29), row(32), row(8), row(14, 7), row(99), row(109),
            row(150, 7), row(25, 3001)
        ).forEach {
            assertThat(YpsoHistory.classify(it)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        }
        assertThat(YpsoHistory.classify(row(12, 30, 2, 26))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoHistory.classify(row(13, 24, 0, 0))).isInstanceOf(YpsoDecoding.Malformed::class.java)
    }

    @Test
    fun `counts and indexes are safe variables`() {
        assertThat(YpsoHistory.decodeCount(hex("b80b000047f4ffff")).ok()).isEqualTo(3000)
        assertThat(YpsoHistory.decodeIndex(hex("03000000fcffffff")).ok()).isEqualTo(3)
        assertThat(YpsoHistory.decodeCount(hex("41010000"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
    }
}
