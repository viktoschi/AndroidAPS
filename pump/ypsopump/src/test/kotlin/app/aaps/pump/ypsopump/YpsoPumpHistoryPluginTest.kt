package app.aaps.pump.ypsopump

import androidx.room.Room
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.insulin.ConcentrationHelper
import app.aaps.core.interfaces.logging.UserEntryLogger
import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.notifications.NotificationAction
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.pump.BlePreCheck
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.queue.CustomCommand
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.keys.interfaces.NonPreferenceKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.StringNonPreferenceKey
import app.aaps.pump.ypsopump.driver.YpsoIdentity
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator
import app.aaps.pump.ypsopump.history.FakeAaps
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.ScanFrom
import app.aaps.pump.ypsopump.history.pumpId
import app.aaps.pump.ypsopump.keys.YpsoStringNonKey
import app.aaps.pump.ypsopump.history.YpsoHistoryDatabase
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.shared.tests.AAPSLoggerTest
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random

/**
 * The plugin's history command on the emulator, with the phone's and the pump's time virtual and the frames instant, its
 * ledger on a Room database in a file.
 * The command queue keeps a queued [YpsoReadHistory] waiting, as the real one does until the status command has ended;
 * the test then runs it as the queue would.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoPumpHistoryPluginTest {

    private val context = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var phone = START
    private val pump = YpsoPumpEmulator(clock = { phone }, random = Random(31))
    private val other = YpsoPumpEmulator(clock = { phone }, random = Random(32))
    private val emulator = YpsoEmulatorBleTransport(pump, scope = scope, callbackTimeoutMillis = 300, frameMillis = 0)
    private val stored = mutableMapOf<String, String>()
    private val preferences: Preferences = mock {
        on { get(any<StringNonPreferenceKey>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] ?: "" }
        on { put(any<StringNonPreferenceKey>(), any<String>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] = it.arguments[1] as String }
        on { remove(any<NonPreferenceKey>()) } doAnswer { stored.remove((it.arguments[0] as NonPreferenceKey).key); Unit }
    }
    private val rh: ResourceHelper = mock(defaultAnswer = { call ->
        if (call.method.returnType == String::class.java) call.arguments.joinToString(" ") { arg -> (arg as? Array<*>)?.joinToString(" ") ?: arg.toString() } else null
    })
    private val queued = mutableListOf<YpsoReadHistory>()
    private val commandQueue: CommandQueue = mock {
        onBlocking { customCommand(any()) } doSuspendableAnswer { call ->
            when (val command = call.arguments[0] as CustomCommand) {
                is YpsoReadHistory -> {
                    synchronized(queued) { queued += command }
                    awaitCancellation()
                }

                is YpsoReadSchedule -> FakeResult().success(true)
                else               -> plugin.executeCustomCommand(command) ?: FakeResult().success(true)
            }
        }
        on { isCustomCommandInQueue(anyOrNull()) } doAnswer { synchronized(queued) { queued.isNotEmpty() } }
        on { isCustomCommandRunning(anyOrNull()) } doAnswer { runningCheck?.invoke() ?: historyRunning }
    }
    @Volatile private var historyRunning = false
    @Volatile private var runningCheck: (() -> Boolean)? = null
    private val notificationManager: NotificationManager = mock()
    private val aaps = FakeAaps().also { it.now = { phone } }
    private val database = Room.databaseBuilder(context, YpsoHistoryDatabase::class.java, FILE).allowMainThreadQueries().build()
    private val ledger = YpsoHistoryLedger(database)
    private val plugin = YpsoPumpPlugin(
        AAPSLoggerTest(), rh, preferences, commandQueue, notificationManager, mock<BlePreCheck>(),
        emulator, MemorySessionStore(), TestVault(), aaps, mock<UserEntryLogger>(), ledger, aaps.persistence, mock<BolusProgressData>(), mock<ConcentrationHelper>(), { FakeResult() }
    )

    init {
        plugin.now = { phone }
        plugin.elapsed = { phone }
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
    }

    @After
    fun tearDown() {
        scope.cancel()
        database.close()
        context.deleteDatabase(FILE)
    }

    private fun pair(with: YpsoPumpEmulator = pump) = runBlocking {
        emulator.adapter.createBond(with.address)
        assertThat(plugin.pairPump(YpsoIdentity(with.serial, with.address), with.name)).isTrue()
        plugin.offerKey(with.key)
        connect()
        assertThat(plugin.verifyOfferedKey().success).isTrue()
    }

    private suspend fun connect() {
        plugin.connect("test")
        withTimeout(5_000) { while (!plugin.isConnected() || plugin.isConnecting()) delay(10) }
    }

    /** The status command, and the history command it queued, run as the queue runs them. */
    private fun statusAndHistory(): HistoryOutcome = runBlocking {
        if (!plugin.isConnected()) connect()
        plugin.getPumpStatus("test")
        val command = synchronized(queued) { queued.removeAt(0).also { check(queued.isEmpty()) } }
        assertThat(plugin.executeCustomCommand(command)!!.success).isEqualTo(command.outcome is HistoryOutcome.Read)
        command.outcome!!
    }

    /** A standard bolus on the pump's menu, the phone's time moved on by seconds until it ended; the time it began. */
    private fun bolusOnPump(units: Double): Long {
        val at = phone
        assertThat(pump.bolusOnPump(units)).isTrue()
        repeat(MAX_BOLUS_SECONDS) {
            if (!pump.state(linkUp = true).bolusRunning) return at
            phone += 1_000
        }
        error("the bolus never ended")
    }

    @Test
    fun `a status read queues one history read before it ends, and none while one is queued`() = runBlocking<Unit> {
        pair()
        plugin.getPumpStatus("test")
        assertThat(synchronized(queued) { queued.size }).isEqualTo(1)

        plugin.getPumpStatus("test")
        assertThat(synchronized(queued) { queued.size }).isEqualTo(1)
        verify(commandQueue, times(1)).customCommand(argThat { this is YpsoReadHistory })
    }

    @Test
    fun `a status read that did not reach the pump queues no history read`() = runBlocking<Unit> {
        pair()
        plugin.disconnect("test")
        withTimeout(5_000) { while (plugin.isConnected()) delay(10) }

        plugin.getPumpStatus("test")

        assertThat(synchronized(queued) { queued.size }).isEqualTo(0)
    }

    @Test
    fun `the queued command imports a bolus given on the pump, once, at its time`() {
        pair()
        assertThat(statusAndHistory()).isInstanceOf(HistoryOutcome.Read::class.java)
        val at = bolusOnPump(1.5)

        statusAndHistory()
        statusAndHistory()

        val bolus = aaps.boluses.values.single()
        assertThat(bolus.amount).isEqualTo(1.5)
        assertThat(bolus.timestamp - at).isIn(-1_000L..1_000L)
        assertThat(bolus.serial).isEqualTo(pump.serial)
    }

    @Test
    fun `a square bolus AAPS does not take and a pump clock off reach the user as notifications`() {
        pair()
        statusAndHistory()
        assertThat(pump.driftClock(10 * 60_000L)).isTrue()
        aaps.registeredFrom = Long.MAX_VALUE
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()

        statusAndHistory()

        verify(notificationManager).post(eq(NotificationId.PUMP_SYNC_ERROR), any<String>(), eq(NotificationLevel.IMPORTANT), eq(0), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
        verify(notificationManager).post(eq(NotificationId.PUMP_WARNING), any<String>(), eq(NotificationLevel.NORMAL), eq(0), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
    }

    @Test
    fun `a square bolus running on the pump is in AAPS as programmed, and its end corrects that record`() {
        pair()
        statusAndHistory()
        val at = phone
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()
        statusAndHistory()
        val square = aaps.extended.getValue(runningRowId())
        assertExtended(square, at, 1.0, 30)

        phone += 30 * 60_000L + 1_000L
        statusAndHistory()
        assertThat(aaps.extended.values.single()).isSameInstanceAs(square)
        assertExtended(square, at, 1.0, 30)

        val cutAt = phone
        assertThat(pump.squareBolusOnPump(1.2, 60)).isTrue()
        statusAndHistory()
        val cut = aaps.extended.getValue(runningRowId())
        assertExtended(cut, cutAt, 1.2, 60)
        phone += 20 * 60_000L
        assertThat(pump.suspendOnPump(true)).isTrue()
        statusAndHistory()
        assertThat(aaps.extended.values).containsExactly(square, cut).inOrder()
        assertExtended(cut, cutAt, 0.43, 20)
        verify(notificationManager, never()).post(eq(NotificationId.PUMP_SYNC_ERROR), any<String>(), any(), any(), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
    }

    @Test
    fun `a combination bolus running on the pump is in AAPS as programmed, and its end corrects those records`() {
        pair()
        statusAndHistory()
        val at = phone
        assertThat(pump.combinationBolusOnPump(1.0, 0.4, 15)).isTrue()
        statusAndHistory()
        val id = runningRowId()
        assertBolus(aaps.boluses.getValue(id), at, 0.4)
        assertExtended(aaps.extended.getValue(id), at, 0.6, 15)

        phone += 15 * 60_000L + 1_000L
        statusAndHistory()
        assertThat(aaps.boluses.keys).containsExactly(id)
        assertThat(aaps.extended.keys).containsExactly(id)
        assertBolus(aaps.boluses.getValue(id), at, 0.4)
        assertExtended(aaps.extended.getValue(id), at, 0.6, 15)

        val cutAt = phone
        assertThat(pump.combinationBolusOnPump(2.0, 0.5, 30)).isTrue()
        statusAndHistory()
        val cut = runningRowId()
        assertBolus(aaps.boluses.getValue(cut), cutAt, 0.5)
        assertExtended(aaps.extended.getValue(cut), cutAt, 1.5, 30)
        phone += 10 * 60_000L
        assertThat(pump.suspendOnPump(true)).isTrue()
        statusAndHistory()
        assertThat(aaps.boluses.keys).containsExactly(id, cut).inOrder()
        assertThat(aaps.extended.keys).containsExactly(id, cut).inOrder()
        assertBolus(aaps.boluses.getValue(cut), cutAt, 0.5)
        assertExtended(aaps.extended.getValue(cut), cutAt, 0.45, 10)
    }

    /** The pump id of the newest square or combination bolus row the ledger holds, running or finished. */
    private fun runningRowId(): Long = ledger.newestOfTypes(pump.serial, listOf(1, 3, 17, 18))!!.key.pumpId

    private fun assertExtended(record: FakeAaps.Extended, at: Long, units: Double, minutes: Int) {
        assertThat(record.amount).isWithin(1e-9).of(units)
        assertThat(record.duration).isEqualTo(minutes * 60_000L)
        assertThat(record.timestamp - at).isIn(-1_000L..1_000L)
    }

    private fun assertBolus(record: FakeAaps.Bolus, at: Long, units: Double) {
        assertThat(record.amount).isWithin(1e-9).of(units)
        assertThat(record.timestamp - at).isIn(-1_000L..1_000L)
    }

    @Test
    fun `a removed pump takes its history along, and paired again it anchors afresh and imports nothing older`() {
        pair()
        statusAndHistory()
        bolusOnPump(1.0)
        statusAndHistory()
        assertThat(ledger.next(pump.serial)).isNotEqualTo(ScanFrom.Newest)
        bolusOnPump(2.0)
        // Status shows a bolus delivering for a moment after its end.
        phone += 1_000

        runBlocking { plugin.removePump().join() }
        assertThat(ledger.next(pump.serial)).isEqualTo(ScanFrom.Newest)
        assertThat(ledger.rowCount(pump.serial)).isEqualTo(0)

        pair()
        statusAndHistory()
        statusAndHistory()
        assertThat(aaps.boluses.values.map { it.amount }).containsExactly(1.0)
    }

    /** A history read runs from now on; each time the queue is asked whether one runs is sent. Asked twice, the asker is in its wait. */
    private fun runningAsked(): Channel<Unit> {
        historyRunning = true
        return Channel<Unit>(Channel.UNLIMITED).also { asked -> runningCheck = { asked.trySend(Unit); historyRunning } }
    }

    @Test
    fun `a removal waits for a running history read, and takes back what the history said`() = runBlocking<Unit> {
        pair()
        statusAndHistory()
        aaps.registeredFrom = Long.MAX_VALUE
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()
        statusAndHistory()
        val asked = runningAsked()

        val removal = plugin.removePump()
        withTimeout(5_000) { repeat(2) { asked.receive() } }
        assertThat(plugin.identity).isNotNull()
        assertThat(ledger.next(pump.serial)).isNotEqualTo(ScanFrom.Newest)

        historyRunning = false
        removal.join()
        assertThat(plugin.identity).isNull()
        assertThat(stored).doesNotContainKey(YpsoStringNonKey.Name.key)
        assertThat(ledger.next(pump.serial)).isEqualTo(ScanFrom.Newest)
        verify(notificationManager).dismiss(NotificationId.PUMP_SYNC_ERROR)
    }

    @Test
    fun `a pairing in place of the pump waits for its running history read`() = runBlocking<Unit> {
        pair()
        statusAndHistory()
        val asked = runningAsked()

        val pairing = launch(Dispatchers.Default) { plugin.pairPump(YpsoIdentity(other.serial, other.address), other.name) }
        withTimeout(5_000) { repeat(2) { asked.receive() } }
        assertThat(plugin.identity?.serial).isEqualTo(pump.serial)
        assertThat(ledger.next(pump.serial)).isNotEqualTo(ScanFrom.Newest)

        historyRunning = false
        pairing.join()
        assertThat(plugin.identity?.serial).isEqualTo(other.serial)
        assertThat(ledger.next(pump.serial)).isEqualTo(ScanFrom.Newest)
    }

    /**
     * [command] starts on the queue's thread right after the first check found no history read running, and is held at
     * its first record for AAPS until the pump has been forgotten and the plugin either checks the queue again or tells
     * AAPS of a new pump: the latest it can be let go in either order.
     */
    private inner class ReadStartingBehindTheCheck(command: YpsoReadHistory) {

        private val held = CompletableDeferred<Unit>()
        private val forgotten = CompletableDeferred<Unit>()
        private var checks = 0
        lateinit var read: Job

        init {
            aaps.beforeCall = {
                held.complete(Unit)
                forgotten.await()
            }
            aaps.afterNewPump = { forgotten.complete(Unit) }
            runningCheck = {
                if (checks++ == 0) {
                    historyRunning = true
                    read = scope.launch {
                        try {
                            plugin.executeCustomCommand(command)
                        } finally {
                            historyRunning = false
                        }
                    }
                    runBlocking { withTimeout(30_000) { held.await() } }
                    false
                } else {
                    if (plugin.identity?.serial != pump.serial) forgotten.complete(Unit)
                    historyRunning
                }
            }
        }
    }

    private fun queuedHistoryRead(): YpsoReadHistory = runBlocking {
        plugin.getPumpStatus("test")
        synchronized(queued) { queued.removeAt(0).also { check(queued.isEmpty()) } }
    }

    @Test
    fun `a history read that starts as a removal passes its wait leaves AAPS with no record of the removed pump after the change`() = runBlocking<Unit> {
        pair()
        statusAndHistory()
        bolusOnPump(1.0)
        val late = ReadStartingBehindTheCheck(queuedHistoryRead())

        plugin.removePump().join()
        late.read.join()

        assertThat(plugin.identity).isNull()
        assertThat(aaps.registeredSerial).isNotEqualTo(pump.serial)
        assertThat(aaps.serialsSinceNewPump()).doesNotContain(pump.serial)
        assertThat(aaps.journal).contains(FakeAaps.NEW_PUMP)
    }

    @Test
    fun `a history read that starts as a pairing in place of the pump passes its wait leaves AAPS with no record of the replaced pump after the change`() = runBlocking<Unit> {
        pair()
        statusAndHistory()
        bolusOnPump(1.0)
        val late = ReadStartingBehindTheCheck(queuedHistoryRead())

        assertThat(plugin.pairPump(YpsoIdentity(other.serial, other.address), other.name)).isTrue()
        late.read.join()

        assertThat(plugin.identity?.serial).isEqualTo(other.serial)
        assertThat(aaps.registeredSerial).isNotEqualTo(pump.serial)
        assertThat(aaps.serialsSinceNewPump()).doesNotContain(pump.serial)
        assertThat(aaps.journal).contains(FakeAaps.NEW_PUMP)
    }

    @Test
    fun `a pump paired in place of another takes the other's history along, and what it told the user`() {
        pair()
        statusAndHistory()
        aaps.registeredFrom = Long.MAX_VALUE
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()
        statusAndHistory()
        assertThat(ledger.next(pump.serial)).isNotEqualTo(ScanFrom.Newest)

        runBlocking { assertThat(plugin.pairPump(YpsoIdentity(other.serial, other.address), other.name)).isTrue() }

        assertThat(ledger.next(pump.serial)).isEqualTo(ScanFrom.Newest)
        assertThat(ledger.rowCount(pump.serial)).isEqualTo(0)
        verify(notificationManager).dismiss(NotificationId.PUMP_SYNC_ERROR)
    }

    @Test
    fun `a history read queued before the plugin stopped reads nothing`() = runBlocking<Unit> {
        pair()
        statusAndHistory()
        bolusOnPump(1.0)
        plugin.getPumpStatus("test")
        val command = synchronized(queued) { queued.removeAt(0) }

        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        assertThat(plugin.executeCustomCommand(command)!!.success).isFalse()

        assertThat(command.outcome).isInstanceOf(HistoryOutcome.NotRead::class.java)
        assertThat(aaps.boluses).isEmpty()
    }

    private companion object {

        const val FILE = "ypso_history_plugin_test.db"
        const val MAX_BOLUS_SECONDS = 60
        val START: Long = LocalDateTime.of(2026, 12, 15, 6, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
