package app.aaps.pump.ypsopump

import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.insulin.ConcentrationHelper
import app.aaps.core.interfaces.plugin.EnforcedState
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.UserEntryLogger
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.BlePreCheck
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.pump.PumpProfile
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.queue.CustomCommand
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.keys.interfaces.NonPreferenceKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.StringNonPreferenceKey
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.pump.ypsopump.driver.KeyOffer
import app.aaps.pump.ypsopump.driver.YpsoIdentity
import app.aaps.pump.ypsopump.driver.checkOfferedKey
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.keys.YpsoStringNonKey
import app.aaps.pump.ypsopump.link.KeyCheck
import app.aaps.pump.ypsopump.session.SessionStore
import app.aaps.pump.ypsopump.session.StoredSession
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.lang.management.ManagementFactory
import kotlin.random.Random

class FakeResult : PumpEnactResult {

    override var success = false
    override var enacted = false
    override var comment = ""
    override var duration = 0
    override var absolute = 0.0
    override var percent = 0
    override var isPercent = false
    override var isTempCancel = false
    override var bolusDelivered = 0.0
    override var queued = false
    override var cancelled = false
    override fun success(success: Boolean) = apply { this.success = success }
    override fun cancelled(cancelled: Boolean) = apply { this.cancelled = cancelled }
    override fun enacted(enacted: Boolean) = apply { this.enacted = enacted }
    override fun comment(comment: String) = apply { this.comment = comment }
    override fun comment(ref: TextRef) = this
    override fun duration(duration: Int) = apply { this.duration = duration }
    override fun absolute(absolute: Double) = apply { this.absolute = absolute }
    override fun percent(percent: Int) = apply { this.percent = percent }
    override fun isPercent(isPercent: Boolean) = apply { this.isPercent = isPercent }
    override fun isTempCancel(isTempCancel: Boolean) = apply { this.isTempCancel = isTempCancel }
    override fun bolusDelivered(bolusDelivered: Double) = apply { this.bolusDelivered = bolusDelivered }
    override fun queued(queued: Boolean) = apply { this.queued = queued }
}

/** The plugin with the emulator behind it, in real time with fast frames; the command queue is a stand-in. */
class YpsoPumpPluginTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pump = YpsoPumpEmulator(random = Random(21))
    private val emulator = YpsoEmulatorBleTransport(pump, scope = scope, callbackTimeoutMillis = 300, frameMillis = 1)
    private val writes = mutableListOf<YpsoCharacteristic>()
    private val transport: YpsoBleTransport = object : YpsoBleTransport by emulator {
        override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
            synchronized(writes) { writes += characteristic }
            return emulator.write(characteristic, value)
        }
    }
    private val stored = mutableMapOf<String, String>()
    private val preferences: Preferences = mock {
        on { get(any<StringNonPreferenceKey>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] ?: "" }
        on { put(any<StringNonPreferenceKey>(), any<String>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] = it.arguments[1] as String }
        on { remove(any<NonPreferenceKey>()) } doAnswer { stored.remove((it.arguments[0] as NonPreferenceKey).key); Unit }
    }
    private val rh: ResourceHelper = mock(defaultAnswer = { if (it.method.returnType == String::class.java) "text" else null })
    /** What the queue's CommandCustomCommand does when this plugin is the active pump. */
    private val runByThisPump: suspend (CustomCommand) -> PumpEnactResult = { plugin.executeCustomCommand(it) ?: FakeResult().success(true) }

    /** What it does when another pump is active: that pump answers null, and the queue makes it a success. */
    private val runByAnotherPump: suspend (CustomCommand) -> PumpEnactResult = { FakeResult().success(true).enacted(false) }
    private var reach: suspend (CustomCommand) -> PumpEnactResult = runByThisPump
    private var keyCheck: suspend (CustomCommand) -> PumpEnactResult = runByThisPump
    @Volatile private var keyCheckQueued = false
    private val commandQueue: CommandQueue = mock {
        onBlocking { customCommand(any()) } doSuspendableAnswer { invocation ->
            val command = invocation.arguments[0] as CustomCommand
            when (command) {
                is YpsoReadHistory     -> FakeResult().success(true)
                is YpsoReadSchedule    -> FakeResult().success(true)
                is YpsoReachForRemoval -> reach(command)
                else                   -> keyCheck(command)
            }
        }
        on { isCustomCommandInQueue(anyOrNull()) } doAnswer { keyCheckQueued }
    }
    private val notificationManager: NotificationManager = mock()
    private val pumpSync: PumpSync = mock()
    private val uel: UserEntryLogger = mock()
    private val store = MemorySessionStore()
    @Volatile private var onCommit: (StoredSession?) -> Unit = {}
    private val hookedStore = object : SessionStore by store {
        override fun commit(session: StoredSession?): Boolean {
            onCommit(session)
            return store.commit(session)
        }
    }
    private val plugin = YpsoPumpPlugin(
        app.aaps.shared.tests.AAPSLoggerTest(), rh, preferences, commandQueue, notificationManager, mock<BlePreCheck>(),
        transport, hookedStore, TestVault(), pumpSync, uel, mock<YpsoHistoryLedger> {
            on { tempBasalAttempts } doReturn mock()
            on { bolusAttempts } doReturn mock()
        }, mock<PersistenceLayer>(), mock<BolusProgressData>(), mock<ConcentrationHelper>(), { FakeResult() }
    )
    private val identity = YpsoIdentity(pump.serial, pump.address)

    @Volatile private var deselected = false

    init {
        plugin.elapsed = { System.nanoTime() / 1_000_000 }
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
        plugin.pluginDescription.enforce(EnforcedState.Disabled) { deselected }
    }

    /** Another pump was selected and this plugin's stop has not run yet, as between the switch and its scheduled onStop. */
    private fun deselectBeforeStop() {
        deselected = true
    }

    @AfterEach
    fun tearDown() = scope.cancel()

    private fun profile(): PumpProfile = mock { on { getBasalValues() } doReturn arrayOf(Profile.ProfileValue(0, 1.0)) }

    private fun connect() = runBlocking {
        plugin.connect("test")
        withTimeout(5_000) { while (!plugin.isConnected()) delay(10) }
    }

    private fun pair() = runBlocking {
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        assertThat(plugin.offerKey(pump.key)).isEqualTo(KeyOffer.Pending)
        connect()
        assertThat(plugin.verifyOfferedKey().success).isTrue()
        clearInvocations(pumpSync)
    }

    @Test
    fun `an extended bolus start sends nothing to the pump`() = runBlocking {
        pair()
        plugin.getPumpStatus("test")
        val commands = pump.state(linkUp = true).commands
        synchronized(writes) { writes.clear() }

        val result = plugin.setExtendedBolus(1.0, 30)
        assertThat(pump.state(linkUp = true).commands).isEqualTo(commands)
        assertThat(synchronized(writes) { writes.toList() }).isEmpty()
        val profileAnswer = plugin.setNewBasalProfile(profile())

        assertThat(result.success).isFalse()
        assertThat(listOf(result, profileAnswer).map { it.enacted }).containsExactly(false, false)
        assertThat(synchronized(writes) { writes.toSet() }).containsExactly(YpsoCharacteristic.SETTING_ID)
        assertThat(pump.state(linkUp = true).boluses).isEmpty()
        assertThat(pump.state(linkUp = true).tempBasal).isNull()
    }

    @Test
    fun `the pump description is the driver's own`() {
        val description = plugin.pumpDescription
        assertThat(description.pumpType).isEqualTo(PumpType.YPSOPUMP)
        assertThat(description.tempAbsoluteStep).isEqualTo(0.0)
        assertThat(description.supportsTDDs).isFalse()
        assertThat(description.needsManualTDDLoad).isFalse()
        assertThat(description.isRefillingCapable).isFalse()
        assertThat(description.isSetBasalProfileCapable).isFalse()
    }

    @Test
    fun `the status read reaches the pump state AAPS shows`() = runBlocking {
        pair()
        plugin.getPumpStatus("test")
        assertThat(plugin.isInitialized()).isTrue()
        assertThat(plugin.isSuspended()).isFalse()
        assertThat(plugin.reservoirLevel.value!!.cU).isWithin(1.0).of(160.0)
        assertThat(plugin.batteryLevel.value).isEqualTo(60)
        assertThat(plugin.serialNumber()).isEqualTo(pump.serial)

        pump.suspendOnPump(true)
        plugin.getPumpStatus("test")
        assertThat(plugin.isSuspended()).isTrue()

        emulator.reboot()
        connect()
        plugin.getPumpStatus("test")
        assertThat(plugin.reservoirLevel.value).isNull()
        assertThat(plugin.isSuspended()).isTrue()
    }

    @Test
    fun `code 140 raises an urgent alert`() = runBlocking {
        pair()
        pump.expireKey()

        plugin.getPumpStatus("test")

        verify(notificationManager).post(eq(NotificationId.PUMP_ERROR), any<String>(), eq(NotificationLevel.URGENT), any<Int>(), anyOrNull(), any(), anyOrNull())
        assertThat(plugin.isConfigured()).isFalse()
    }

    @Test
    fun `a removal that reaches the pump ends what AAPS counted and erases the pump`() = runBlocking {
        pair()

        plugin.removePump().join()

        verify(pumpSync).connectNewPump(true)
        verify(notificationManager, never()).post(eq(NotificationId.PUMP_UNREACHABLE), any<String>(), any(), any<Int>(), anyOrNull(), any(), anyOrNull())
        assertThat(store.session).isNull()
        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(plugin.isConfigured()).isFalse()
    }

    @Test
    fun `a removal that does not reach the pump removes it anyway and says so`() = runBlocking {
        pair()
        reach = { FakeResult().success(false) }

        plugin.removePump().join()

        verify(pumpSync).connectNewPump(true)
        verify(notificationManager).post(eq(NotificationId.PUMP_UNREACHABLE), any<String>(), eq(NotificationLevel.URGENT), any<Int>(), anyOrNull(), any(), anyOrNull())
        assertThat(store.session).isNull()
        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
    }

    @Test
    fun `a removal goes on when the screen that started it is gone`() = runBlocking {
        pair()
        val answer = CompletableDeferred<PumpEnactResult>()
        reach = { answer.await() }
        val screen = CoroutineScope(Job())
        val removal = CompletableDeferred<Job>()
        screen.launch { removal.complete(plugin.removePump()) }
        val job = removal.await()

        screen.cancel()
        answer.complete(FakeResult().success(false))
        job.join()

        verify(pumpSync).connectNewPump(true)
        assertThat(store.session).isNull()
    }

    @Test
    fun `a removal from the queue's own check uses a status read`() = runBlocking {
        pair()
        assertThat(plugin.executeCustomCommand(YpsoReachForRemoval("x"))!!.success).isTrue()
        emulator.setOutOfRange(true)
        assertThat(plugin.executeCustomCommand(YpsoReachForRemoval("x"))!!.success).isFalse()
    }

    @Test
    fun `pairing a pump, or another one, ends what AAPS counted from the one before`() = runBlocking {
        plugin.pairPump(identity, pump.name)
        verify(pumpSync).connectNewPump(true)
        plugin.pairPump(identity, pump.name)
        verify(pumpSync).connectNewPump(true)

        plugin.pairPump(YpsoIdentity("10000001", "EC:2A:F0:00:00:01"), "YpsoPump_10000001")
        verify(pumpSync, times(2)).connectNewPump(true)
    }

    @Test
    fun `pairing another pump drops the key of the one before`() = runBlocking {
        pair()
        plugin.pairPump(YpsoIdentity("10000001", "EC:2A:F0:00:00:01"), "YpsoPump_10000001")
        assertThat(store.session).isNull()
        assertThat(plugin.isConfigured()).isFalse()
    }

    @Test
    fun `a pump with a key is not initialized, nor suspended, until a status was read`() = runBlocking {
        pair()
        plugin.pairPump(identity, pump.name)
        assertThat(plugin.isConfigured()).isTrue()

        assertThat(plugin.isInitialized()).isFalse()
        assertThat(plugin.isSuspended()).isFalse()

        connect()
        plugin.getPumpStatus("test")
        assertThat(plugin.isInitialized()).isTrue()
    }

    @Test
    fun `asking to remove again while a removal runs starts no second one`() = runBlocking {
        pair()
        val answer = CompletableDeferred<PumpEnactResult>()
        var reaches = 0
        reach = {
            synchronized(this@YpsoPumpPluginTest) { reaches++ }
            answer.await()
        }

        val first = plugin.removePump()
        withTimeout(5_000) { while (synchronized(this@YpsoPumpPluginTest) { reaches } == 0) delay(10) }
        val second = plugin.removePump()
        answer.complete(FakeResult().success(true))
        first.join()
        second.join()

        assertThat(second).isSameInstanceAs(first)
        assertThat(reaches).isEqualTo(1)
        verify(pumpSync, times(1)).connectNewPump(true)
    }

    @Test
    fun `a key check the queue ends without running drops the offered key`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        assertThat(plugin.offerKey(pump.key)).isEqualTo(KeyOffer.Pending)
        keyCheck = { FakeResult().success(false).comment("timed out") }

        assertThat(plugin.verifyOfferedKey().success).isFalse()

        assertThat(plugin.isConfigured()).isFalse()
        assertThat(plugin.driver.checkOfferedKey()).isEqualTo(KeyCheck.NotChecked("no key offered"))
    }

    @Test
    fun `a key check whose caller is cancelled before it runs drops the offered key`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        val queued = CompletableDeferred<Unit>()
        keyCheck = {
            queued.complete(Unit)
            awaitCancellation()
        }
        val check = launch(Dispatchers.Default) { plugin.verifyOfferedKey() }
        queued.await()

        check.cancelAndJoin()

        assertThat(plugin.isConfigured()).isFalse()
    }

    @Test
    fun `a key check answered by another pump is not taken as verified`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        keyCheck = runByAnotherPump

        assertThat(plugin.verifyOfferedKey().success).isFalse()

        assertThat(store.session).isNull()
        assertThat(plugin.driver.hasKey).isFalse()
    }

    @Test
    fun `a removal answered by another pump is not taken as reached`() = runBlocking {
        pair()
        reach = runByAnotherPump

        plugin.removePump().join()

        verify(notificationManager).post(eq(NotificationId.PUMP_UNREACHABLE), any<String>(), eq(NotificationLevel.URGENT), any<Int>(), anyOrNull(), any(), anyOrNull())
        assertThat(store.session).isNull()
    }

    @Test
    fun `a removal that ends after the user switched to another pump leaves that pump's records alone`() = runBlocking {
        pair()
        val answer = CompletableDeferred<PumpEnactResult>()
        reach = { answer.await() }
        val removal = plugin.removePump()

        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        answer.complete(FakeResult().success(true).enacted(false))
        removal.join()

        verify(pumpSync, never()).connectNewPump(any())
        assertThat(store.session).isNull()
        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
    }

    @Test
    fun `a pump paired while a removal runs is kept when the removal ends`() = runBlocking {
        pair()
        val answer = CompletableDeferred<PumpEnactResult>()
        val reaching = CompletableDeferred<Unit>()
        reach = {
            reaching.complete(Unit)
            answer.await()
        }
        val removal = plugin.removePump()
        withTimeout(5_000) { reaching.await() }
        val other = YpsoIdentity("10000001", "EC:2A:F0:00:00:01")
        val pairing = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { plugin.pairPump(other, "YpsoPump_10000001") }
        assertThat(pairing.isActive).isTrue()
        assertThat(stored[YpsoStringNonKey.Address.key]).isEqualTo(pump.address)

        answer.complete(FakeResult().success(true))
        removal.join()
        pairing.join()

        assertThat(stored[YpsoStringNonKey.Address.key]).isEqualTo(other.address)
        assertThat(plugin.driver.address).isEqualTo(other.address)
    }

    @Test
    fun `starting the plugin loads the paired pump and stopping it lets go`() = runBlocking {
        pair()
        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        assertThat(plugin.driver.address).isNull()
        assertThat(plugin.isConfigured()).isFalse()

        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)

        assertThat(plugin.driver.address).isEqualTo(pump.address)
        assertThat(plugin.driver.hasKey).isTrue()
    }

    @Test
    fun `a profile write is refused with its own reason, not as a refused delivery`() = runBlocking {
        whenever(rh.gs(R.string.ypsopump_basal_not_read)).thenReturn("not read yet")

        val result = plugin.setNewBasalProfile(profile())

        assertThat(result.success).isFalse()
        assertThat(result.comment).isEqualTo("not read yet")
    }

    @Test
    fun `a pairing that waited for a removal pairs nothing once YpsoPump is no longer the selected pump`() = runBlocking {
        pair()
        val answer = CompletableDeferred<PumpEnactResult>()
        val reaching = CompletableDeferred<Unit>()
        reach = {
            reaching.complete(Unit)
            answer.await()
        }
        val removal = plugin.removePump()
        withTimeout(5_000) { reaching.await() }
        val other = YpsoIdentity("10000001", "EC:2A:F0:00:00:01")
        val pairing = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { plugin.pairPump(other, "YpsoPump_10000001") }
        assertThat(stored[YpsoStringNonKey.Address.key]).isEqualTo(pump.address)

        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        answer.complete(FakeResult().success(true))
        removal.join()

        assertThat(pairing.await()).isFalse()
        verify(pumpSync, never()).connectNewPump(any())
        assertThat(plugin.driver.address).isNull()
        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
    }

    @Test
    fun `a key check left queued by a cancelled caller neither checks nor drops a key offered after it`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(ByteArray(32) { 1 })
        val queued = CompletableDeferred<CustomCommand>()
        keyCheck = {
            queued.complete(it)
            awaitCancellation()
        }
        val caller = launch(Dispatchers.Default) { plugin.verifyOfferedKey() }
        val stale = queued.await()
        caller.cancelAndJoin()
        assertThat(plugin.offerKey(pump.key)).isEqualTo(KeyOffer.Pending)
        connect()

        assertThat(plugin.executeCustomCommand(stale)!!.success).isFalse()

        assertThat(store.session).isNull()
        assertThat(plugin.isConfigured()).isTrue()
    }

    @Test
    fun `a key check that ends unrun after another key was offered leaves that key offered`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(ByteArray(32) { 1 })
        val queued = CompletableDeferred<Unit>()
        val release = CompletableDeferred<PumpEnactResult>()
        keyCheck = {
            queued.complete(Unit)
            release.await()
        }
        val first = launch(Dispatchers.Default) { plugin.verifyOfferedKey() }
        queued.await()

        plugin.offerKey(pump.key)
        release.complete(FakeResult().success(false))
        first.join()

        assertThat(plugin.isConfigured()).isTrue()
    }

    @Test
    fun `a key check asked for while another is queued waits for it, then checks its own key`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(ByteArray(32) { 1 })
        val queued = CompletableDeferred<Unit>()
        val release = CompletableDeferred<PumpEnactResult>()
        var calls = 0
        keyCheck = { command ->
            when {
                keyCheckQueued -> FakeResult().success(false).comment("executing right now")
                synchronized(this@YpsoPumpPluginTest) { calls++ } == 0 -> {
                    keyCheckQueued = true
                    queued.complete(Unit)
                    release.await().also { keyCheckQueued = false }
                }

                else -> runByThisPump(command)
            }
        }
        val first = launch(Dispatchers.Default) { plugin.verifyOfferedKey() }
        queued.await()
        plugin.offerKey(pump.key)
        connect()

        val second = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { plugin.verifyOfferedKey() }
        assertThat(second.isActive).isTrue()
        release.complete(FakeResult().success(false))
        first.join()

        assertThat(second.await().success).isTrue()
        assertThat(store.session).isNotNull()
    }

    @Test
    fun `a removal while the phone has no bond with the pump removes it at once and says it was not reached`() = runBlocking {
        pair()
        var reaches = 0
        reach = {
            reaches++
            runByThisPump(it)
        }
        emulator.adapter.removeBond(pump.address)

        plugin.removePump().join()

        assertThat(reaches).isEqualTo(0)
        verify(notificationManager).post(eq(NotificationId.PUMP_UNREACHABLE), any<String>(), eq(NotificationLevel.URGENT), any<Int>(), anyOrNull(), any(), anyOrNull())
        verify(pumpSync).connectNewPump(true)
        assertThat(store.session).isNull()
        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
    }

    @Test
    fun `a removal while YpsoPump is not the selected pump erases the stored key without trying the pump`() = runBlocking {
        pair()
        var reaches = 0
        reach = {
            reaches++
            runByAnotherPump(it)
        }
        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        assertThat(store.session).isNotNull()

        plugin.removePump().join()

        assertThat(reaches).isEqualTo(0)
        verify(notificationManager).post(eq(NotificationId.PUMP_UNREACHABLE), any<String>(), eq(NotificationLevel.URGENT), any<Int>(), anyOrNull(), any(), anyOrNull())
        verify(pumpSync, never()).connectNewPump(any())
        assertThat(store.session).isNull()
        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
    }

    @Test
    fun `a removal is shown as running until it ends`() = runBlocking {
        pair()
        val answer = CompletableDeferred<PumpEnactResult>()
        val reaching = CompletableDeferred<Unit>()
        reach = {
            reaching.complete(Unit)
            answer.await()
        }
        assertThat(plugin.removing.value).isFalse()

        val removal = plugin.removePump()
        assertThat(plugin.removing.value).isTrue()
        withTimeout(5_000) { reaching.await() }
        assertThat(plugin.removing.value).isTrue()
        answer.complete(FakeResult().success(true))
        removal.join()

        assertThat(plugin.removing.value).isFalse()
    }

    @Test
    fun `a pairing left before its key was verified is undone without trying the pump or raising an alarm`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        clearInvocations(commandQueue)

        plugin.abandonPairing(identity)

        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(stored[YpsoStringNonKey.Name.key]).isNull()
        assertThat(plugin.driver.address).isNull()
        assertThat(plugin.isConfigured()).isFalse()
        verify(commandQueue, never()).customCommand(any())
        verify(notificationManager, never()).post(any<NotificationId>(), any<String>(), any(), any<Int>(), anyOrNull(), any(), anyOrNull())
        verifyNoInteractions(uel)
    }

    @Test
    fun `undoing a pairing leaves a pump paired since alone`() = runBlocking {
        pair()

        plugin.abandonPairing(YpsoIdentity("10000001", "EC:2A:F0:00:00:01"))

        assertThat(stored[YpsoStringNonKey.Address.key]).isEqualTo(pump.address)
        assertThat(store.session).isNotNull()
        assertThat(plugin.driver.hasKey).isTrue()
    }

    @Test
    fun `undoing a pairing leaves a pump with a stored key alone`() = runBlocking {
        pair()

        plugin.abandonPairing(identity)

        assertThat(stored[YpsoStringNonKey.Address.key]).isEqualTo(pump.address)
        assertThat(store.session).isNotNull()
        assertThat(plugin.driver.hasKey).isTrue()
    }

    @Test
    fun `undoing a pairing while a removal runs leaves the removal to finish`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        val answer = CompletableDeferred<PumpEnactResult>()
        val reaching = CompletableDeferred<Unit>()
        reach = {
            reaching.complete(Unit)
            answer.await()
        }
        val removal = plugin.removePump()
        withTimeout(5_000) { reaching.await() }

        plugin.abandonPairing(identity)

        assertThat(stored[YpsoStringNonKey.Address.key]).isEqualTo(pump.address)
        answer.complete(FakeResult().success(false))
        removal.join()
        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
    }

    @Test
    fun `a removal with no pump stored tries no pump`() = runBlocking {
        var reaches = 0
        reach = {
            reaches++
            runByThisPump(it)
        }

        plugin.removePump().join()

        assertThat(reaches).isEqualTo(0)
    }

    @Test
    fun `a key check refused because YpsoPump is not the selected pump drops the offered key`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        deselectBeforeStop()

        assertThat(plugin.verifyOfferedKey().success).isFalse()

        assertThat(plugin.isConfigured()).isFalse()
        assertThat(plugin.driver.offered).isNull()
    }

    @Test
    fun `a key check asked for while YpsoPump is not the selected pump does not wait for an earlier one`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        keyCheckQueued = true
        deselectBeforeStop()

        val result = withTimeout(2_000) { plugin.verifyOfferedKey() }

        assertThat(result.success).isFalse()
        assertThat(plugin.driver.offered).isNull()
    }

    @Test
    fun `a key check with no key offered says that no key is waiting`() = runBlocking {
        whenever(rh.gs(R.string.ypsopump_key_none_offered)).thenReturn("no key waiting")
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)

        val result = plugin.verifyOfferedKey()

        assertThat(result.success).isFalse()
        assertThat(result.comment).isEqualTo("no key waiting")
    }

    @Test
    fun `a key check while YpsoPump is not the selected pump queues nothing`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        deselectBeforeStop()
        clearInvocations(commandQueue)

        val result = plugin.verifyOfferedKey()

        verify(commandQueue, never()).customCommand(any())
        assertThat(result.success).isFalse()
    }

    @Test
    fun `a stored key is known whether or not the plugin runs`() = runBlocking {
        assertThat(plugin.storesKey()).isFalse()
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        assertThat(plugin.storesKey()).isFalse()

        pair()
        assertThat(plugin.storesKey()).isTrue()
        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        assertThat(plugin.storesKey()).isTrue()
    }

    @Test
    fun `a removal asked for after another pump was selected, before this one stopped, does not try the pump`() = runBlocking {
        pair()
        var reaches = 0
        reach = {
            reaches++
            runByAnotherPump(it)
        }
        deselectBeforeStop()

        plugin.removePump().join()

        assertThat(reaches).isEqualTo(0)
        verify(notificationManager).post(eq(NotificationId.PUMP_UNREACHABLE), any<String>(), eq(NotificationLevel.URGENT), any<Int>(), anyOrNull(), any(), anyOrNull())
        assertThat(store.session).isNull()
    }

    private fun awaitAThreadBlockedOnALockHeldHere() {
        val threads = ManagementFactory.getThreadMXBean()
        val here = Thread.currentThread().id
        val deadline = System.nanoTime() + 5_000_000_000
        while (threads.getThreadInfo(threads.allThreadIds).none { it?.lockOwnerId == here }) {
            check(System.nanoTime() < deadline) { "no thread came to a lock held here" }
            Thread.yield()
        }
    }

    @Test
    fun `a start that comes while a removal erases the pump does not bring the pump back`() = runBlocking {
        pair()
        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        var starter: Thread? = null
        onCommit = { session ->
            if (session == null && starter == null) {
                starter = Thread { plugin.setPluginEnabledBlocking(PluginType.PUMP, true) }.also { it.start() }
                awaitAThreadBlockedOnALockHeldHere()
            }
        }

        plugin.removePump().join()
        starter!!.join()

        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(plugin.driver.address).isNull()
    }

    @Test
    fun `a key check that waited for an earlier one queues nothing once YpsoPump is no longer the selected pump`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        keyCheckQueued = true
        val check = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { plugin.verifyOfferedKey() }

        deselectBeforeStop()
        keyCheckQueued = false
        val result = check.await()

        verify(commandQueue, never()).customCommand(any())
        assertThat(result.success).isFalse()
    }

    @Test
    fun `a key check that waited for an earlier one queues nothing once its key was dropped`() = runBlocking {
        whenever(rh.gs(R.string.ypsopump_key_none_offered)).thenReturn("no key waiting")
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        keyCheckQueued = true
        val check = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { plugin.verifyOfferedKey() }

        plugin.abandonPairing(identity)
        keyCheckQueued = false
        val result = check.await()

        verify(commandQueue, never()).customCommand(any())
        assertThat(result.comment).isEqualTo("no key waiting")
    }

    @Test
    fun `a key check whose caller is cancelled while it waits for an earlier one drops its key`() = runBlocking {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        keyCheckQueued = true
        val check = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { plugin.verifyOfferedKey() }

        check.cancelAndJoin()
        keyCheckQueued = false

        verify(commandQueue, never()).customCommand(any())
        assertThat(plugin.isConfigured()).isFalse()
    }

    @Test
    fun `a pairing whose caller is cancelled while it waits for a removal pairs nothing`() = runBlocking {
        pair()
        val answer = CompletableDeferred<PumpEnactResult>()
        val reaching = CompletableDeferred<Unit>()
        reach = {
            reaching.complete(Unit)
            answer.await()
        }
        val removal = plugin.removePump()
        withTimeout(5_000) { reaching.await() }
        val other = YpsoIdentity("10000001", "EC:2A:F0:00:00:01")
        val pairing = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { plugin.pairPump(other, "YpsoPump_10000001") }

        pairing.cancelAndJoin()
        answer.complete(FakeResult().success(true))
        removal.join()

        assertThat(stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(plugin.driver.address).isNull()
    }
}
