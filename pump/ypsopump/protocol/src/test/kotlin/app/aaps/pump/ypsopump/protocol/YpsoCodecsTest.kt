package app.aaps.pump.ypsopump.protocol

import com.google.common.truth.Truth.assertThat
import java.time.LocalDate
import java.time.LocalTime
import org.junit.jupiter.api.Test

/** Expected bytes are laid out by hand, not by this code; checksums come from a separate Python implementation. */
class YpsoCodecsTest {

    @Test
    fun `checksum matches independent values and real bodies`() {
        assertThat(YpsoChecksum.of(hex("030310000002000000006400000000000000")).toHex()).isEqualTo("a4ec")
        assertThat(YpsoChecksum.of(hex("000000000001ecbb00005d")).toHex()).isEqualTo("45f1")
        assertThat(YpsoChecksum.of(hex("0000000000")).toHex()).isEqualTo("59bb")
        assertThat(YpsoChecksum.strip(hex("030310000002000000006400000000000000a4ed"), 20))
            .isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoChecksum.strip(hex("030310000002000000006400000000000000a4ec"), 21))
            .isInstanceOf(YpsoDecoding.Malformed::class.java)
    }

    @Test
    fun `safe variable round trip and rejection`() {
        assertThat(YpsoSafeVariable.encode(14).ok().toHex()).isEqualTo("0e000000f1ffffff")
        assertThat(YpsoSafeVariable.encode(0xFFFFFFFFL).ok().toHex()).isEqualTo("ffffffff00000000")
        assertThat(YpsoSafeVariable.decode(hex("b70b000048f4ffff")).ok()).isEqualTo(2999)
        assertThat(YpsoSafeVariable.decode(hex("b70b000048f4fffe"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoSafeVariable.decode(hex("b70b000048f4ff"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoSafeVariable.encode(-1)).isInstanceOf(YpsoEncoding.Refused::class.java)
        assertThat(YpsoSafeVariable.encode(0x1_0000_0000L)).isInstanceOf(YpsoEncoding.Refused::class.java)
    }

    @Test
    fun `framing splits into numbered frames and reassembles`() {
        val message = ByteArray(72) { it.toByte() }
        val frames = YpsoFraming.split(message).ok()
        assertThat(frames.map { it[0].toInt() and 0xFF }).containsExactly(0x14, 0x24, 0x34, 0x44).inOrder()
        assertThat(frames.map { it.size }).containsExactly(20, 20, 20, 16).inOrder()
        assertThat(YpsoFraming.reassemble(frames).ok()).isEqualTo(message)
        assertThat(YpsoFraming.split(ByteArray(285)).ok()).hasSize(15)
        assertThat(YpsoFraming.split(ByteArray(286))).isInstanceOf(YpsoEncoding.Refused::class.java)
        assertThat(YpsoFraming.split(ByteArray(0))).isInstanceOf(YpsoEncoding.Refused::class.java)
    }

    @Test
    fun `frames 2 to n of a read come from the extended read characteristic`() {
        assertThat(YpsoFraming.readSource(YpsoCharacteristic.SYSTEM_STATUS, 1)).isEqualTo(YpsoCharacteristic.SYSTEM_STATUS)
        assertThat(YpsoFraming.readSource(YpsoCharacteristic.SYSTEM_STATUS, 2)).isEqualTo(YpsoCharacteristic.EXTENDED_READ)
        assertThat(YpsoCharacteristic.EXTENDED_READ.uuid).isEqualTo("669a0c20-0008-969e-e211-fcff000000ff")
    }

    @Test
    fun `alarm and system history value characteristics carry the reported UUIDs`() {
        assertThat(YpsoCharacteristic.ALARM_VALUE.uuid).isEqualTo("669a0c20-0008-969e-e211-fcbeca3b7bc5")
        assertThat(YpsoCharacteristic.SYSTEM_HISTORY_VALUE.uuid).isEqualTo("ae3022af-2ec8-bf88-e64c-da68c9a3891a")
        assertThat(YpsoCharacteristic.ALARM_VALUE.framed).isTrue()
        assertThat(YpsoCharacteristic.SYSTEM_HISTORY_VALUE.framed).isTrue()
    }

    @Test
    fun `reassembly rejects missing, reordered, short and zero total frames`() {
        val frames = YpsoFraming.split(ByteArray(72) { it.toByte() }).ok()
        assertThat(YpsoFraming.reassemble(frames.dropLast(1))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoFraming.reassemble(frames.reversed())).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoFraming.reassemble(listOf(frames[0].copyOf(19)) + frames.drop(1))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoFraming.reassemble(listOf(frames[0], frames[0]) + frames.drop(2))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoFraming.reassemble(listOf(hex("2401")) + frames.drop(1))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoFraming.reassemble(listOf(hex("1001")))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `access password is MD5 of the address octets and the protocol salt`() {
        // Made-up address; expected value from Python's hashlib.md5 over the six octets and the salt.
        assertThat(YpsoAccessPassword.forAddress("02:00:00:00:00:01").ok().toHex()).isEqualTo("34658283fa6b9a51def7cd274e1507a3")
        assertThat(YpsoAccessPassword.forAddress("02:00:00:00:00")).isInstanceOf(YpsoEncoding.Refused::class.java)
        assertThat(YpsoAccessPassword.forAddress("ec:2a:f0:01:02:0a").ok()).isEqualTo(YpsoAccessPassword.forAddress("EC:2A:F0:01:02:0A").ok())
        listOf("02-00-00-00-00-01", "02:00:00:00:00:01:", " 02:00:00:00:00:01", "02:00:00:00:00:0g", "2:00:00:00:00:01", "")
            .forEach { assertThat(YpsoAccessPassword.forAddress(it)).isInstanceOf(YpsoEncoding.Refused::class.java) }
        assertThat(YpsoAccessPassword.forAddress("020000000001")).isInstanceOf(YpsoEncoding.Refused::class.java)
    }

    @Test
    fun `only statuses graded seen are named`() {
        assertThat(YpsoWriteStatus.of(139)).isEqualTo(YpsoWriteStatus.COUNTER_BELOW_FLOOR)
        assertThat(YpsoReadStatus.of(140)).isEqualTo(YpsoReadStatus.KEY_NOT_ACCEPTED)
        listOf(0, 8, 131, 133, 136, 138, 140, 141, 176, -1).forEach { assertThat(YpsoWriteStatus.of(it)).isNull() }
        listOf(0, 8, 130, 133, 139, -1).forEach { assertThat(YpsoReadStatus.of(it)).isNull() }
    }

    @Test
    fun `pump date and time encode to the bytes seen on a pump`() {
        assertThat(YpsoClock.encodeDate(LocalDate.of(2026, 9, 16)).ok().toHex()).isEqualTo("ea070910")
        assertThat(YpsoClock.encodeTime(LocalTime.of(23, 53, 28)).ok().toHex()).isEqualTo("17351c")
    }

    @Test
    fun `pump date refuses a year outside the pump years`() {
        listOf(1999, 2100).forEach {
            assertThat(YpsoClock.encodeDate(LocalDate.of(it, 1, 1))).isInstanceOf(YpsoEncoding.Refused::class.java)
        }
    }

    @Test
    fun `dates, times and versions reject what is impossible`() {
        assertThat(YpsoClock.decodeDate(hex("ea07021e"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoClock.decodeDate(hex("ea0709"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoClock.decodeTime(hex("180000"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoClock.decodeTime(hex("17351c00"))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoVersions.decodeFirmware("V05.00.52".toByteArray())).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoVersions.decodeFirmware("V5.0.52\u0000\u0000\u0000".toByteArray())).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoVersions.decodeServiceVersion("1.x".toByteArray())).isInstanceOf(YpsoDecoding.Malformed::class.java)
        listOf("99999999999.1", "1.99999999999", "V99999999999.00.52").forEach {
            assertThat(YpsoVersions.decodeServiceVersion(it.toByteArray())).isInstanceOf(YpsoDecoding.Failure::class.java)
        }
        assertThat(YpsoVersions.decodeFirmware("V05.02.03\u0000".toByteArray()).ok()).isGreaterThan(FirmwareVersion(5, 0, 52))
    }
}
