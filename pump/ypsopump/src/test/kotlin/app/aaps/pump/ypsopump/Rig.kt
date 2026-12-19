package app.aaps.pump.ypsopump

import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator
import app.aaps.pump.ypsopump.link.KeyCheck
import app.aaps.pump.ypsopump.link.LinkOpen
import app.aaps.pump.ypsopump.link.YpsoLink
import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import app.aaps.pump.ypsopump.protocol.ble.writeAccessPassword
import app.aaps.pump.ypsopump.protocol.ble.writeMessage
import app.aaps.pump.ypsopump.session.KeyVault
import app.aaps.pump.ypsopump.session.SessionStore
import app.aaps.pump.ypsopump.session.StoredSession
import app.aaps.pump.ypsopump.session.YpsoSession
import app.aaps.shared.tests.AAPSLoggerTest
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.TestScope
import java.time.ZoneOffset
import kotlin.random.Random

/** Storage that survives a [Rig.restart], as a file does a process. */
class MemorySessionStore : SessionStore {

    var session: StoredSession? = null
    var commits = 0
    var failing = false

    override fun load(): StoredSession? = session

    override fun commit(session: StoredSession?): Boolean {
        if (failing) return false
        this.session = session
        commits++
        return true
    }
}

/** Seals by reversing and marking, so a sealed key never equals the key. [lost] stands for a Keystore that lost its key. */
class TestVault : KeyVault {

    var lost = false

    override fun seal(key: ByteArray): ByteArray = byteArrayOf(MARK) + key.reversedArray()

    override fun open(sealed: ByteArray): ByteArray? =
        if (lost || sealed.firstOrNull() != MARK) null else sealed.copyOfRange(1, sealed.size).reversedArray()

    private companion object {

        const val MARK: Byte = 0x5A
    }
}

/** A JVM phone with the driver's session and link, and an emulated pump with real encryption. */
class Rig(
    val test: TestScope,
    seed: Int = 11,
    val pump: YpsoPumpEmulator = YpsoPumpEmulator(clock = { PHONE_START + test.testScheduler.currentTime }, zone = ZoneOffset.UTC, random = Random(seed)),
    wrap: (YpsoEmulatorBleTransport) -> YpsoBleTransport = { it }
) {

    val emulator = YpsoEmulatorBleTransport(pump, scope = test.backgroundScope)
    val transport: YpsoBleTransport = wrap(emulator)
    val store = MemorySessionStore()
    val vault = TestVault()
    val logger = AAPSLoggerTest()
    var session = YpsoSession(store, vault)
    var link = YpsoLink(transport, session, logger) { test.testScheduler.currentTime }

    val address: String get() = pump.address

    /** A new process: the same storage and pump, nothing else carried over. */
    fun restart() {
        link.close()
        session = YpsoSession(store, vault)
        session.load(address)
        link = YpsoLink(transport, session, logger) { test.testScheduler.currentTime }
    }

    fun bond() = assertThat(emulator.adapter.createBond(address)).isTrue()

    suspend fun open(): LinkOpen = link.open(address)

    /** Bonds, opens and installs the pump's key: what pairing leaves behind. */
    suspend fun pair() {
        bond()
        assertThat(open()).isInstanceOf(LinkOpen.Ready::class.java)
        assertThat(link.checkKey(address, pump.key)).isInstanceOf(KeyCheck.Verified::class.java)
    }

    fun commands(): Int = emulator.state().commands

    /** Another key holder writes with [counter], as the vendor app would, on a link of its own. */
    suspend fun otherHolderSelects(counter: Long, reboot: Long): MessageWrite =
        otherHolderWrites(YpsoCharacteristic.EVENT_INDEX, SELECT_NEWEST, counter, reboot)

    suspend fun otherHolderWrites(characteristic: YpsoCharacteristic, body: ByteArray, counter: Long, reboot: Long): MessageWrite {
        link.close()
        assertThat(emulator.connect(address)).isInstanceOf(GattConnect.Ready::class.java)
        emulator.writeAccessPassword(address)
        val sealed = (YpsoEnvelope.seal(pump.key, body, CounterTail(reboot, counter)) as YpsoEncoding.Ok).value
        return emulator.writeMessage(characteristic, sealed).also { emulator.gatt.close() }
    }

    companion object {

        /** 06:00 UTC, away from a pump midnight. */
        const val PHONE_START = 1_797_314_400_000L

        val SELECT_NEWEST: ByteArray get() = (YpsoCommands.selectEvent(0) as YpsoEncoding.Ok).value
    }
}
