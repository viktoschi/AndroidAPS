package app.aaps.pump.ypsopump.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class YpsoDecoderBoundsTest {

    private fun u32(value: Long) = u32le(value).toHex()
    private fun status(mode: String = "0a", reservoir: Long = 4102, basal: Long = 60, percent: Long = 100, remaining: Long = 0) =
        YpsoStatus.decodeSystemStatus(YpsoChecksum.append(hex(mode + u32(reservoir) + "02" + u32(basal) + u32(percent) + u32(remaining))))

    private fun bolus(
        fastInjected: Long = 0, fastTotal: Long = 0, slowInjected: Long = 0, slowTotal: Long = 0,
        immediateInjected: Long = 0, immediateTotal: Long = 0, elapsed: Long = 0, programmed: Long = 0
    ) = YpsoStatus.decodeBolusStatus(
        YpsoChecksum.append(
            hex(
                "01" + u32(1) + u32(fastInjected) + u32(fastTotal) + "01" + u32(2) + u32(slowInjected) + u32(slowTotal) +
                    u32(immediateInjected) + u32(immediateTotal) + u32(elapsed) + u32(programmed)
            )
        )
    )

    private fun row(type: Int, v1: Int = 0, v2: Int = 0, v3: Int = 0) = YpsoHistory.classify(HistoryRow(0, type, v1, v2, v3, 1, 0))

    @Test
    fun `system status reservoir at most 20000`() {
        assertThat(status(reservoir = 20000)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(status(reservoir = 20001)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(status(reservoir = 0xFFFFFFFEL)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `system status basal at most 4000 and zero in Stop`() {
        assertThat(status(basal = 4000)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(status(basal = 4001)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(status(mode = "03", basal = 0)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(status(mode = "03", basal = 1)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `system status temporary basal within its range`() {
        assertThat(status(percent = 500, remaining = 1440)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(status(percent = 501)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(status(remaining = 1441)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `bolus status totals at most 3000 and injected at most total`() {
        assertThat(bolus(fastInjected = 3000, fastTotal = 3000)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(bolus(fastTotal = 3001)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(bolus(slowTotal = 3001)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(bolus(immediateTotal = 3001)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(bolus(fastInjected = 101, fastTotal = 100)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(bolus(slowInjected = 101, slowTotal = 100)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(bolus(immediateInjected = 101, immediateTotal = 100)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `bolus status minutes programmed at most 1440 and elapsed at most programmed`() {
        assertThat(bolus(elapsed = 1440, programmed = 1440)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(bolus(programmed = 1441)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(bolus(elapsed = 16, programmed = 15)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `hourly rate at most 4000`() {
        assertThat(YpsoSettings.decodeHourlyRate(YpsoSafeVariable.encode(4000).ok()).ok()).isEqualTo(4000)
        assertThat(YpsoSettings.decodeHourlyRate(YpsoSafeVariable.encode(4001).ok())).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(YpsoSettings.decodeHourlyRate(YpsoSafeVariable.encode(0xFFFFFFFEL).ok())).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `pump date year from 2000 to 2099`() {
        assertThat(YpsoClock.decodeDate(hex("d0070101")).ok().year).isEqualTo(2000)
        assertThat(YpsoClock.decodeDate(hex("33080c1f")).ok().year).isEqualTo(2099)
        assertThat(YpsoClock.decodeDate(hex("cf070c1f"))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(YpsoClock.decodeDate(hex("34080101"))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(YpsoClock.decodeDate(hex("00000101"))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `history delivered amounts at most 3000`() {
        assertThat(row(2, 3000)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(row(2, 3001)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(2, 65535)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(3, 3001, 15)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(18, 3000, 3000, 15)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(row(18, 3001, 0, 15)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(18, 100, 101, 15)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `history percent at most 500 and minutes at most 1440`() {
        assertThat(row(9, 500, 1440)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(row(9, 501, 15)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(9, 150, 1441)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(10, 501, 1)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(10, 150, 1441)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(3, 50, 1440)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(row(3, 50, 1441)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
        assertThat(row(18, 100, 40, 1441)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `history date set within 2000 to 2099 is the only calendar it holds`() {
        assertThat(row(12, 31, 12, 99)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(row(12, 1, 1, 100)).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }
}
