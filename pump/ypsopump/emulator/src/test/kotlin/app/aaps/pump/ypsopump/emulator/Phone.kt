package app.aaps.pump.ypsopump.emulator

import app.aaps.pump.ypsopump.protocol.BolusStatus
import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.MessageRead
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.readMessage
import app.aaps.pump.ypsopump.protocol.ble.writeAccessPassword
import app.aaps.pump.ypsopump.protocol.ble.writeMessage
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.random.Random

internal fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun <T> YpsoDecoding<T>.ok(): T {
    assertWithMessage("decoding $this").that(this).isInstanceOf(YpsoDecoding.Ok::class.java)
    return (this as YpsoDecoding.Ok).value
}

internal fun <T> YpsoEncoding<T>.ok(): T {
    assertWithMessage("encoding $this").that(this).isInstanceOf(YpsoEncoding.Ok::class.java)
    return (this as YpsoEncoding.Ok).value
}

/** The key the captured envelopes were re-encrypted under: bytes 00..1f. */
internal val PUBLIC_TEST_KEY = ByteArray(32) { it.toByte() }

internal fun openCapture(vararg frames: String): ByteArray =
    YpsoEnvelope.open(PUBLIC_TEST_KEY, YpsoFraming.reassemble(frames.map(::hex)).ok()).ok().body

/** 06:00 UTC: no pump midnight falls into a test that does not ask for one. */
internal const val PHONE_START = 1_797_314_400_000L

/** The status a write's final frame got: 0 for accepted. Null when no callback came. */
internal val MessageWrite.code: Int?
    get() = when (this) {
        MessageWrite.Accepted              -> 0
        is MessageWrite.FinalFrameStatus   -> status.code
        is MessageWrite.UnknownOutcome     -> status
        is MessageWrite.Unsendable         -> error("unsendable: $reason")
    }

/**
 * A phone that speaks to the emulated pump the way a driver does: through [YpsoEmulatorBleTransport] with the protocol
 * module's message helpers, codecs and encryption.
 */
internal class Phone(private val test: TestScope, seed: Int = 7, restored: ByteArray? = null) {

    val pump = restored?.let { YpsoPumpEmulator.restore(it, clock = { now() }, zone = ZoneOffset.UTC) }
        ?: YpsoPumpEmulator(clock = { now() }, zone = ZoneOffset.UTC, random = Random(seed))
    val transport = YpsoEmulatorBleTransport(pump, scope = test.backgroundScope)
    var key: ByteArray = pump.key
    var reboot: Long = pump.inspect { rebootCounter }

    /** Starts above the pump's last accepted counter, as a driver that knows it would. */
    var counter: Long = pump.inspect { writeCounter } + 1

    var lastTail: CounterTail? = null
    val notifications = mutableListOf<ByteArray>()

    fun now(): Long = PHONE_START + test.testScheduler.currentTime

    suspend fun connect() {
        transport.adapter.createBond(pump.address)
        assertWithMessage("connect").that(transport.connect(pump.address)).isInstanceOf(GattConnect.Ready::class.java)
        assertWithMessage("password").that(transport.writeAccessPassword(pump.address).ok()).isEqualTo(GattWrite.Success)
    }

    suspend fun listen() {
        assertWithMessage("enable").that(transport.enableNotifications(YpsoCharacteristic.BOLUS_NOTIFICATION)).isEqualTo(GattWrite.Success)
        val flow = transport.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION)
        test.backgroundScope.launch { flow.collect { notifications += it } }
    }

    suspend fun read(characteristic: YpsoCharacteristic): ByteArray {
        val read = transport.readMessage(characteristic)
        assertWithMessage("read of $characteristic").that(read).isInstanceOf(MessageRead.Received::class.java)
        val opened = YpsoEnvelope.open(key, (read as MessageRead.Received).message).ok()
        lastTail = opened.tail
        return opened.body
    }

    suspend fun send(characteristic: YpsoCharacteristic, body: ByteArray, counter: Long = this.counter++, reboot: Long = this.reboot): MessageWrite =
        transport.writeMessage(characteristic, YpsoEnvelope.seal(key, body, CounterTail(reboot, counter)).ok())

    suspend fun systemStatus(): SystemStatus = YpsoStatus.decodeSystemStatus(read(YpsoCharacteristic.SYSTEM_STATUS)).ok()

    suspend fun bolusStatus(): BolusStatus = YpsoStatus.decodeBolusStatus(read(YpsoCharacteristic.BOLUS_STATUS)).ok()

    suspend fun select(index: Int) {
        assertWithMessage("select $index").that(send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(index).ok()).code).isEqualTo(0)
    }

    /** The [count] newest rows, newest first. */
    suspend fun rows(count: Int): List<HistoryRow> {
        select(0)
        return List(count) { YpsoHistory.decodeRow(read(YpsoCharacteristic.EVENT_VALUE)).ok() }
    }

    suspend fun newestRow(): HistoryRow = rows(1).single()

    fun setPumpClock(wall: LocalDateTime) = pump.configure {
        pumpAtAnchor = Duration.between(HistoryRow.PUMP_EPOCH, wall).toMillis()
        phoneAtAnchor = now()
        pumpDay = wall.toLocalDate().toEpochDay()
    }

    /** How many rows the pump has written: the ring is full, so its size no longer changes. */
    fun rowsWritten(): Long = pump.inspect { nextSequence }
}
