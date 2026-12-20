package app.aaps.pump.ypsopump.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Expected bytes are laid out by hand, not by this code; checksums come from a separate Python implementation. */
class YpsoCommandsTest {

    @Test
    fun `standard bolus encodes total, zero duration, zero combination, type 1 and checksum`() {
        assertThat(YpsoCommands.standardBolus(100).ok().toHex()).isEqualTo("64000000000000000000000001b7e6")
        assertThat(YpsoCommands.standardBolus(10).ok().toHex()).isEqualTo("0a000000000000000000000001ef6e")
        assertThat(YpsoCommands.standardBolus(1000).ok().toHex()).isEqualTo("e8030000000000000000000001af42")
        assertThat(YpsoCommands.standardBolus(3000).ok().toHex()).isEqualTo("b80b000000000000000000000195f5")
    }

    @Test
    fun `standard bolus refuses amounts never delivered or off the step`() {
        listOf(0, 5, 3010, 3001, -10, 105, 11).forEach {
            assertThat(YpsoCommands.standardBolus(it)).isInstanceOf(YpsoEncoding.Refused::class.java)
        }
    }

    @Test
    fun `extended bolus encodes total, duration, zero combination, type 2 and checksum`() {
        assertThat(YpsoCommands.extendedBolus(50, 15).ok().toHex()).isEqualTo("320000000f00000000000000022b9a")
        assertThat(YpsoCommands.extendedBolus(300, 720).ok().toHex()).isEqualTo("2c010000d00200000000000002bc23")
        assertThat(YpsoCommands.extendedBolus(3000, 720).ok().toHex()).isEqualTo("b80b0000d002000000000000027424")
    }

    @Test
    fun `extended bolus refuses amounts and durations outside what the pump took`() {
        listOf(50 to 0, 50 to 14, 50 to 20, 50 to 735, 0 to 15, 55 to 15, 3010 to 15).forEach { (amount, minutes) ->
            assertThat(YpsoCommands.extendedBolus(amount, minutes)).isInstanceOf(YpsoEncoding.Refused::class.java)
        }
    }

    @Test
    fun `cancel names the block in byte 12`() {
        assertThat(YpsoCommands.cancelBolus(BolusBlock.FAST).toHex()).isEqualTo("000000000000000000000000017f3f")
        assertThat(YpsoCommands.cancelBolus(BolusBlock.SLOW).toHex()).isEqualTo("00000000000000000000000002a619")
    }

    @Test
    fun `temporary basal encodes percent, minutes and their complements without checksum`() {
        assertThat(YpsoCommands.startTempBasal(130, 144).ok().toHex()).isEqualTo("820000007dffffff900000006fffffff")
        assertThat(YpsoCommands.startTempBasal(0, 15).ok().toHex()).isEqualTo("00000000ffffffff0f000000f0ffffff")
        assertThat(YpsoCommands.startTempBasal(500, 1440).ok().toHex()).isEqualTo("f40100000bfeffffa00500005ffaffff")
        assertThat(YpsoCommands.stopTempBasal().toHex()).isEqualTo("640000009bffffff00000000ffffffff")
    }

    @Test
    fun `temporary basal refuses what the pump rejects or what is not a start`() {
        listOf(501 to 30, 510 to 30, -1 to 30, 100 to 30, 150 to 14, 150 to 0, 150 to 1441, 150 to 1455).forEach { (percent, minutes) ->
            assertThat(YpsoCommands.startTempBasal(percent, minutes)).isInstanceOf(YpsoEncoding.Refused::class.java)
        }
    }

    @Test
    fun `selectors encode a safe variable for read settings and all three history rings`() {
        assertThat(YpsoCommands.selectSetting(1).ok().toHex()).isEqualTo("01000000feffffff")
        assertThat(YpsoCommands.selectSetting(14).ok().toHex()).isEqualTo("0e000000f1ffffff")
        assertThat(YpsoCommands.selectSetting(61).ok()).isNotEmpty()
        listOf(0, 2, 13, 62).forEach { assertThat(YpsoCommands.selectSetting(it)).isInstanceOf(YpsoEncoding.Refused::class.java) }
        assertThat(YpsoCommands.selectEvent(0).ok().toHex()).isEqualTo("00000000ffffffff")
        assertThat(YpsoCommands.selectEvent(2999).ok().toHex()).isEqualTo("b70b000048f4ffff")
        listOf(-1, 3000).forEach { assertThat(YpsoCommands.selectEvent(it)).isInstanceOf(YpsoEncoding.Refused::class.java) }
        assertThat(YpsoCommands.selectAlarm(0).ok().toHex()).isEqualTo("00000000ffffffff")
        assertThat(YpsoCommands.selectAlarm(199).ok().toHex()).isEqualTo("c700000038ffffff")
        listOf(-1, 200).forEach { assertThat(YpsoCommands.selectAlarm(it)).isInstanceOf(YpsoEncoding.Refused::class.java) }
        assertThat(YpsoCommands.selectSystemHistory(0).ok().toHex()).isEqualTo("00000000ffffffff")
        assertThat(YpsoCommands.selectSystemHistory(599).ok().toHex()).isEqualTo("57020000a8fdffff")
        listOf(-1, 600).forEach { assertThat(YpsoCommands.selectSystemHistory(it)).isInstanceOf(YpsoEncoding.Refused::class.java) }
    }

    @Test
    fun `hourly rate ids follow programs A and B`() {
        assertThat(YpsoSettings.hourlyRateId(BasalProgram.A, 0).ok()).isEqualTo(14)
        assertThat(YpsoSettings.hourlyRateId(BasalProgram.A, 23).ok()).isEqualTo(37)
        assertThat(YpsoSettings.hourlyRateId(BasalProgram.B, 0).ok()).isEqualTo(38)
        assertThat(YpsoSettings.hourlyRateId(BasalProgram.B, 23).ok()).isEqualTo(61)
        assertThat(YpsoSettings.hourlyRateId(BasalProgram.B, 24)).isInstanceOf(YpsoEncoding.Refused::class.java)
    }

    @Test
    fun `setting values decode active program and rates`() {
        assertThat(YpsoSettings.decodeActiveProgram(hex("03000000fcffffff")).ok()).isEqualTo(BasalProgram.A)
        assertThat(YpsoSettings.decodeActiveProgram(hex("0a000000f5ffffff")).ok()).isEqualTo(BasalProgram.B)
        assertThat(YpsoSettings.decodeActiveProgram(hex("01000000feffffff"))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(YpsoSettings.decodeHourlyRate(hex("2d000000d2ffffff")).ok()).isEqualTo(45)
    }
}
