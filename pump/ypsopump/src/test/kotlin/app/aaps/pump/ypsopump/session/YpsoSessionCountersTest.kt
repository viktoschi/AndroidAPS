package app.aaps.pump.ypsopump.session

import app.aaps.pump.ypsopump.MemorySessionStore
import app.aaps.pump.ypsopump.Rig
import app.aaps.pump.ypsopump.WireLog
import app.aaps.pump.ypsopump.TestVault
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.KeyCheck
import app.aaps.pump.ypsopump.link.LinkOpen
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.writeMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.random.Random

class YpsoSessionCountersTest {

    private val select = YpsoCharacteristic.EVENT_INDEX

    @Test
    fun `one holder's writes after the first accepted one are accepted first time, one counter apart`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        val first = rig.store.session!!.writeCounter
        rig.open()
        wire.clear()

        val writes = listOf(
            select to Rig.SELECT_NEWEST,
            YpsoCharacteristic.TEMP_BASAL_START_STOP to (YpsoCommands.startTempBasal(150, 30) as YpsoEncoding.Ok).value,
            YpsoCharacteristic.ALARM_INDEX to Rig.SELECT_NEWEST,
            YpsoCharacteristic.TEMP_BASAL_START_STOP to YpsoCommands.stopTempBasal(),
            select to Rig.SELECT_NEWEST
        )
        for ((characteristic, body) in writes) assertThat(rig.link.write(characteristic, body)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(wire.counters).containsExactlyElementsIn((1..writes.size).map { first + it }).inOrder()
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `a new key with the pump's floor far above finds it with one selector write`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        val floor = 1_000_000_000L
        assertThat(rig.otherHolderSelects(floor, rig.store.session!!.rebootCounter)).isEqualTo(MessageWrite.Accepted)
        rig.open()
        wire.clear()

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)

        // Counters 1, 2, 4, ..., 2^30: the first above 10^9.
        assertThat(wire.sends).hasSize(31)
        assertThat(wire.characteristics.toSet()).containsExactly(select)
        val accepted = wire.counters.last()
        assertThat(wire.counters.first()).isEqualTo(1L)
        assertThat(accepted).isGreaterThan(floor)
        assertThat(accepted - 1).isAtMost(2 * (floor - 1) + 1)
        assertThat(rig.store.session!!.writeCounter).isEqualTo(accepted)
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `the write counter is committed before the write goes out`() = runTest {
        val rig = Rig(this)
        rig.pair()
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
        val commits = rig.store.commits
        rig.store.failing = true
        val commands = rig.commands()

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isInstanceOf(EncryptedWrite.NotSent::class.java)
        assertThat(rig.commands()).isEqualTo(commands)
        assertThat(rig.store.commits).isEqualTo(commits)
    }

    @Test
    fun `a process restart after the counter commit and before the write leaves no counter to reuse`() = runTest {
        val rig = Rig(this)
        rig.pair()
        val committed = (rig.session.seal(Rig.SELECT_NEWEST) as Sealed.Message).counter

        rig.restart()
        rig.open()

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        assertThat(rig.store.session!!.writeCounter).isGreaterThan(committed)
    }

    @Test
    fun `a process restart after the write went out and before its result was taken does not reuse its counter`() = runTest {
        val rig = Rig(this)
        rig.pair()
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        val sent = rig.session.seal(Rig.SELECT_NEWEST) as Sealed.Message
        assertThat(rig.transport.writeMessage(select, sent.envelope)).isEqualTo(MessageWrite.Accepted)

        rig.restart()
        rig.open()

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
    }

    @Test
    fun `a floor that another holder raised between links is found again, and the caller sees it accepted`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        val ours = rig.store.session!!.writeCounter
        assertThat(rig.otherHolderSelects(ours + 1_000, rig.store.session!!.rebootCounter)).isEqualTo(MessageWrite.Accepted)
        rig.open()
        wire.clear()

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)

        // ours + 1, then steps 1, 2, 4, ..., 512: ours + 1024 is the first above ours + 1000.
        assertThat(wire.counters).containsExactlyElementsIn((0..10).map { ours + (1L shl it) }).inOrder()
        assertThat(wire.counters.last()).isEqualTo(ours + 1_024)
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `a pump that refuses every counter costs a bounded number of sends and closes the link`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        val before = rig.store.session!!.writeCounter
        wire.answer = { GattWrite.Status(YpsoWriteStatus.COUNTER_BELOW_FLOOR.code) }

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.FloorNotFound)

        assertThat(wire.sends).hasSize(33)
        assertThat(rig.link.isReady).isFalse()
        assertThat(rig.store.session!!.writeCounter - before).isAtMost(1L shl 32)
        assertThat(wire.counters.last()).isEqualTo(before + (1L shl 32))
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `a store that fails in the middle of a search stops it, and no counter is sent twice`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        rig.otherHolderSelects(1_000_000_000L, rig.store.session!!.rebootCounter)
        rig.open()
        wire.answer = { if (wire.sends.size == 5) rig.store.failing = true; null }

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isInstanceOf(EncryptedWrite.NotSent::class.java)

        assertThat(wire.sends).hasSize(5)
        assertThat(rig.store.session!!.writeCounter).isEqualTo(wire.counters.last())
        rig.store.failing = false
        wire.answer = null
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `an app restart in the middle of a search goes on from the stored counter one step at a time`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        rig.otherHolderSelects(1_000_000_000L, rig.store.session!!.rebootCounter)
        rig.open()
        wire.answer = {
            if (wire.sends.size == 6) {
                entered.complete(Unit)
                awaitCancellation()
            }
            null
        }
        val search = launch { rig.link.write(select, Rig.SELECT_NEWEST) }
        entered.await()
        search.cancel()
        search.join()
        val stored = rig.store.session!!.writeCounter
        assertThat(stored).isEqualTo(wire.counters.last())
        wire.answer = null

        rig.restart()
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
        wire.clear()
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(wire.counters.take(3)).containsExactly(stored + 1, stored + 2, stored + 4).inOrder()
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `a reboot needs no extra write, and the counter goes on rising`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.link.write(select, Rig.SELECT_NEWEST)
        val before = rig.store.session!!.writeCounter
        rig.emulator.reboot()
        rig.open()
        assertThat((rig.link.readStatus() as StatusRead.Read).rebooted).isTrue()
        val commands = rig.commands()

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(rig.commands()).isEqualTo(commands + 1)
        assertThat(rig.store.session!!.writeCounter).isEqualTo(before + 1)
    }

    @Test
    fun `the first write of a link carries the reboot counter of a pump that rebooted while the app was away`() = runTest {
        val rig = Rig(this)
        rig.pair()
        rig.link.write(select, Rig.SELECT_NEWEST)
        val stale = rig.store.session!!.rebootCounter
        rig.restart()
        rig.emulator.reboot()
        rig.open()

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        assertThat(rig.store.session!!.rebootCounter).isEqualTo(stale + 1)
    }

    @Test
    fun `installing the same key again keeps the write counter, and the next command write is gated`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        val before = rig.store.session!!.writeCounter

        assertThat(rig.link.checkKey(rig.address, rig.pump.key)).isInstanceOf(KeyCheck.Verified::class.java)

        assertThat(rig.store.session!!.writeCounter).isEqualTo(before)
        wire.clear()
        val tempBasal = (YpsoCommands.startTempBasal(150, 30) as YpsoEncoding.Ok).value
        assertThat(rig.link.write(YpsoCharacteristic.TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.Accepted)
        assertThat(wire.characteristics).containsExactly(select, YpsoCharacteristic.TEMP_BASAL_START_STOP).inOrder()
        assertThat(wire.counters).containsExactly(before + 1, before + 2).inOrder()
    }

    @Test
    fun `a different key starts the write counter at 1 and finds the floor the old key left`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        val before = rig.store.session!!.writeCounter
        val newKey = rig.pump.exchangeKey(Random(9))
        assertThat(rig.link.readStatus()).isEqualTo(StatusRead.KeyRejected)
        testScheduler.advanceTimeBy(1)
        assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)

        assertThat(rig.link.checkKey(rig.address, newKey)).isInstanceOf(KeyCheck.Verified::class.java)

        assertThat(rig.store.session!!.writeCounter).isEqualTo(0L)
        assertThat(rig.store.session!!.keyRejected).isFalse()
        wire.clear()
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        assertThat(wire.counters.first()).isEqualTo(1L)
        assertThat(wire.counters.last()).isGreaterThan(before)
        assertThat(wire.sends.size).isGreaterThan(1)
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `a replayed response is not taken`() {
        val store = MemorySessionStore()
        val session = YpsoSession(store, TestVault())
        val key = Random(1).nextBytes(32)
        assertThat(session.install(ADDRESS, key, CounterTail(reboot = 4, counter = 100))).isTrue()

        assertThat(session.open(envelope(key, CounterTail(4, 100)))).isEqualTo(Opened.Stale(CounterTail(4, 100)))
        assertThat(session.open(envelope(key, CounterTail(3, 500)))).isEqualTo(Opened.Stale(CounterTail(3, 500)))
        assertThat(session.open(envelope(key, CounterTail(4, 101)))).isInstanceOf(Opened.Body::class.java)
        assertThat(session.open(envelope(key, CounterTail(4, 101)))).isEqualTo(Opened.Stale(CounterTail(4, 101)))
        assertThat(store.session!!.readFloor).isEqualTo(101)
    }

    @Test
    fun `a response whose floor cannot be stored is not used`() {
        val store = MemorySessionStore()
        val session = YpsoSession(store, TestVault())
        val key = Random(1).nextBytes(32)
        session.install(ADDRESS, key, CounterTail(4, 100))
        store.failing = true

        assertThat(session.open(envelope(key, CounterTail(4, 101)))).isEqualTo(Opened.NotStored)
        store.failing = false
        assertThat(session.open(envelope(key, CounterTail(4, 101)))).isInstanceOf(Opened.Body::class.java)
    }

    @Test
    fun `the session of another pump, or a key the vault cannot open, is not used`() {
        val store = MemorySessionStore()
        val vault = TestVault()
        YpsoSession(store, vault).install(ADDRESS, Random(1).nextBytes(32), CounterTail(4, 100))

        assertThat(YpsoSession(store, vault).load("EC:2A:F0:00:00:02")).isFalse()
        assertThat(YpsoSession(store, vault).load(ADDRESS)).isTrue()
        vault.lost = true
        assertThat(YpsoSession(store, vault).load(ADDRESS)).isFalse()
    }

    @Test
    fun `forget leaves nothing usable in memory and keeps storage, erase removes storage`() {
        val store = MemorySessionStore()
        val session = YpsoSession(store, TestVault())
        val key = Random(1).nextBytes(32)
        session.install(ADDRESS, key, CounterTail(4, 100))

        session.forget()
        assertThat(session.hasKey).isFalse()
        assertThat(session.seal(Rig.SELECT_NEWEST)).isEqualTo(Sealed.NoKey)
        assertThat(store.session).isNotNull()

        assertThat(session.load(ADDRESS)).isTrue()
        assertThat(session.erase()).isTrue()
        assertThat(store.session).isNull()
        assertThat(session.hasKey).isFalse()
    }

    @Test
    fun `the same key installed again continues the counter when the vault can no longer open the stored key`() {
        val store = MemorySessionStore()
        val vault = TestVault()
        val key = Random(1).nextBytes(32)
        val session = YpsoSession(store, vault)
        assertThat(session.install(ADDRESS, key, CounterTail(4, 100))).isTrue()
        repeat(5) { assertThat(session.seal(Rig.SELECT_NEWEST)).isInstanceOf(Sealed.Message::class.java) }
        vault.lost = true

        assertThat(session.install(ADDRESS, key, CounterTail(4, 101))).isTrue()
        assertThat(store.session!!.writeCounter).isEqualTo(5L)

        val restarted = YpsoSession(store, vault)
        assertThat(restarted.install(ADDRESS, key, CounterTail(4, 102))).isTrue()
        assertThat(store.session!!.writeCounter).isEqualTo(5L)
    }

    @Test
    fun `a different key held in memory restarts the counter even when the vault cannot open the stored key`() {
        val store = MemorySessionStore()
        val vault = TestVault()
        val session = YpsoSession(store, vault)
        session.install(ADDRESS, Random(1).nextBytes(32), CounterTail(4, 100))
        repeat(5) { session.seal(Rig.SELECT_NEWEST) }
        vault.lost = true

        assertThat(session.install(ADDRESS, Random(2).nextBytes(32), CounterTail(4, 101))).isTrue()

        assertThat(store.session!!.writeCounter).isEqualTo(0L)
    }

    @Test
    fun `the same key installed for another pump starts the counter at 0`() {
        val store = MemorySessionStore()
        val session = YpsoSession(store, TestVault())
        val key = Random(1).nextBytes(32)
        session.install(ADDRESS, key, CounterTail(4, 100))
        repeat(5) { session.seal(Rig.SELECT_NEWEST) }

        assertThat(session.install(OTHER_ADDRESS, key, CounterTail(4, 100))).isTrue()

        assertThat(store.session!!.writeCounter).isEqualTo(0L)
        assertThat(store.session!!.address).isEqualTo(OTHER_ADDRESS)
    }

    @Test
    fun `installing a key for the same pump keeps an unacknowledged restart, and one it reveals`() {
        val store = MemorySessionStore()
        val session = YpsoSession(store, TestVault())
        val key = Random(1).nextBytes(32)
        session.install(ADDRESS, key, CounterTail(4, 100))
        assertThat(store.session!!.restartSeen).isFalse()

        session.install(ADDRESS, key, CounterTail(5, 1))
        assertThat(store.session!!.restartSeen).isTrue()
        session.install(ADDRESS, Random(2).nextBytes(32), CounterTail(5, 2))
        assertThat(session.restartSeen).isTrue()
        assertThat(session.acknowledgeRestart(5)).isTrue()
        assertThat(store.session!!.restartSeen).isFalse()

        session.install(OTHER_ADDRESS, key, CounterTail(9, 1))
        assertThat(store.session!!.restartSeen).isFalse()
    }

    @Test
    fun `a higher reboot counter is recorded as a restart in the same commit, and only an acknowledgement clears it`() {
        val store = MemorySessionStore()
        val session = YpsoSession(store, TestVault())
        val key = Random(1).nextBytes(32)
        session.install(ADDRESS, key, CounterTail(4, 100))
        store.failing = true
        assertThat(session.open(envelope(key, CounterTail(5, 1)))).isEqualTo(Opened.NotStored)
        assertThat(session.restartSeen).isFalse()
        store.failing = false

        assertThat(session.open(envelope(key, CounterTail(5, 1)))).isInstanceOf(Opened.Body::class.java)
        val commits = store.commits

        assertThat(store.session!!.restartSeen).isTrue()
        assertThat(session.open(envelope(key, CounterTail(5, 2)))).isInstanceOf(Opened.Body::class.java)
        assertThat(store.session!!.restartSeen).isTrue()
        assertThat(store.commits).isEqualTo(commits + 1)
        assertThat(session.acknowledgeRestart(4)).isFalse()
        assertThat(session.acknowledgeRestart(6)).isFalse()
        assertThat(store.session!!.restartSeen).isTrue()
        assertThat(store.commits).isEqualTo(commits + 1)
        assertThat(session.acknowledgeRestart(5)).isTrue()
        assertThat(store.session!!.restartSeen).isFalse()
    }

    private fun envelope(key: ByteArray, tail: CounterTail): ByteArray =
        (YpsoEnvelope.seal(key, ByteArray(20), tail) as YpsoEncoding.Ok).value

    private companion object {

        const val ADDRESS = "EC:2A:F0:00:00:01"
        const val OTHER_ADDRESS = "EC:2A:F0:00:00:02"
    }

    @Test
    fun `a write counter that would pass the largest value is refused and nothing is sent`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        rig.store.session = rig.store.session!!.copy(writeCounter = Long.MAX_VALUE)
        rig.restart()
        rig.open()
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)

        assertThat(rig.session.seal(Rig.SELECT_NEWEST)).isInstanceOf(Sealed.Refused::class.java)
        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isInstanceOf(EncryptedWrite.NotSent::class.java)

        assertThat(rig.store.session!!.writeCounter).isEqualTo(Long.MAX_VALUE)
        assertThat(wire.sends).isEmpty()
    }

    @Test
    fun `a search that would pass the largest value stops before it`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        val start = Long.MAX_VALUE - 10
        rig.store.session = rig.store.session!!.copy(writeCounter = start)
        rig.restart()
        rig.open()
        wire.answer = { GattWrite.Status(YpsoWriteStatus.COUNTER_BELOW_FLOOR.code) }

        assertThat(rig.link.write(select, Rig.SELECT_NEWEST)).isInstanceOf(EncryptedWrite.NotSent::class.java)

        assertThat(wire.counters).containsExactly(start + 1, start + 2, start + 4, start + 8).inOrder()
        assertThat(rig.store.session!!.writeCounter).isEqualTo(start + 8)
    }
}
