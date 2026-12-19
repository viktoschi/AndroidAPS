package app.aaps.pump.ypsopump.link

import app.aaps.pump.ypsopump.Rig
import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoReadStatus
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import app.aaps.pump.ypsopump.session.Opened
import app.aaps.pump.ypsopump.session.Sealed
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.random.Random

class YpsoLinkTest {

    @Test
    fun `pairing bonds, connects and installs the key only after the pump answered under it`() = runTest {
        val rig = Rig(this)
        assertThat(rig.open()).isEqualTo(LinkOpen.NotBonded)
        rig.bond()
        assertThat(rig.open()).isEqualTo(LinkOpen.Ready(YpsoLink.SUPPORTED_FIRMWARE))
        assertThat(rig.store.session).isNull()

        val check = rig.link.checkKey(rig.address, rig.pump.key)

        assertThat(check).isInstanceOf(KeyCheck.Verified::class.java)
        assertThat(rig.session.isKey(rig.pump.key)).isTrue()
        assertThat(rig.store.session!!.address).isEqualTo(rig.address)
        assertThat(rig.store.session!!.sealedKey).isNotEqualTo(rig.pump.key)
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `a wrong key is not installed`() = runTest {
        val rig = Rig(this)
        rig.bond()
        rig.open()

        assertThat(rig.link.checkKey(rig.address, Random(3).nextBytes(32))).isEqualTo(KeyCheck.NotAccepted)

        assertThat(rig.store.session).isNull()
        assertThat(rig.session.hasKey).isFalse()
    }

    @Test
    fun `the status read reports mode, reservoir, battery and the running temporary basal`() = runTest {
        val rig = Rig(this)
        rig.pair()

        val running = rig.link.readStatus() as StatusRead.Read
        assertThat(running.status.mode).isEqualTo(PumpMode.RUNNING)
        assertThat((running.status.reservoir as Reservoir.Level).centiUnits).isIn(15_900L..16_000L)
        assertThat(running.status.batteryBars).isEqualTo(3)
        assertThat(running.status.tempBasalPercent).isEqualTo(100)
        assertThat(running.status.tempBasalMinutesRemaining).isEqualTo(0)

        val tempBasal = (YpsoCommands.startTempBasal(150, 60) as YpsoEncoding.Ok).value
        val reboot = rig.store.session!!.rebootCounter
        assertThat(rig.otherHolderWrites(YpsoCharacteristic.TEMP_BASAL_START_STOP, tempBasal, 1L shl 40, reboot)).isEqualTo(MessageWrite.Accepted)
        testScheduler.advanceTimeBy(2_000)
        rig.open()
        val temp = rig.link.readStatus() as StatusRead.Read
        assertThat(temp.status.tempBasalPercent).isEqualTo(150)
        assertThat(temp.status.tempBasalMinutesRemaining).isEqualTo(59)

        rig.pump.suspendOnPump(true)
        val stopped = rig.link.readStatus() as StatusRead.Read
        assertThat(stopped.status.mode).isEqualTo(PumpMode.STOPPED)
        assertThat(stopped.status.basalCentiUnitsPerHour).isEqualTo(0)
    }

    @Test
    fun `code 140 rejects the key, closes the link and is stored`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.pump.expireKey()

        assertThat(rig.link.readStatus()).isEqualTo(StatusRead.KeyRejected)

        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.store.session!!.keyRejected).isTrue()
        rig.restart()
        assertThat(rig.session.keyRejected).isTrue()
    }

    @Test
    fun `a rejected key seals and opens nothing, before and after a restart`() = runTest {
        val rig = Rig(this)
        rig.pair()
        val floor = rig.store.session!!
        val response = (YpsoEnvelope.seal(rig.pump.key, ByteArray(20), CounterTail(floor.rebootCounter, floor.readFloor + 1_000)) as YpsoEncoding.Ok).value
        rig.pump.expireKey()

        assertThat(rig.link.readStatus()).isEqualTo(StatusRead.KeyRejected)

        assertThat(rig.session.seal(Rig.SELECT_NEWEST)).isEqualTo(Sealed.NoKey)
        assertThat(rig.session.open(response)).isEqualTo(Opened.NoKey)
        rig.restart()
        assertThat(rig.session.keyRejected).isTrue()
        assertThat(rig.session.hasKey).isFalse()
        assertThat(rig.session.seal(Rig.SELECT_NEWEST)).isEqualTo(Sealed.NoKey)
        assertThat(rig.session.open(response)).isEqualTo(Opened.NoKey)
        assertThat(rig.session.isRejectedKey(rig.address, rig.pump.key)).isTrue()
    }

    @Test
    fun `a rejection that cannot be stored still stops this process from using the key`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.pump.expireKey()
        rig.store.failing = true

        assertThat(rig.link.readStatus()).isEqualTo(StatusRead.KeyRejected)

        assertThat(rig.store.session!!.keyRejected).isFalse()
        assertThat(rig.session.keyRejected).isTrue()
        assertThat(rig.session.hasKey).isFalse()
        assertThat(rig.session.seal(Rig.SELECT_NEWEST)).isEqualTo(Sealed.NoKey)
        rig.store.failing = false
        testScheduler.advanceTimeBy(YpsoLink.PACING_MILLIS)
        rig.open()
        val commands = rig.commands()
        assertThat(rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST)).isNotEqualTo(EncryptedWrite.Accepted)
        assertThat(rig.commands()).isEqualTo(commands)
    }

    @Test
    fun `a key exchange by another app rejects the key`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.pump.exchangeKey(Random(5))

        assertThat(rig.link.readStatus()).isEqualTo(StatusRead.KeyRejected)
        assertThat(rig.store.session!!.keyRejected).isTrue()
    }

    @Test
    fun `a reboot is adopted from the first response and the level reads unknown`() = runTest {
        val rig = Rig(this)
        rig.pair()
        val before = rig.store.session!!.rebootCounter

        rig.emulator.reboot()
        assertThat(rig.link.isReady).isFalse()
        rig.open()
        val first = rig.link.readStatus() as StatusRead.Read

        assertThat(first.rebooted).isTrue()
        assertThat(first.status.reservoir).isEqualTo(Reservoir.Unknown)
        assertThat(first.status.mode).isEqualTo(PumpMode.STOPPED)
        assertThat(rig.store.session!!.rebootCounter).isEqualTo(before + 1)
        assertThat(rig.store.session!!.readFloor).isEqualTo(1)
        assertThat((rig.link.readStatus() as StatusRead.Read).rebooted).isFalse()
    }

    @Test
    fun `a link lost in the middle of a read reads nothing, and the next link reads again`() = runTest {
        var breakAt = -1
        var frames = 0
        lateinit var rig: Rig
        rig = Rig(this, wrap = { inner ->
            object : YpsoBleTransport by inner {
                override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
                    if (characteristic == YpsoCharacteristic.EXTENDED_READ && ++frames == breakAt) inner.breakLink()
                    return inner.read(characteristic)
                }
            }
        })
        rig.pair()
        frames = 0
        breakAt = 2

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)
        assertThat(rig.link.isReady).isFalse()

        breakAt = -1
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `a pump out of range fails the read within the timeout`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.emulator.setOutOfRange(true)
        val started = testScheduler.currentTime

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)

        assertThat(testScheduler.currentTime - started).isAtMost(YpsoLink.OPERATION_TIMEOUT_MILLIS)
        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.open()).isInstanceOf(LinkOpen.Failed::class.java)
    }

    @Test
    fun `every operation ends within its timeout even when the transport never answers`() = runTest {
        var hang = false
        val rig = Rig(this, wrap = { inner ->
            object : YpsoBleTransport by inner {
                override suspend fun connect(address: String): GattConnect = if (hang) awaitCancellation() else inner.connect(address)
                override suspend fun read(characteristic: YpsoCharacteristic): GattRead =
                    if (hang && characteristic == YpsoCharacteristic.SYSTEM_STATUS) awaitCancellation() else inner.read(characteristic)
            }
        })
        rig.pair()
        hang = true
        var started = testScheduler.currentTime

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)
        assertThat(testScheduler.currentTime - started).isEqualTo(YpsoLink.OPERATION_TIMEOUT_MILLIS)
        assertThat(rig.link.isReady).isFalse()

        started = testScheduler.currentTime
        assertThat(rig.open()).isEqualTo(LinkOpen.Failed("connect timed out"))
        assertThat(testScheduler.currentTime - started).isEqualTo(YpsoLink.CONNECT_TIMEOUT_MILLIS)
    }

    @Test
    fun `a lost status answer reads nothing and moves no floor`() = runTest {
        val rig = Rig(this)
        rig.pair()
        val floor = rig.store.session!!.readFloor
        rig.emulator.loseAnswer(app.aaps.core.interfaces.pump.emulator.EmulatedCommand.STATUS)

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)
        assertThat(rig.store.session!!.readFloor).isEqualTo(floor)
    }

    @Test
    fun `a lost bond is named, and bonding again keeps the key and the counters`() = runTest {
        val rig = Rig(this)
        rig.pair()
        assertThat(rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        val kept = rig.store.session!!
        rig.link.close()
        rig.emulator.adapter.removeBond(rig.address)

        assertThat(rig.open()).isEqualTo(LinkOpen.NotBonded)

        rig.bond()
        testScheduler.advanceTimeBy(YpsoLink.PACING_MILLIS)
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
        assertThat(rig.session.isKey(rig.pump.key)).isTrue()
        assertThat(rig.store.session!!.writeCounter).isEqualTo(kept.writeCounter)
        assertThat(rig.store.session!!.readFloor).isGreaterThan(kept.readFloor)
        assertThat(rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
    }

    @Test
    fun `an operation is not run on a link that another caller opened in its place`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.emulator.breakLink()
        assertThat(rig.emulator.connect(rig.address)).isInstanceOf(GattConnect.Ready::class.java)
        val commands = rig.commands()

        assertThat(rig.link.readStatus()).isEqualTo(StatusRead.NotConnected)
        assertThat(rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.NotConnected)
        assertThat(rig.commands()).isEqualTo(commands)
    }

    @Test
    fun `fast connect failures are paced`() = runTest {
        val attempts = mutableListOf<Long>()
        lateinit var rig: Rig
        rig = Rig(this, wrap = { inner ->
            object : YpsoBleTransport by inner {
                override suspend fun connect(address: String): GattConnect {
                    attempts += testScheduler.currentTime
                    return inner.connect(address)
                }
            }
        })

        assertThat(rig.open()).isEqualTo(LinkOpen.NotBonded)
        assertThat(rig.open()).isEqualTo(LinkOpen.NotBonded)

        assertThat(attempts[1] - attempts[0]).isAtLeast(YpsoLink.PACING_MILLIS)
    }

    @Test
    fun `a pump on firmware this driver was not written for is not used`() = runTest {
        val rig = Rig(this, wrap = { inner ->
            object : YpsoBleTransport by inner {
                override suspend fun read(characteristic: YpsoCharacteristic): GattRead =
                    if (characteristic == YpsoCharacteristic.MASTER_SOFTWARE_VERSION) GattRead.Value("V05.02.03".toByteArray() + 0)
                    else inner.read(characteristic)
            }
        })
        rig.bond()

        assertThat(rig.open()).isInstanceOf(LinkOpen.Unsupported::class.java)
        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
    }

    @Test
    fun `a control service version this driver was not written for is not used`() = runTest {
        val rig = Rig(this, wrap = { inner ->
            object : YpsoBleTransport by inner {
                override suspend fun read(characteristic: YpsoCharacteristic): GattRead =
                    if (characteristic == YpsoCharacteristic.CONTROL_SERVICE_VERSION) GattRead.Value("1.4".toByteArray() + 0)
                    else inner.read(characteristic)
            }
        })
        rig.bond()

        assertThat(rig.open()).isInstanceOf(LinkOpen.Unsupported::class.java)
    }

    @Test
    fun `a link that drops while it is being opened is not reported ready`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.bond()
        faults.dropAfter = YpsoCharacteristic.CONTROL_SERVICE_VERSION

        assertThat(rig.open()).isInstanceOf(LinkOpen.Failed::class.java)
    }

    @Test
    fun `code 140 on the access password write rejects the key`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.bond()
        faults.passwordStatus = GattWrite.Status(140)

        assertThat(rig.open()).isEqualTo(LinkOpen.KeyRejected)
        assertThat(rig.link.isReady).isFalse()
    }

    @Test
    fun `code 140 on the access password write rejects the stored key`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        rig.link.close()
        faults.passwordStatus = GattWrite.Status(140)

        assertThat(rig.open()).isEqualTo(LinkOpen.KeyRejected)

        assertThat(rig.store.session!!.keyRejected).isTrue()
        assertThat(rig.session.seal(Rig.SELECT_NEWEST)).isEqualTo(Sealed.NoKey)
    }

    @Test
    fun `a cancelled write closes the link, and the next link writes`() = runTest {
        val entered = CompletableDeferred<Unit>()
        var hang = true
        val rig = Rig(this, wrap = { inner ->
            object : YpsoBleTransport by inner {
                override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
                    if (hang && characteristic == YpsoCharacteristic.EVENT_INDEX) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    return inner.write(characteristic, value)
                }
            }
        })
        rig.pair()
        val job = launch { rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST) }
        entered.await()

        job.cancel()
        job.join()

        assertThat(job.isCancelled).isTrue()
        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
        hang = false
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
        assertThat(rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
    }

    @Test
    fun `a read, status read or key check cancelled between frames closes the link, and the next link reads`() = runTest {
        var entered = CompletableDeferred<Unit>()
        var hang = false
        val rig = Rig(this, wrap = { inner ->
            object : YpsoBleTransport by inner {
                override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
                    if (hang && characteristic == YpsoCharacteristic.EXTENDED_READ) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    return inner.read(characteristic)
                }
            }
        })
        rig.pair()
        val operations = listOf<suspend () -> Any>(
            { rig.link.read(YpsoCharacteristic.SYSTEM_STATUS) },
            { rig.link.readStatus() },
            { rig.link.checkKey(rig.address, rig.pump.key) }
        )
        for (operation in operations) {
            entered = CompletableDeferred()
            hang = true
            val job = launch { operation() }
            entered.await()

            job.cancel()
            job.join()

            assertThat(job.isCancelled).isTrue()
            assertThat(rig.link.isReady).isFalse()
            assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
            hang = false
            assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
            assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
        }
    }

    @Test
    fun `a cancelled connect leaves no link behind, and the next open connects`() = runTest {
        val entered = CompletableDeferred<Unit>()
        var hang = true
        val rig = Rig(this, wrap = { inner ->
            object : YpsoBleTransport by inner {
                override suspend fun connect(address: String): GattConnect {
                    val connected = inner.connect(address)
                    if (hang) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    return connected
                }
            }
        })
        rig.bond()
        val job = launch { rig.open() }
        entered.await()

        job.cancel()
        job.join()

        assertThat(job.isCancelled).isTrue()
        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
        hang = false
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
    }

    @Test
    fun `bad frames in the middle of a read close the link, and the next link reads`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.serve(ByteArray(3 * YpsoFraming.PAYLOAD_SIZE) { it.toByte() })
        faults.served[1] = GattRead.Value((faults.served[1] as GattRead.Value).bytes.copyOf().also { it[0] = 0x34 })

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)

        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
        assertThat(rig.store.session!!.keyRejected).isFalse()
        faults.served.clear()
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `an unknown read outcome closes a link that still looks ready, and the next link reads`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.statusReadStatus = GattRead.Status(UNLISTED_STATUS)

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)

        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
        assertThat(rig.store.session!!.keyRejected).isFalse()
        faults.statusReadStatus = null
        testScheduler.advanceTimeBy(YpsoLink.PACING_MILLIS)
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `code 140 on an encrypted write rejects the key and closes the link`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.writeStatus = GattWrite.Status(140)

        assertThat(rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.KeyRejected)

        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.store.session!!.keyRejected).isTrue()
    }

    @Test
    fun `an unknown write outcome closes a link that still looks ready`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.writeStatus = GattWrite.Status(UNLISTED_STATUS)

        assertThat(rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST)).isInstanceOf(EncryptedWrite.Unknown::class.java)

        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
        assertThat(rig.store.session!!.keyRejected).isFalse()
    }

    @Test
    fun `a write that never answers ends within the timeout and closes the link`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.hangWrites = true
        val started = testScheduler.currentTime

        assertThat(rig.link.write(YpsoCharacteristic.EVENT_INDEX, Rig.SELECT_NEWEST)).isInstanceOf(EncryptedWrite.Unknown::class.java)

        assertThat(testScheduler.currentTime - started).isEqualTo(YpsoLink.OPERATION_TIMEOUT_MILLIS)
        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
    }

    @Test
    fun `a replayed status response is not used and leaves the key usable`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.recording = mutableListOf()
        val original = rig.link.readStatus() as StatusRead.Read
        val recorded = faults.recording!!.toList()
        faults.recording = null
        faults.served.addAll(recorded)

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)

        assertThat(faults.served).isEmpty()
        assertThat(rig.session.keyRejected).isFalse()
        assertThat(rig.store.session!!.keyRejected).isFalse()
        assertThat((rig.link.readStatus() as StatusRead.Read).status.mode).isEqualTo(original.status.mode)
    }

    @Test
    fun `a malformed status response is not used and leaves the key usable`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.serve(ByteArray(YpsoEnvelope.OVERHEAD - 1) { it.toByte() })

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)

        assertThat(faults.served).isEmpty()
        assertThat(rig.store.session!!.keyRejected).isFalse()
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `a key whose status does not decode is not installed`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.bond()
        rig.open()
        val notAStatus = (YpsoEnvelope.seal(rig.pump.key, byteArrayOf(1, 2, 3), CounterTail(0, 5)) as YpsoEncoding.Ok).value
        faults.serve(notAStatus)

        assertThat(rig.link.checkKey(rig.address, rig.pump.key)).isInstanceOf(KeyCheck.NotChecked::class.java)

        assertThat(faults.served).isEmpty()
        assertThat(rig.store.session).isNull()
        assertThat(rig.session.hasKey).isFalse()
    }

    @Test
    fun `a key that cannot be stored is reported not checked and is not used`() = runTest {
        val rig = Rig(this)
        rig.bond()
        rig.open()
        rig.store.failing = true

        assertThat(rig.link.checkKey(rig.address, rig.pump.key)).isInstanceOf(KeyCheck.NotChecked::class.java)

        assertThat(rig.session.hasKey).isFalse()
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)
    }

    @Test
    fun `code 140 while a key is checked means the key is not accepted`() = runTest {
        val rig = Rig(this)
        rig.bond()
        rig.open()
        rig.pump.expireKey()

        assertThat(rig.link.checkKey(rig.address, rig.pump.key)).isEqualTo(KeyCheck.NotAccepted)
        assertThat(rig.session.hasKey).isFalse()
    }

    @Test
    fun `a rejection that cannot be stored is still recognised for the rejected key`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.pump.expireKey()
        rig.store.failing = true

        assertThat(rig.link.readStatus()).isEqualTo(StatusRead.KeyRejected)

        assertThat(rig.session.isRejectedKey(rig.address, rig.pump.key)).isTrue()
        assertThat(rig.session.isRejectedKey(rig.address, Random(3).nextBytes(32))).isFalse()
        assertThat(rig.session.isRejectedKey("EC:2A:F0:00:00:09", rig.pump.key)).isFalse()
    }

    @Test
    fun `a listed read status on a later frame closes the link, and the next link reads`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.serve(ByteArray(3 * YpsoFraming.PAYLOAD_SIZE) { it.toByte() })
        faults.served[1] = GattRead.Status(YpsoReadStatus.INVALID_ID.code)

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)

        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.emulator.link.value).isNotInstanceOf(GattLink.Ready::class.java)
        faults.served.clear()
        testScheduler.advanceTimeBy(YpsoLink.PACING_MILLIS)
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `a listed read status on the first frame leaves the link open`() = runTest {
        val faults = Faults()
        val rig = faults.rig(this)
        rig.pair()
        faults.served.addLast(GattRead.Status(YpsoReadStatus.INVALID_ID.code))

        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.NotRead::class.java)

        assertThat(rig.link.isReady).isTrue()
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `code 140 while a key is checked leaves the installed key as it is`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.pump.expireKey()

        assertThat(rig.link.checkKey(rig.address, Random(4).nextBytes(32))).isEqualTo(KeyCheck.NotAccepted)

        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.session.hasKey).isTrue()
        assertThat(rig.session.keyRejected).isFalse()
        assertThat(rig.store.session!!.keyRejected).isFalse()
    }

    /** Answers in place of the emulator where a test sets a fault; everything else goes to the emulator. */
    private class Faults {

        var passwordStatus: GattWrite? = null
        var writeStatus: GattWrite? = null
        var hangWrites = false
        var statusReadStatus: GattRead? = null
        var dropAfter: YpsoCharacteristic? = null
        var recording: MutableList<GattRead>? = null
        val served = ArrayDeque<GattRead>()

        fun rig(test: TestScope): Rig = Rig(test, wrap = { emulator ->
            object : YpsoBleTransport by emulator {
                override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
                    served.removeFirstOrNull()?.let { return it }
                    if (characteristic == YpsoCharacteristic.SYSTEM_STATUS) statusReadStatus?.let { return it }
                    val read = emulator.read(characteristic)
                    recording?.add(read)
                    if (characteristic == dropAfter) emulator.breakLink()
                    return read
                }

                override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
                    if (characteristic == YpsoCharacteristic.ACCESS_PASSWORD) passwordStatus?.let { return it }
                    else {
                        if (hangWrites) awaitCancellation()
                        writeStatus?.let { return it }
                    }
                    return emulator.write(characteristic, value)
                }
            }
        })

        fun serve(message: ByteArray) {
            (YpsoFraming.split(message) as YpsoEncoding.Ok).value.forEach { served.addLast(GattRead.Value(it)) }
        }
    }

    private companion object {

        const val UNLISTED_STATUS = 133
    }
}
