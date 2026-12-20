package app.aaps.pump.ypsopump

import androidx.room.Room
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.insulin.ConcentrationHelper
import app.aaps.core.interfaces.logging.UserEntryLogger
import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.plugin.EnforcedState
import app.aaps.core.interfaces.notifications.NotificationAction
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.BlePreCheck
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpProfile
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.queue.CustomCommand
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.keys.interfaces.NonPreferenceKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.StringNonPreferenceKey
import app.aaps.pump.ypsopump.basal.ScheduleRead
import app.aaps.pump.ypsopump.driver.YpsoIdentity
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator
import app.aaps.pump.ypsopump.history.FakeAaps
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.ScanRadio
import app.aaps.pump.ypsopump.history.YpsoHistoryDatabase
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTING_VALUE
import app.aaps.shared.tests.AAPSLoggerTest
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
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
import kotlin.random.Random

/**
 * The plugin's schedule command on the emulator in real time with instant frames. The command queue keeps the history
 * and schedule commands queued, as the real one does until the command that queued them has ended; the test then runs
 * them in the queue's order. The scenario harness has no YpsoPump adapter yet, so this stands for a scenario.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoPumpSchedulePluginTest {

    private val context = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pump = YpsoPumpEmulator(random = Random(41))
    private val other = YpsoPumpEmulator(random = Random(42))
    private val emulator = YpsoEmulatorBleTransport(pump, scope = scope, callbackTimeoutMillis = 300, frameMillis = 0)
    private val radio = ScanRadio(emulator)
    private val stored = mutableMapOf<String, String>()
    private val preferences: Preferences = mock {
        on { get(any<StringNonPreferenceKey>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] ?: "" }
        on { put(any<StringNonPreferenceKey>(), any<String>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] = it.arguments[1] as String }
        on { remove(any<NonPreferenceKey>()) } doAnswer { stored.remove((it.arguments[0] as NonPreferenceKey).key); Unit }
    }
    private val rh: ResourceHelper = mock(defaultAnswer = { call ->
        if (call.method.returnType == String::class.java) call.arguments.joinToString(" ") { arg -> (arg as? Array<*>)?.joinToString(" ") ?: arg.toString() } else null
    })
    private val queued = mutableListOf<CustomCommand>()
    private val commandQueue: CommandQueue = mock {
        onBlocking { customCommand(any()) } doSuspendableAnswer { call ->
            when (val command = call.arguments[0] as CustomCommand) {
                is YpsoReadHistory, is YpsoReadSchedule -> {
                    synchronized(queued) { queued += command }
                    awaitCancellation()
                }

                else                                    -> plugin.executeCustomCommand(command) ?: FakeResult().success(true)
            }
        }
        on { isCustomCommandInQueue(anyOrNull()) } doAnswer { call -> synchronized(queued) { queued.any { (call.arguments[0] as kotlin.reflect.KClass<*>).isInstance(it) } } }
        on { isCustomCommandRunning(anyOrNull()) } doAnswer { false }
    }
    private val notificationManager: NotificationManager = mock()
    private val aaps = FakeAaps()
    private val database = Room.databaseBuilder(context, YpsoHistoryDatabase::class.java, FILE).allowMainThreadQueries().build()
    private val ledger = YpsoHistoryLedger(database)
    private val plugin = YpsoPumpPlugin(
        AAPSLoggerTest(), rh, preferences, commandQueue, notificationManager, mock<BlePreCheck>(),
        radio, MemorySessionStore(), TestVault(), aaps, mock<UserEntryLogger>(), ledger, aaps.persistence, mock<BolusProgressData>(), mock<ConcentrationHelper>(), { FakeResult() }
    )

    init {
        plugin.elapsed = { System.nanoTime() / 1_000_000 }
        pump.switchProgramOnPump(BasalProgram.A)
        repeat(24) { hour ->
            pump.setHourlyRateOnPump(BasalProgram.A, hour, A[hour] / 100.0)
            pump.setHourlyRateOnPump(BasalProgram.B, hour, B[hour] / 100.0)
        }
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
        plugin.pluginDescription.enforce(EnforcedState.Disabled) { deselected }
    }

    /** Another pump was selected and this plugin's stop has not run yet. */
    @Volatile private var deselected = false

    @After
    fun tearDown() {
        scope.cancel()
        database.close()
        context.deleteDatabase(FILE)
    }

    private fun profile(rates: List<Int>): PumpProfile = mock {
        on { getBasalValues() } doReturn rates.mapIndexed { hour, rate -> Profile.ProfileValue(hour * 3600, rate / 100.0) }.toTypedArray()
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

    private fun queuedNames(): List<String> = synchronized(queued) { queued.map { it::class.simpleName!! } }

    /** Runs the commands waiting in the queue, in order, as the queue would; those they queue run after them. */
    private fun runQueue(): List<String> = runBlocking {
        val ran = mutableListOf<String>()
        while (true) {
            val command = synchronized(queued) { queued.removeFirstOrNull() } ?: break
            if (!plugin.isConnected()) connect()
            plugin.executeCustomCommand(command)
            ran += command::class.simpleName!!
        }
        ran
    }

    private fun status(): List<String> = runBlocking {
        if (!plugin.isConnected()) connect()
        plugin.getPumpStatus("test")
        runQueue()
    }

    private fun paired(): Unit = run {
        pair()
        assertThat(runQueue()).containsExactly("YpsoReadSchedule")
        assertThat(status()).containsExactly("YpsoReadHistory")
        assertThat(plugin.isThisProfileSet(profile(A))).isTrue()
    }

    /** A profile switch AAPS asks for, which tells a mismatch; the history read it queues is left out. */
    private fun ask(rates: List<Int>): PumpEnactResult = runBlocking { plugin.setNewBasalProfile(profile(rates)) }.also { synchronized(queued) { queued.clear() } }

    private fun verifyMismatch(times: Int) =
        verify(notificationManager, times(times)).post(eq(NotificationId.PUMP_SETTINGS_FAILED), any<String>(), eq(NotificationLevel.IMPORTANT), eq(0), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())

    /** The pump's hour now, unless it turns while it is read. */
    private fun pumpHour(drift: Long = 0): Int {
        while (true) {
            val before = LocalDateTime.now().plusNanos(drift * 1_000_000).hour
            val after = LocalDateTime.now().plusNanos(drift * 1_000_000).plusSeconds(5).hour
            if (before == after) return before
            Thread.sleep(6_000)
        }
    }

    @Test
    fun `pairing queues one schedule read, which confirms the pump's program`() {
        assertThat(plugin.isThisProfileSet(profile(A))).isFalse()
        assertThat(plugin.baseBasalRate.cU).isEqualTo(0.0)
        pair()
        assertThat(queuedNames()).containsExactly("YpsoReadSchedule")
        assertThat(plugin.isThisProfileSet(profile(A))).isFalse()

        runQueue()

        assertThat(plugin.isThisProfileSet(profile(A))).isTrue()
        assertThat(plugin.deliveredBasal()!!.map { it.value }).isEqualTo(A.map { it / 100.0 })
        assertThat(plugin.baseBasalRate.cU).isEqualTo(A[pumpHour()] / 100.0)
    }

    @Test
    fun `a start queues one schedule read for a paired pump`() {
        paired()
        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        assertThat(plugin.isThisProfileSet(profile(A))).isFalse()

        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)

        assertThat(queuedNames()).containsExactly("YpsoReadSchedule")
        assertThat(runQueue()).containsExactly("YpsoReadSchedule")
        assertThat(plugin.isThisProfileSet(profile(A))).isTrue()
    }

    @Test
    fun `a program switch on the pump reaches the schedule through the status, history and schedule commands`() {
        paired()
        assertThat(pump.switchProgramOnPump(BasalProgram.B)).isTrue()

        runBlocking { plugin.getPumpStatus("test") }
        assertThat(queuedNames()).containsExactly("YpsoReadHistory")
        val history = synchronized(queued) { queued.removeAt(0) } as YpsoReadHistory
        plugin.executeCustomCommand(history)
        assertThat(history.outcome).isInstanceOf(HistoryOutcome.Read::class.java)
        assertThat(queuedNames()).containsExactly("YpsoReadSchedule")
        assertThat(plugin.isThisProfileSet(profile(A))).isFalse()
        assertThat(plugin.baseBasalRate.cU).isEqualTo(0.0)

        assertThat(runQueue()).containsExactly("YpsoReadSchedule")

        assertThat(plugin.isThisProfileSet(profile(B))).isTrue()
        assertThat(plugin.isThisProfileSet(profile(A))).isFalse()
        assertThat(plugin.baseBasalRate.cU).isEqualTo(B[pumpHour()] / 100.0)
    }

    @Test
    fun `a status read with nothing new queues no schedule read`() {
        paired()
        repeat(3) { assertThat(status()).containsExactly("YpsoReadHistory") }
    }

    @Test
    fun `a pump restart and a rate the schedule cannot explain each queue one schedule read, and a clock change on the pump none`() {
        paired()
        val hour = pumpHour()
        assertThat(pump.setHourlyRateOnPump(BasalProgram.A, hour, 3.0)).isTrue()
        assertThat(status()).containsExactly("YpsoReadHistory", "YpsoReadSchedule").inOrder()
        assertThat(plugin.isThisProfileSet(profile(A))).isFalse()
        assertThat(plugin.baseBasalRate.cU).isEqualTo(3.0)
        assertThat(status()).containsExactly("YpsoReadHistory")

        assertThat(pump.setClockOnPump(LocalDateTime.now().plusSeconds(40))).isTrue()
        assertThat(status()).containsExactly("YpsoReadHistory")

        emulator.reboot()
        assertThat(status()).containsExactly("YpsoReadHistory", "YpsoReadSchedule").inOrder()
        assertThat(plugin.driver.basal.schedule?.confirmed).isTrue()
        assertThat(status()).containsExactly("YpsoReadHistory")
    }

    @Test
    fun `the mismatch is told once with its hours, and taken back when the pump's program matches`() {
        paired()
        val other = A.mapIndexed { hour, rate -> if (hour == 4) rate + 10 else rate }
        repeat(3) { assertThat(plugin.isThisProfileSet(profile(other))).isFalse() }
        verifyMismatch(0)
        repeat(3) { assertThat(ask(other).success).isFalse() }
        verifyMismatch(1)
        verify(notificationManager).post(eq(NotificationId.PUMP_SETTINGS_FAILED), eq("${R.string.ypsopump_basal_differs} A 04:00"), any(), any(), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
        verify(notificationManager, never()).dismiss(NotificationId.PUMP_SETTINGS_FAILED)

        assertThat(pump.setHourlyRateOnPump(BasalProgram.B, 4, other[4] / 100.0)).isTrue()
        repeat(24) { hour -> if (hour != 4) assertThat(pump.setHourlyRateOnPump(BasalProgram.B, hour, other[hour] / 100.0)).isTrue() }
        assertThat(pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        assertThat(status()).containsExactly("YpsoReadHistory", "YpsoReadSchedule").inOrder()

        verify(notificationManager, times(1)).dismiss(NotificationId.PUMP_SETTINGS_FAILED)
        assertThat(plugin.isThisProfileSet(profile(other))).isTrue()
        verifyMismatch(1)
    }

    @Test
    fun `a read lost to the link keeps the schedule unconfirmed, with no profile set and no rate`() {
        paired()
        assertThat(pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        runBlocking { plugin.getPumpStatus("test") }
        val history = synchronized(queued) { queued.removeAt(0) }
        plugin.executeCustomCommand(history)
        val base = radio.readsOf(SETTING_VALUE)
        radio.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 5) emulator.breakLink() }

        val command = synchronized(queued) { queued.removeAt(0) } as YpsoReadSchedule
        assertThat(plugin.executeCustomCommand(command)!!.success).isFalse()

        assertThat(command.outcome).isInstanceOf(ScheduleRead.AnswerLost::class.java)
        assertThat(plugin.isThisProfileSet(profile(A))).isFalse()
        assertThat(plugin.isThisProfileSet(profile(B))).isFalse()
        assertThat(plugin.baseBasalRate.cU).isEqualTo(0.0)
        assertThat(plugin.deliveredBasal()).isNull()
        assertThat(queuedNames()).isEmpty()
        assertThat(runBlocking { plugin.setNewBasalProfile(profile(B)) }.comment).isEqualTo("${R.string.ypsopump_basal_not_confirmed}")
        assertThat(queuedNames()).isEmpty()
    }

    @Test
    fun `a pump clock off by more than five minutes is told to the user, the profile is set by the pump's hours, and the rate is the pump's hour's`() {
        val drift = 3 * 3_600_000L
        assertThat(pump.driftClock(drift)).isTrue()
        pair()
        runQueue()

        assertThat(plugin.isThisProfileSet(profile(A))).isTrue()
        val hour = pumpHour(drift)
        assertThat(hour).isNotEqualTo(pumpHour())
        assertThat(plugin.baseBasalRate.cU).isEqualTo(A[hour] / 100.0)
        verify(notificationManager).post(eq(NotificationId.PUMP_WARNING), any<String>(), eq(NotificationLevel.NORMAL), eq(0), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
        verifyMismatch(0)
        assertThat(runBlocking { plugin.setNewBasalProfile(profile(A)) }.comment).isEqualTo("${R.string.ypsopump_no_basal_program}")
    }

    @Test
    fun `a profile switch AAPS asks for reads a wanted schedule itself, once, and succeeds when the pump runs the profile, and another profile is read for once`() {
        pair()
        runBlocking {
            val first = plugin.setNewBasalProfile(profile(A))
            assertThat(first.success).isTrue()
            assertThat(first.enacted).isFalse()
            assertThat(first.comment).isEqualTo("${R.string.ypsopump_no_basal_program}")
        }
        assertThat(queuedNames()).containsExactly("YpsoReadSchedule", "YpsoReadHistory").inOrder()
        val values = radio.readsOf(SETTING_VALUE)
        runQueue()
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(values)

        runBlocking {
            val differs = plugin.setNewBasalProfile(profile(B))
            assertThat(differs.success).isFalse()
            assertThat(differs.comment).startsWith("${R.string.ypsopump_basal_differs} A")
        }
        val reread = radio.readsOf(SETTING_VALUE)
        assertThat(reread).isGreaterThan(values)
        runBlocking {
            assertThat(plugin.setNewBasalProfile(profile(B)).success).isFalse()
            assertThat(plugin.setNewBasalProfile(profile(A)).success).isTrue()
        }
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(reread)
        assertThat(queuedNames()).containsExactly("YpsoReadHistory")
    }

    /** A profile that differs from the pump's program in one hour away from the pump's own, so no status read can show it. */
    private fun mismatchAwayFromNow(): Pair<Int, List<Int>> {
        val hour = (pumpHour() + 12) % 24
        return hour to A.mapIndexed { h, rate -> if (h == hour) rate + 10 else rate }
    }

    @Test
    fun `reading the basal program from the pump screen queues a read the interval would not make yet`() {
        paired()
        val (_, other) = mismatchAwayFromNow()
        assertThat(ask(other).success).isFalse()
        val values = radio.readsOf(SETTING_VALUE)
        assertThat(ask(other).success).isFalse()
        assertThat(status()).containsExactly("YpsoReadHistory")
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(values)

        plugin.readScheduleNow()

        assertThat(queuedNames()).containsExactly("YpsoReadSchedule")
        val command = synchronized(queued) { queued.removeAt(0) } as YpsoReadSchedule
        assertThat(plugin.executeCustomCommand(command)!!.success).isTrue()
        assertThat(command.outcome).isInstanceOf(ScheduleRead.Read::class.java)
        assertThat(radio.readsOf(SETTING_VALUE)).isGreaterThan(values)
    }

    @Test
    fun `rates corrected on the pump and read from the pump screen take the mismatch back`() {
        paired()
        val (hour, other) = mismatchAwayFromNow()
        assertThat(ask(other).success).isFalse()
        verifyMismatch(1)
        assertThat(pump.setHourlyRateOnPump(BasalProgram.A, hour, other[hour] / 100.0)).isTrue()
        assertThat(status()).containsExactly("YpsoReadHistory")
        assertThat(plugin.isThisProfileSet(profile(other))).isFalse()

        plugin.readScheduleNow()
        assertThat(runQueue()).containsExactly("YpsoReadSchedule")

        verify(notificationManager, times(1)).dismiss(NotificationId.PUMP_SETTINGS_FAILED)
        assertThat(plugin.isThisProfileSet(profile(other))).isTrue()
        verifyMismatch(1)
    }

    /** A schedule read after a program switch on the pump, with [during] run at its fifth setting; it ends abandoned and keeps nothing. */
    private fun scheduleReadAbandonedBy(before: () -> Unit = {}, during: suspend () -> Unit) {
        paired()
        val command = queuedAfterProgramSwitch()
        before()
        val base = radio.readsOf(SETTING_VALUE)
        radio.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 5) during() }

        plugin.executeCustomCommand(command)

        assertThat(command.outcome).isEqualTo(ScheduleRead.Abandoned)
        assertThat(plugin.driver.basal.schedule).isNull()
    }

    @Test
    fun `a schedule read during which the plugin stops keeps nothing and tells nothing`() {
        scheduleReadAbandonedBy { plugin.setPluginEnabledBlocking(PluginType.PUMP, false) }

        assertThat(plugin.isThisProfileSet(profile(B))).isFalse()
        verifyMismatch(0)
    }

    @Test
    fun `a schedule read during which the pump is removed keeps nothing`() {
        var removal: kotlinx.coroutines.Job? = null

        scheduleReadAbandonedBy(before = { emulator.adapter.removeBond(pump.address) }) { removal = plugin.removePump().also { it.join() } }

        assertThat(removal).isNotNull()
    }

    @Test
    fun `a schedule read during which another pump is paired keeps nothing of the first`() {
        scheduleReadAbandonedBy { assertThat(plugin.pairPump(YpsoIdentity(other.serial, other.address), other.name)).isTrue() }

        assertThat(plugin.identity?.serial).isEqualTo(other.serial)
    }

    @Test
    fun `a schedule read queued before the plugin stopped reads nothing`() {
        paired()
        assertThat(pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        runBlocking { plugin.getPumpStatus("test") }
        plugin.executeCustomCommand(synchronized(queued) { queued.removeAt(0) })
        val command = synchronized(queued) { queued.removeAt(0) } as YpsoReadSchedule
        val reads = radio.readsOf(SETTING_VALUE)

        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        assertThat(plugin.executeCustomCommand(command)!!.success).isFalse()

        assertThat(command.outcome).isInstanceOf(ScheduleRead.NotRead::class.java)
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(reads)
    }

    private fun queuedAfterProgramSwitch(): YpsoReadSchedule {
        assertThat(pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        runBlocking { plugin.getPumpStatus("test") }
        plugin.executeCustomCommand(synchronized(queued) { queued.removeAt(0) })
        return synchronized(queued) { queued.removeAt(0) } as YpsoReadSchedule
    }

    @Test
    fun `a schedule read queued before the pump was removed reads nothing, and the removal takes the mismatch back`() {
        paired()
        assertThat(ask(B).success).isFalse()
        val command = queuedAfterProgramSwitch()
        emulator.adapter.removeBond(pump.address)
        runBlocking { plugin.removePump().join() }
        verify(notificationManager).dismiss(NotificationId.PUMP_SETTINGS_FAILED)
        val reads = radio.readsOf(SETTING_VALUE)

        assertThat(plugin.executeCustomCommand(command)!!.success).isFalse()

        assertThat(command.outcome).isEqualTo(ScheduleRead.NotRead("no pump"))
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(reads)
    }

    @Test
    fun `a schedule read queued before another pump was paired reads nothing, and the pairing takes the mismatch back`() {
        paired()
        assertThat(ask(B).success).isFalse()
        val command = queuedAfterProgramSwitch()
        runBlocking { assertThat(plugin.pairPump(YpsoIdentity(other.serial, other.address), other.name)).isTrue() }
        verify(notificationManager).dismiss(NotificationId.PUMP_SETTINGS_FAILED)
        val reads = radio.readsOf(SETTING_VALUE)

        assertThat(plugin.executeCustomCommand(command)!!.success).isFalse()
        assertThat(command.outcome).isEqualTo(ScheduleRead.NotRead("no usable key"))
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(reads)
        assertThat(plugin.driver.basal.schedule).isNull()
        assertThat(queuedNames()).isEmpty()
    }

    @Test
    fun `a schedule read that ran before the key was verified does not delay the read the verified key queues`() {
        runBlocking {
            emulator.adapter.createBond(pump.address)
            assertThat(plugin.pairPump(YpsoIdentity(pump.serial, pump.address), pump.name)).isTrue()
            val early = YpsoReadSchedule("early")
            assertThat(plugin.executeCustomCommand(early)!!.success).isFalse()
            assertThat(early.outcome).isEqualTo(ScheduleRead.NotRead("no usable key"))
            plugin.offerKey(pump.key)
            connect()
            assertThat(plugin.verifyOfferedKey().success).isTrue()
        }

        assertThat(runQueue()).containsExactly("YpsoReadSchedule")
        assertThat(plugin.isThisProfileSet(profile(A))).isTrue()
    }

    @Test
    fun `a schedule read during which another pump is selected ends for this pump, and its stop forgets it`() {
        paired()
        val command = queuedAfterProgramSwitch()
        val base = radio.readsOf(SETTING_VALUE)
        radio.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 5) deselected = true }

        plugin.executeCustomCommand(command)

        assertThat(command.outcome).isInstanceOf(ScheduleRead.Read::class.java)
        assertThat(plugin.isThisProfileSet(profile(B))).isTrue()
        runBlocking { plugin.onStop() }
        assertThat(plugin.driver.basal.schedule).isNull()
        assertThat(plugin.isThisProfileSet(profile(B))).isFalse()
    }

    @Test
    fun `a start with a paired pump but no key queues no read`() {
        runBlocking {
            emulator.adapter.createBond(pump.address)
            assertThat(plugin.pairPump(YpsoIdentity(pump.serial, pump.address), pump.name)).isTrue()
        }
        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
        runBlocking { plugin.setNewBasalProfile(profile(A)) }

        assertThat(queuedNames()).isEmpty()
    }

    @Test
    fun `AAPS asking whether a profile the pump runs is set takes the mismatch back, with no request`() {
        paired()
        assertThat(ask(B).success).isFalse()
        verifyMismatch(1)
        verify(notificationManager, never()).dismiss(NotificationId.PUMP_SETTINGS_FAILED)

        assertThat(plugin.isThisProfileSet(profile(A))).isTrue()

        verify(notificationManager).dismiss(NotificationId.PUMP_SETTINGS_FAILED)
    }

    @Test
    fun `a stop takes the mismatch back`() {
        paired()
        assertThat(ask(B).success).isFalse()
        verifyMismatch(1)

        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)

        verify(notificationManager).dismiss(NotificationId.PUMP_SETTINGS_FAILED)
    }

    private companion object {

        const val FILE = "ypso_schedule_plugin_test.db"
        val A = List(24) { 50 + 5 * it }
        val B = List(24) { 40 + it }
    }
}
