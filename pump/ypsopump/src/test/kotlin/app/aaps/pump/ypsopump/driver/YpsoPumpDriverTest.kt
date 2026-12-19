package app.aaps.pump.ypsopump.driver

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.pump.ypsopump.MemorySessionStore
import app.aaps.pump.ypsopump.Rig
import app.aaps.pump.ypsopump.TestVault
import app.aaps.pump.ypsopump.link.KeyCheck
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.session.FileSessionStore
import app.aaps.pump.ypsopump.session.KeyVault
import app.aaps.pump.ypsopump.session.SessionStore
import app.aaps.pump.ypsopump.session.YpsoSession
import app.aaps.shared.tests.AAPSLoggerTest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.io.TempDir
import java.io.File
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.random.Random

class RecordingAlerts : YpsoAlerts {

    val raised = mutableListOf<String>()

    override fun keyRejected() {
        raised += "key rejected"
    }

    override fun bondLost() {
        raised += "bond lost"
    }

    override fun unsupported(reason: String) {
        raised += "unsupported"
    }

    override fun notReachedOnRemoval() {
        raised += "not reached"
    }
}

/** The check the command queue would run for the key offered now. */
internal suspend fun YpsoPumpDriver.checkOfferedKey(): KeyCheck = verifyKey(offered ?: -1L)

class YpsoPumpDriverTest {

    private class Phone(
        val test: TestScope,
        val store: SessionStore = MemorySessionStore(),
        val logger: AAPSLogger = AAPSLoggerTest(),
        transport: (Rig) -> YpsoBleTransport = { it.emulator }
    ) {

        /** Runs once, at the next time the driver takes the wall clock. */
        var atClock: (() -> Unit)? = null

        val rig = Rig(test)
        val connects = mutableListOf<String>()
        private val inner = transport(rig)
        val transport: YpsoBleTransport = object : YpsoBleTransport by inner {
            override suspend fun connect(address: String): GattConnect {
                connects += address
                return inner.connect(address)
            }
        }
        val vault = TestVault()
        val alerts = RecordingAlerts()
        var driver = newDriver()

        fun newDriver() = YpsoPumpDriver(
            transport, YpsoSession(store, vault), alerts, logger, StandardTestDispatcher(test.testScheduler),
            elapsed = { test.testScheduler.currentTime }, wallClock = {
                atClock?.also { atClock = null }?.invoke()
                Rig.PHONE_START + test.testScheduler.currentTime
            }
        )

        /** Bonded, started for the pump, its key offered and verified through a link of its own. */
        suspend fun pair() {
            rig.bond()
            driver.start(rig.address)
            assertThat(driver.offerKey(rig.pump.key)).isEqualTo(KeyOffer.Pending)
            assertThat(connect()).isTrue()
            assertThat(driver.checkOfferedKey()).isInstanceOf(KeyCheck.Verified::class.java)
        }

        fun connect(): Boolean {
            driver.connect()
            test.advanceUntilIdle()
            return driver.isConnected
        }

        /** A new process with the same storage. */
        fun restart() {
            driver.stop()
            driver = newDriver()
            driver.start(rig.address)
        }
    }

    @Test
    fun `a pump with no key is not configured, and one offered key makes it so for its check`() = runTest {
        val phone = Phone(this)
        phone.rig.bond()
        phone.driver.start(phone.rig.address)
        assertThat(phone.driver.isConfigured).isFalse()

        phone.driver.offerKey(phone.rig.pump.key)
        assertThat(phone.driver.isConfigured).isTrue()
        assertThat(phone.connect()).isTrue()
        assertThat(phone.driver.checkOfferedKey()).isInstanceOf(KeyCheck.Verified::class.java)

        assertThat(phone.driver.isConfigured).isTrue()
        assertThat(phone.driver.reading.value).isNotNull()
    }

    @Test
    fun `a key the pump does not answer under is not installed`() = runTest {
        val phone = Phone(this)
        phone.rig.bond()
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(Random(4).nextBytes(32))
        phone.connect()

        assertThat(phone.driver.checkOfferedKey()).isEqualTo(KeyCheck.NotAccepted)
        assertThat(phone.driver.isConfigured).isFalse()
        assertThat((phone.store as MemorySessionStore).session).isNull()
    }

    @Test
    fun `code 140 stops every retry, raises one alert, and holds across a restart`() = runTest {
        val phone = Phone(this)
        phone.pair()
        phone.rig.pump.expireKey()

        assertThat(phone.driver.readStatus()).isEqualTo(StatusRead.KeyRejected)
        assertThat(phone.driver.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)

        assertThat(phone.alerts.raised).containsExactly("key rejected")
        assertThat(phone.driver.problem.value).isEqualTo(YpsoProblem.KEY_REJECTED)
        assertThat(phone.driver.isConfigured).isFalse()
        val attempts = phone.connects.size
        assertThat(phone.connect()).isFalse()
        assertThat(phone.connects).hasSize(attempts)

        phone.restart()
        assertThat(phone.driver.problem.value).isEqualTo(YpsoProblem.KEY_REJECTED)
        assertThat(phone.driver.isConfigured).isFalse()
        assertThat(phone.connect()).isFalse()
        assertThat(phone.connects).hasSize(attempts)
    }

    @Test
    fun `only a different key the pump answers under clears a rejected key`() = runTest {
        val phone = Phone(this)
        phone.pair()
        val old = phone.rig.pump.key
        val new = phone.rig.pump.exchangeKey(Random(8))
        assertThat(phone.driver.readStatus()).isEqualTo(StatusRead.KeyRejected)

        assertThat(phone.driver.offerKey(old)).isEqualTo(KeyOffer.RejectedKey)
        assertThat(phone.driver.isConfigured).isFalse()

        assertThat(phone.driver.offerKey(Random(2).nextBytes(32))).isEqualTo(KeyOffer.Pending)
        assertThat(phone.connect()).isTrue()
        assertThat(phone.driver.checkOfferedKey()).isEqualTo(KeyCheck.NotAccepted)
        assertThat(phone.driver.problem.value).isEqualTo(YpsoProblem.KEY_REJECTED)

        assertThat(phone.driver.offerKey(new)).isEqualTo(KeyOffer.Pending)
        phone.connect()
        assertThat(phone.driver.checkOfferedKey()).isInstanceOf(KeyCheck.Verified::class.java)
        assertThat(phone.driver.problem.value).isNull()
        assertThat(phone.driver.isConfigured).isTrue()
        assertThat(phone.driver.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `a lost bond is named once, and bonding again keeps the key`() = runTest {
        val phone = Phone(this)
        phone.pair()
        phone.driver.disconnect()
        phone.rig.emulator.adapter.removeBond(phone.rig.address)

        assertThat(phone.connect()).isFalse()
        assertThat(phone.connect()).isFalse()

        assertThat(phone.driver.problem.value).isEqualTo(YpsoProblem.BOND_LOST)
        assertThat(phone.alerts.raised).containsExactly("bond lost")
        phone.rig.bond()
        assertThat(phone.connect()).isTrue()
        assertThat(phone.driver.problem.value).isNull()
        assertThat(phone.driver.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `stop leaves nothing to trust, and start loads the pump from storage alone`() = runTest {
        val phone = Phone(this)
        phone.pair()
        phone.driver.readStatus()

        phone.driver.stop()
        assertThat(phone.driver.reading.value).isNull()
        assertThat(phone.driver.isConnected).isFalse()
        assertThat(phone.driver.hasKey).isFalse()
        assertThat(phone.driver.address).isNull()

        phone.driver.start(phone.rig.address)
        assertThat(phone.driver.hasKey).isTrue()
        assertThat(phone.driver.reading.value).isNull()
        assertThat(phone.connect()).isTrue()
        assertThat(phone.driver.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `a pump in Stop, or at an unknown level, is not delivering`() = runTest {
        val phone = Phone(this)
        phone.pair()
        phone.driver.readStatus()
        assertThat(phone.driver.reading.value!!.delivering).isTrue()

        phone.rig.emulator.reboot()
        phone.connect()
        assertThat((phone.driver.readStatus() as StatusRead.Read).rebooted).isTrue()
        assertThat(phone.driver.reading.value!!.status.reservoir).isEqualTo(Reservoir.Unknown)
        assertThat(phone.driver.reading.value!!.delivering).isFalse()

        phone.rig.pump.changeCartridge(150.0)
        phone.driver.readStatus()
        assertThat(phone.driver.reading.value!!.status.reservoir).isInstanceOf(Reservoir.Level::class.java)
        assertThat(phone.driver.reading.value!!.delivering).isFalse()
    }

    @Test
    fun `a reading at an unknown level or at 0 U is not delivering even if the mode reads running`() {
        val running = app.aaps.pump.ypsopump.protocol.SystemStatus(app.aaps.pump.ypsopump.protocol.PumpMode.RUNNING, Reservoir.Unknown, 3, 100, 100, 0)
        assertThat(YpsoReading(running, 0).delivering).isFalse()
        assertThat(YpsoReading(running.copy(reservoir = Reservoir.Level(0)), 0).delivering).isFalse()
        assertThat(YpsoReading(running.copy(reservoir = Reservoir.Level(1)), 0).delivering).isTrue()
        assertThat(YpsoReading(running.copy(mode = app.aaps.pump.ypsopump.protocol.PumpMode.STOPPED), 0).delivering).isFalse()
    }

    @Test
    fun `forgetting the pump erases its storage`() = runTest {
        val phone = Phone(this)
        phone.pair()

        assertThat(phone.driver.forgetPump()).isTrue()

        assertThat((phone.store as MemorySessionStore).session).isNull()
        assertThat(phone.driver.address).isNull()
        assertThat(phone.driver.isConfigured).isFalse()
        assertThat(phone.rig.emulator.link.value).isNotInstanceOf(app.aaps.pump.ypsopump.protocol.ble.GattLink.Ready::class.java)
    }

    @Test
    fun `an unsupported pump is named`() = runTest {
        val phone = Phone(this) { rig ->
            object : YpsoBleTransport by rig.emulator {
                override suspend fun read(characteristic: YpsoCharacteristic): GattRead =
                    if (characteristic == YpsoCharacteristic.SUPERVISOR_SOFTWARE_VERSION) GattRead.Value("V06.00.00".toByteArray() + 0)
                    else rig.emulator.read(characteristic)
            }
        }
        phone.rig.bond()
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(phone.rig.pump.key)

        assertThat(phone.connect()).isFalse()
        assertThat(phone.driver.problem.value).isEqualTo(YpsoProblem.UNSUPPORTED)
        assertThat(phone.connect()).isFalse()
        assertThat(phone.connect()).isFalse()

        assertThat(phone.connects).hasSize(3)
        assertThat(phone.alerts.raised).containsExactly("unsupported")
    }

    @Test
    fun `a key offered before a stop is neither checked nor counted after the next start`() = runTest {
        val phone = Phone(this)
        phone.rig.bond()
        phone.driver.start(phone.rig.address)
        assertThat(phone.driver.offerKey(phone.rig.pump.key)).isEqualTo(KeyOffer.Pending)

        phone.driver.stop()
        phone.driver.start(phone.rig.address)

        assertThat(phone.driver.isConfigured).isFalse()
        assertThat(phone.connect()).isFalse()
        assertThat(phone.connects).isEmpty()
        assertThat(phone.driver.checkOfferedKey()).isEqualTo(KeyCheck.NotChecked("no key offered"))
    }

    @Test
    fun `the installed key offered again is already installed and leaves nothing to check`() = runTest {
        val phone = Phone(this)
        phone.pair()
        val commits = (phone.store as MemorySessionStore).commits

        assertThat(phone.driver.offerKey(phone.rig.pump.key)).isEqualTo(KeyOffer.AlreadyInstalled)

        assertThat(phone.driver.checkOfferedKey()).isEqualTo(KeyCheck.NotChecked("no key offered"))
        assertThat((phone.store as MemorySessionStore).commits).isEqualTo(commits)
    }

    @Test
    fun `a pump that refuses the access password with 140 drops the offered key and is not tried again`() = runTest {
        val phone = Phone(this) { rig ->
            object : YpsoBleTransport by rig.emulator {
                override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite =
                    if (characteristic == YpsoCharacteristic.ACCESS_PASSWORD) GattWrite.Status(140) else rig.emulator.write(characteristic, value)
            }
        }
        phone.rig.bond()
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(phone.rig.pump.key)

        repeat(3) { assertThat(phone.connect()).isFalse() }

        assertThat(phone.connects).hasSize(1)
        assertThat(phone.driver.isConfigured).isFalse()
        assertThat(phone.driver.checkOfferedKey()).isEqualTo(KeyCheck.NotChecked("no key offered"))
        assertThat(phone.driver.problem.value).isEqualTo(YpsoProblem.KEY_REJECTED)
        assertThat(phone.alerts.raised).containsExactly("key rejected")
    }

    @Test
    fun `a connection attempt that ends after a stop and a new start leaves the new start alone`() = runTest {
        lateinit var phone: Phone
        var restarted = false
        val logger = object : AAPSLogger by AAPSLoggerTest() {
            override fun warn(tag: LTag, message: String) {
                if (restarted) return
                restarted = true
                phone.driver.stop()
                phone.driver.start(phone.rig.address)
            }
        }
        phone = Phone(this, logger = logger)
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(phone.rig.pump.key)

        assertThat(phone.connect()).isFalse()

        assertThat(restarted).isTrue()
        assertThat(phone.driver.problem.value).isNull()
        assertThat(phone.alerts.raised).isEmpty()
    }

    @Test
    fun `stop cancels a connection attempt in progress`() = runTest {
        var cancelled = false
        val phone = Phone(this) { rig ->
            object : YpsoBleTransport by rig.emulator {
                override suspend fun connect(address: String): GattConnect = try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        phone.rig.bond()
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(phone.rig.pump.key)
        phone.driver.connect()
        testScheduler.runCurrent()
        assertThat(phone.driver.isConnecting).isTrue()

        phone.driver.stop()
        testScheduler.runCurrent()

        assertThat(cancelled).isTrue()
        assertThat(phone.driver.isConnecting).isFalse()
    }

    @Test
    fun `a damaged session file starts as no key, and the key can be imported again without removing the pump`(@TempDir dir: File) = runTest {
        val file = File(dir, "session")
        val phone = Phone(this, FileSessionStore({ file }) { true })
        phone.pair()
        phone.driver.stop()
        file.writeText(file.readText().replace(Regex("sealed_key=.*"), "sealed_key=not*base64!"))

        phone.restart()

        assertThat(phone.driver.address).isEqualTo(phone.rig.address)
        assertThat(phone.driver.hasKey).isFalse()
        assertThat(phone.driver.isConfigured).isFalse()
        assertThat(phone.driver.offerKey(phone.rig.pump.key)).isEqualTo(KeyOffer.Pending)
        assertThat(phone.connect()).isTrue()
        assertThat(phone.driver.checkOfferedKey()).isInstanceOf(KeyCheck.Verified::class.java)
        phone.restart()
        assertThat(phone.driver.hasKey).isTrue()
        assertThat(phone.connect()).isTrue()
        assertThat(phone.driver.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `a status read that ends after the pump was forgotten is not kept`() = runTest {
        val phone = Phone(this)
        phone.pair()
        phone.atClock = { phone.driver.forgetPump() }

        assertThat(phone.driver.readStatus()).isInstanceOf(StatusRead.Read::class.java)

        assertThat(phone.driver.reading.value).isNull()
    }

    @Test
    fun `a key check that ends after the pump was forgotten leaves nothing stored`() = runTest {
        val phone = Phone(this)
        phone.rig.bond()
        val store = phone.store as MemorySessionStore
        var forgotten = false
        phone.driver = YpsoPumpDriver(
            phone.transport, YpsoSession(store, object : KeyVault by phone.vault {
                override fun seal(key: ByteArray): ByteArray? {
                    if (!forgotten) {
                        forgotten = true
                        phone.driver.forgetPump()
                    }
                    return phone.vault.seal(key)
                }
            }), phone.alerts, phone.logger, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, { 0L }
        )
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(phone.rig.pump.key)
        phone.connect()

        assertThat(phone.driver.checkOfferedKey()).isInstanceOf(KeyCheck.NotChecked::class.java)

        assertThat(forgotten).isTrue()
        assertThat(store.session).isNull()
        assertThat(phone.driver.reading.value).isNull()
    }

    @Test
    fun `a key check that ends after a stop leaves no key in memory, and the verified key stored`() = runTest {
        val phone = Phone(this)
        phone.rig.bond()
        val store = phone.store as MemorySessionStore
        var stopped = false
        phone.driver = YpsoPumpDriver(
            phone.transport, YpsoSession(store, object : KeyVault by phone.vault {
                override fun seal(key: ByteArray): ByteArray? {
                    if (!stopped) {
                        stopped = true
                        phone.driver.stop()
                    }
                    return phone.vault.seal(key)
                }
            }), phone.alerts, phone.logger, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, { 0L }
        )
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(phone.rig.pump.key)
        phone.connect()

        phone.driver.checkOfferedKey()

        assertThat(stopped).isTrue()
        assertThat(phone.driver.address).isNull()
        assertThat(phone.driver.hasKey).isFalse()
        assertThat(phone.driver.reading.value).isNull()
        assertThat(store.session?.address).isEqualTo(phone.rig.address)
    }

    @Test
    fun `the copy of a key under check is zeroed when the check throws`() = runTest {
        val phone = Phone(this)
        phone.rig.bond()
        var sealed: ByteArray? = null
        phone.driver = YpsoPumpDriver(
            phone.transport, YpsoSession(phone.store, object : KeyVault by phone.vault {
                override fun seal(key: ByteArray): ByteArray? {
                    sealed = key
                    throw IllegalStateException("keystore unavailable")
                }
            }), phone.alerts, phone.logger, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, { 0L }
        )
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(phone.rig.pump.key)
        phone.connect()

        assertThat(runCatching { phone.driver.checkOfferedKey() }.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)

        assertThat(sealed!!.all { it == 0.toByte() }).isTrue()
    }

    @Test
    fun `a key check runs for the key it was asked for and no other`() = runTest {
        val phone = Phone(this)
        phone.rig.bond()
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(Random(4).nextBytes(32))
        val first = phone.driver.offered!!
        phone.driver.offerKey(phone.rig.pump.key)
        phone.connect()

        assertThat(phone.driver.verifyKey(first)).isInstanceOf(KeyCheck.NotChecked::class.java)
        phone.driver.dropOfferedKey(first)

        assertThat(phone.driver.isConfigured).isTrue()
        assertThat(phone.driver.hasKey).isFalse()
        assertThat((phone.store as MemorySessionStore).session).isNull()
    }

    @Test
    fun `a new key verified across a stop and a start clears the rejection that start loaded`() = runTest {
        val phone = Phone(this)
        phone.pair()
        val new = phone.rig.pump.exchangeKey(Random(8))
        assertThat(phone.driver.readStatus()).isEqualTo(StatusRead.KeyRejected)
        val store = phone.store as MemorySessionStore
        var restarted = false
        phone.driver.stop()
        phone.driver = YpsoPumpDriver(
            phone.transport, YpsoSession(store, object : KeyVault by phone.vault {
                override fun seal(key: ByteArray): ByteArray? {
                    if (!restarted && key.contentEquals(new)) {
                        restarted = true
                        phone.driver.stop()
                        phone.driver.start(phone.rig.address)
                        assertThat(phone.driver.problem.value).isEqualTo(YpsoProblem.KEY_REJECTED)
                    }
                    return phone.vault.seal(key)
                }
            }), phone.alerts, phone.logger, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, { 0L }
        )
        phone.driver.start(phone.rig.address)
        assertThat(phone.driver.offerKey(new)).isEqualTo(KeyOffer.Pending)
        phone.connect()

        assertThat(phone.driver.checkOfferedKey()).isInstanceOf(KeyCheck.Verified::class.java)

        assertThat(restarted).isTrue()
        assertThat(phone.driver.hasKey).isTrue()
        assertThat(phone.driver.problem.value).isNull()
    }

    @Test
    fun `a connection refused with 140 keeps a key offered after the attempt began`() = runTest {
        lateinit var phone: Phone
        val other = Random(9).nextBytes(32)
        phone = Phone(this) { rig ->
            object : YpsoBleTransport by rig.emulator {
                override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
                    if (characteristic != YpsoCharacteristic.ACCESS_PASSWORD) return rig.emulator.write(characteristic, value)
                    assertThat(phone.driver.offerKey(other)).isEqualTo(KeyOffer.Pending)
                    return GattWrite.Status(140)
                }
            }
        }
        phone.rig.bond()
        phone.driver.start(phone.rig.address)
        phone.driver.offerKey(phone.rig.pump.key)

        assertThat(phone.connect()).isFalse()

        assertThat(phone.driver.problem.value).isEqualTo(YpsoProblem.KEY_REJECTED)
        assertThat(phone.driver.offered).isNotNull()
        assertThat(phone.driver.isConfigured).isTrue()
    }
}
