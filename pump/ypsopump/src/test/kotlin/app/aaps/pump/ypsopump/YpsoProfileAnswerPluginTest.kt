package app.aaps.pump.ypsopump

import androidx.room.Room
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.insulin.ConcentrationHelper
import app.aaps.core.interfaces.logging.UserEntryLogger
import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.notifications.NotificationAction
import app.aaps.core.interfaces.notifications.NotificationId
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
import app.aaps.pump.ypsopump.history.ScanRadio
import app.aaps.pump.ypsopump.history.YpsoHistoryDatabase
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTING_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_STATUS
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
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs
import kotlin.random.Random

/**
 * The answer to a profile switch AAPS asks for, through the plugin on the emulator, with the phone's and the pump's time
 * virtual and the frames instant. [keepAlive] does for this pump what `KeepAliveWorker.checkPump` does every 5 minutes;
 * [request] what `EventProfileChangeRequested` leads to: `CommandQueueImplementation.setProfile`, then
 * `CommandSetProfile` on a link the queue opened. The command queue keeps the history and schedule commands queued
 * until the test runs them in the queue's order, after the command that queued them. A schedule read is counted by the
 * settings it selects, whether a queued command or the request made it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoProfileAnswerPluginTest {

    private val context = RuntimeEnvironment.getApplication()
    @Volatile private var phone = START
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pump = YpsoPumpEmulator(clock = { phone }, random = Random(51))
    private val other = YpsoPumpEmulator(clock = { phone }, random = Random(52))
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
    private val aaps = FakeAaps().also { it.now = { phone } }
    private val database = Room.databaseBuilder(context, YpsoHistoryDatabase::class.java, FILE).allowMainThreadQueries().build()
    private val ledger = YpsoHistoryLedger(database)
    private val plugin = YpsoPumpPlugin(
        AAPSLoggerTest(), rh, preferences, commandQueue, notificationManager, mock<BlePreCheck>(),
        radio, MemorySessionStore(), TestVault(), aaps, mock<UserEntryLogger>(), ledger, aaps.persistence, mock<BolusProgressData>(), mock<ConcentrationHelper>(), { FakeResult() }
    )

    /** Each schedule read made, by phone time, with what it read; null for one the request made that did not end in a schedule. */
    private val scheduleReads = mutableListOf<Pair<Long, ScheduleRead?>>()

    /** The profile the requested profile switch asks for, and the one AAPS's effective profile switch was made from. */
    private var requested = profile(A)
    private var effective: PumpProfile? = requested

    init {
        plugin.now = { phone }
        plugin.elapsed = { phone }
        pump.switchProgramOnPump(BasalProgram.A)
        repeat(24) { hour ->
            pump.setHourlyRateOnPump(BasalProgram.A, hour, A[hour] / 100.0)
            pump.setHourlyRateOnPump(BasalProgram.B, hour, B[hour] / 100.0)
        }
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
    }

    @After
    fun tearDown() {
        scope.cancel()
        database.close()
        context.deleteDatabase(FILE)
    }

    private fun profile(rates: List<Int>): PumpProfile = values(rates.mapIndexed { hour, rate -> hour * 3600 to rate / 100.0 })

    private fun values(values: List<Pair<Int, Double>>): PumpProfile = mock {
        on { getBasalValues() } doReturn values.map { (seconds, rate) -> Profile.ProfileValue(seconds, rate) }.toTypedArray()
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
            if (command is YpsoReadSchedule && command.outcome != null) scheduleReads += phone to command.outcome
            ran += command::class.simpleName!!
        }
        ran
    }

    /** Paired, the schedule read at pairing confirmed and the history read once. */
    private fun paired() {
        pair()
        assertThat(runQueue()).containsExactly("YpsoReadSchedule")
        runBlocking { plugin.getPumpStatus("test") }
        runQueue()
        scheduleReads.clear()
    }

    private fun minutes(minutes: Int) {
        phone += minutes * 60_000L
    }

    /** One run of KeepAliveWorker.checkPump, 5 minutes after the last; the answer when it asked for the profile. */
    private fun keepAlive(): PumpEnactResult? {
        minutes(5)
        val runningRate = effective?.let { rateAt(it, phone) }
        return when {
            !plugin.isThisProfileSet(requested) || effective !== requested                      -> request()
            plugin.lastDataTime.value + 15 * 60_000L < phone                                    -> status().let { null }
            runningRate != null && abs(runningRate - plugin.baseBasalRate.cU) > BASAL_STEP     -> status().let { null }
            else                                                                                 -> null
        }
    }

    private fun rateAt(profile: PumpProfile, at: Long): Double {
        val seconds = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(at), ZoneId.systemDefault()).toLocalTime().toSecondOfDay()
        return profile.getBasalValues().last { it.timeAsSeconds <= seconds }.value
    }

    /** A profile switch AAPS sets: the pump is asked unless it runs the profile and an effective switch was made from it. */
    private fun request(): PumpEnactResult = runBlocking {
        if (!plugin.isConnected()) connect()
        val settings = radio.readsOf(SETTING_VALUE)
        plugin.setNewBasalProfile(requested).also {
            if (radio.readsOf(SETTING_VALUE) > settings) scheduleReads += phone to plugin.driver.basal.schedule?.takeIf { held -> held.confirmed }?.let { held -> ScheduleRead.Read(held.schedule) }
            if (it.success) effective = requested
            runQueue()
        }
    }

    private fun status() = runBlocking {
        if (!plugin.isConnected()) connect()
        plugin.getPumpStatus("keepalive")
        runQueue()
    }

    private fun operations(): Int = radio.reads.values.sum() + radio.writes.values.sum()

    private fun pumpHour(): Int = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(phone), ZoneId.systemDefault()).hour

    private fun posted(id: NotificationId, text: String) =
        verify(notificationManager).post(eq(id), eq(text), any(), any(), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())

    // Issue 19's pump-specific tests.

    @Test
    fun `a profile switch to the profile the pump runs succeeds as nothing enacted, and sends nothing`() {
        paired()
        requested = profile(A)
        effective = null
        val before = operations()

        val answer = keepAlive()!!

        assertThat(answer.success).isTrue()
        assertThat(answer.enacted).isFalse()
        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_no_basal_program}")
        assertThat(operations()).isEqualTo(before)
        assertThat(queuedNames()).isEmpty()
        assertThat(plugin.deliveredBasal()!!.map { it.value }).isEqualTo(A.map { it / 100.0 })
        assertThat(keepAlive()).isNull()
    }

    @Test
    fun `a profile switch to a profile the pump does not run fails, naming the pump's program and the hours, and tells the user to program the pump`() {
        paired()
        requested = profile(A.mapIndexed { hour, rate -> if (hour == 2 || hour == 14) rate + 5 else rate })

        val answer = keepAlive()!!

        assertThat(answer.success).isFalse()
        assertThat(answer.enacted).isFalse()
        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_differs} A 02:00, 14:00")
        posted(NotificationId.PUMP_SETTINGS_FAILED, "${R.string.ypsopump_basal_differs} A 02:00, 14:00")
    }

    @Test
    fun `a profile switch before the pump's schedule was read reads it and answers from it, and the read queued before reads nothing`() {
        pair()
        requested = profile(A)

        val answer = runBlocking { plugin.setNewBasalProfile(requested) }

        assertThat(answer.success).isTrue()
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(SETTINGS_PER_READ)
        assertThat(queuedNames()).containsExactly("YpsoReadSchedule", "YpsoReadHistory").inOrder()
        runQueue()
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(SETTINGS_PER_READ)
        assertThat(scheduleReads).isEmpty()
    }

    @Test
    fun `a profile switch whose schedule cannot be read fails and says it was not read, and the next request reads it`() {
        pair()
        requested = profile(A)

        val answer = requestWhileReadingSchedule { emulator.breakLink() }

        assertThat(answer.success).isFalse()
        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")
        synchronized(queued) { queued.clear() }
        assertThat(keepAlive()!!.success).isTrue()
        assertThat(scheduleReads).hasSize(1)
    }

    @Test
    fun `a profile switch whose schedule is not confirmed fails and says so`() {
        paired()
        assertThat(pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        runBlocking { plugin.getPumpStatus("test") }
        plugin.executeCustomCommand(synchronized(queued) { queued.removeAt(0) })
        val schedule = synchronized(queued) { queued.removeAt(0) } as YpsoReadSchedule
        val base = radio.readsOf(SETTING_VALUE)
        radio.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 3) emulator.breakLink() }
        plugin.executeCustomCommand(schedule)
        radio.afterRead = { _, _ -> }
        assertThat(schedule.outcome).isInstanceOf(ScheduleRead.AnswerLost::class.java)

        val answer = runBlocking { connect(); plugin.setNewBasalProfile(profile(B)) }

        assertThat(answer.success).isFalse()
        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_confirmed}")
    }

    @Test
    fun `a program switch on the pump between the user's programming and the switch in AAPS is found by the first request, which reads the schedule`() {
        paired()
        val wanted = B.mapIndexed { hour, rate -> rate + hour % 3 }
        repeat(24) { hour -> assertThat(pump.setHourlyRateOnPump(BasalProgram.B, hour, wanted[hour] / 100.0)).isTrue() }
        minutes(20)
        assertThat(pump.switchProgramOnPump(BasalProgram.B)).isTrue()
        requested = profile(wanted)

        val answers = mutableListOf<PumpEnactResult>()
        repeat(4) { keepAlive()?.let(answers::add) }

        assertThat(answers.map { it.success }).containsExactly(true)
        assertThat(scheduleReads.map { (it.second as ScheduleRead.Read).schedule.program }).containsExactly(BasalProgram.B, BasalProgram.B)
        assertThat(plugin.isThisProfileSet(requested)).isTrue()
    }

    @Test
    fun `rates typed on the pump's menu before the switch in AAPS are found by the first request, with one schedule read`() {
        paired()
        val hour = (pumpHour() + 12) % 24
        assertThat(pump.setHourlyRateOnPump(BasalProgram.A, hour, (A[hour] + 20) / 100.0)).isTrue()
        minutes(20)
        requested = profile(A.mapIndexed { h, rate -> if (h == hour) rate + 20 else rate })

        val answer = keepAlive()!!

        assertThat(answer.success).isTrue()
        assertThat(answer.enacted).isFalse()
        assertThat(scheduleReads).hasSize(1)
        verify(notificationManager, never()).post(eq(NotificationId.PUMP_SETTINGS_FAILED), any<String>(), any(), any(), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
    }

    @Test
    fun `rates typed on the pump's menu and a switch in AAPS minutes after a schedule read are found by the first request, with one schedule read`() {
        paired()
        assertThat(plugin.isThisProfileSet(requested)).isTrue()
        minutes(2)
        val hour = (pumpHour() + 6) % 24
        assertThat(pump.setHourlyRateOnPump(BasalProgram.A, hour, (A[hour] + 50) / 100.0)).isTrue()
        requested = profile(A.mapIndexed { h, rate -> if (h == hour) rate + 50 else rate })

        val answer = request()

        assertThat(answer.success).isTrue()
        assertThat(scheduleReads).hasSize(1)
        verify(notificationManager, never()).post(eq(NotificationId.PUMP_SETTINGS_FAILED), any<String>(), any(), any(), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
    }

    @Test
    fun `another profile asked for while the schedule differs is answered from a new read, and the same one asked again is not`() {
        paired()
        val hour = (pumpHour() + 12) % 24
        requested = profile(A.mapIndexed { h, rate -> if (h == hour) rate + 20 else rate })
        effective = requested
        repeat(36) { keepAlive() }
        val reads = scheduleReads.size
        repeat(13) { if (scheduleReads.size == reads) keepAlive() }
        assertThat(scheduleReads).hasSize(reads + 1)
        assertThat(pump.setHourlyRateOnPump(BasalProgram.A, hour, (A[hour] + 30) / 100.0)).isTrue()
        assertThat(keepAlive()!!.success).isFalse()
        assertThat(scheduleReads).hasSize(reads + 1)

        requested = profile(A.mapIndexed { h, rate -> if (h == hour) rate + 30 else rate })

        assertThat(keepAlive()!!.success).isTrue()
        assertThat(scheduleReads).hasSize(reads + 2)
    }

    // Profiles the pump cannot hold.

    private fun refused(profile: PumpProfile): PumpEnactResult {
        paired()
        requested = profile
        val before = radio.readsOf(SYSTEM_STATUS)
        val answer = keepAlive()!!
        assertThat(answer.success).isFalse()
        assertThat(radio.readsOf(SYSTEM_STATUS)).isEqualTo(before)
        assertThat(scheduleReads).isEmpty()
        verify(notificationManager, never()).post(eq(NotificationId.PUMP_SETTINGS_FAILED), any<String>(), any(), any(), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
        return answer
    }

    @Test
    fun `a profile whose rate changes off the full hour is refused with that reason`() {
        val answer = refused(values(A.mapIndexed { hour, rate -> hour * 3600 to rate / 100.0 } + (7 * 3600 + 1800 to 2.0)))
        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_profile_off_the_hour} 07:30")
    }

    @Test
    fun `a profile with a rate above the pump's range is refused with that reason`() {
        val answer = refused(values(listOf(0 to 0.5, 3 * 3600 to 45.5)))
        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_profile_out_of_range} 45.5")
    }

    @Test
    fun `a profile at 90 percent, with rates between the pump's steps, is set when the pump holds the nearest rates, and AAPS is given the pump's`() {
        paired()
        val nearest = A.map { Math.round(it * 0.9).toInt() }
        repeat(24) { hour -> assertThat(pump.setHourlyRateOnPump(BasalProgram.A, hour, nearest[hour] / 100.0)).isTrue() }
        minutes(20)
        requested = values(A.mapIndexed { hour, rate -> hour * 3600 to rate / 100.0 * 0.9 })

        val answer = keepAlive()!!

        assertThat(answer.success).isTrue()
        assertThat(plugin.deliveredBasal()!!.map { it.value }).isEqualTo(nearest.map { it / 100.0 })
        assertThat(nearest).isNotEqualTo(A.map { it * 0.9 })
    }

    // A mismatch over time.

    @Test
    fun `a mismatch the user fixes on the pump's menu at another hour, just after a read at the longest interval, is found within the bound, and the profile then answers as set`() {
        paired()
        val hour = (pumpHour() + 12) % 24
        requested = profile(A.mapIndexed { h, rate -> if (h == hour) rate + 20 else rate })
        effective = requested
        repeat(36) { keepAlive() }
        val readsAtCap = scheduleReads.size
        repeat(12) { if (scheduleReads.size == readsAtCap) keepAlive() }
        assertThat(scheduleReads.size).isGreaterThan(readsAtCap)
        assertThat(plugin.isThisProfileSet(requested)).isFalse()
        val readsBefore = scheduleReads.size

        assertThat(pump.setHourlyRateOnPump(BasalProgram.A, hour, (A[hour] + 20) / 100.0)).isTrue()
        val fixed = phone
        while (keepAlive()?.success != true) assertThat(phone - fixed).isLessThan(FOUND_WITHIN_MILLIS)
        assertThat(phone - fixed).isAtLeast(55 * 60_000L)
        assertThat(pumpHour()).isNotEqualTo(hour)
        assertThat(scheduleReads.size - readsBefore).isEqualTo(1)
        println("mismatch fixed at another hour: found after ${(phone - fixed) / 60_000} min")

        assertThat(plugin.isThisProfileSet(requested)).isTrue()
        verify(notificationManager).dismiss(NotificationId.PUMP_SETTINGS_FAILED)
    }

    @Test
    fun `a mismatch left alone for two days is read again at most hourly once the first intervals have passed`() {
        paired()
        requested = profile(A.mapIndexed { hour, rate -> if (hour == 5) rate + 10 else rate })
        effective = requested
        val start = phone
        val ops = mutableListOf<Int>()
        val answers = mutableListOf<Boolean>()
        repeat(2) {
            val before = operations()
            repeat(DAY_TICKS) { answers += keepAlive()!!.success }
            ops += operations() - before
        }

        val byDay = scheduleReads.groupBy { (at, _) -> (at - start - 1) / DAY_MILLIS }.mapValues { it.value.size }
        println("mismatch left alone: schedule reads by day $byDay, pump operations by day $ops")
        assertThat(answers.toSet()).containsExactly(false)
        assertThat(scheduleReads.all { it.second is ScheduleRead.Read }).isTrue()
        assertThat(byDay[0]).isAtMost(6 + 24)
        assertThat(byDay[1]).isAtMost(24)
        assertThat(scheduleReads.size).isAtLeast(2 * 23)
        scheduleReads.drop(6).zipWithNext().forEach { (a, b) -> assertThat(b.first - a.first).isAtLeast(59 * 60_000L) }
    }

    @Test
    fun `while the profile is set a day of keepalive reads status each time the last is more than 15 minutes old, and no schedule`() {
        paired()
        val before = operations()
        val statusBefore = radio.readsOf(SYSTEM_STATUS)
        repeat(DAY_TICKS) { assertThat(keepAlive()).isNull() }
        println("profile set: pump operations in a day ${operations() - before}, status reads ${radio.readsOf(SYSTEM_STATUS) - statusBefore}")
        assertThat(scheduleReads).isEmpty()
        assertThat(radio.readsOf(SYSTEM_STATUS) - statusBefore).isEqualTo(DAY_TICKS / 4)
    }

    @Test
    fun `while the profile is one the pump cannot hold a day of requests reads status as keepalive does while the profile is set, and no schedule`() {
        paired()
        requested = values(A.mapIndexed { hour, rate -> hour * 3600 to rate / 100.0 } + (7 * 3600 + 1800 to 2.0))
        val before = operations()
        val statusBefore = radio.readsOf(SYSTEM_STATUS)
        repeat(DAY_TICKS) { assertThat(keepAlive()!!.success).isFalse() }
        println("profile unfit: pump operations in a day ${operations() - before}, status reads ${radio.readsOf(SYSTEM_STATUS) - statusBefore}")
        assertThat(scheduleReads).isEmpty()
        assertThat(radio.readsOf(SYSTEM_STATUS) - statusBefore).isEqualTo(DAY_TICKS / 4)
    }

    @Test
    fun `a pump clock that is off leaves the profile set and is told once, and the warning is taken back when the clock is set right on the pump`() {
        assertThat(pump.driftClock(10 * 60_000L)).isTrue()
        paired()
        assertThat(plugin.isThisProfileSet(requested)).isTrue()
        repeat(DAY_TICKS) { assertThat(keepAlive()).isNull() }
        verify(notificationManager).post(eq(NotificationId.PUMP_WARNING), any<String>(), any(), any(), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
        verify(notificationManager, never()).dismiss(NotificationId.PUMP_WARNING)

        assertThat(pump.setClockOnPump(LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(phone), ZoneId.systemDefault()))).isTrue()
        repeat(5) { assertThat(keepAlive()).isNull() }

        verify(notificationManager).dismiss(NotificationId.PUMP_WARNING)
        assertThat(plugin.isThisProfileSet(requested)).isTrue()
        assertThat(scheduleReads).isEmpty()
    }

    @Test
    fun `while the profile is not set a bolus given on the pump's menu is imported`() {
        paired()
        requested = profile(B)
        effective = requested
        assertThat(keepAlive()!!.success).isFalse()
        assertThat(pump.bolusOnPump(1.5)).isTrue()

        repeat(3) { assertThat(keepAlive()!!.success).isFalse() }

        assertThat(aaps.validBoluses.map { it.amount }).contains(1.5)
    }

    @Test
    fun `each request while the profile is not set reads status once, and a hundred requests queue one history read`() {
        paired()
        requested = profile(B)
        val before = radio.readsOf(SYSTEM_STATUS)
        repeat(100) { assertThat(runBlocking { plugin.setNewBasalProfile(requested) }.success).isFalse() }
        assertThat(radio.readsOf(SYSTEM_STATUS)).isEqualTo(before + 100)
        assertThat(queuedNames()).containsExactly("YpsoReadHistory")
    }

    // What can happen while the request's status read runs, its one suspension point.

    private fun differing(): PumpProfile = profile(A.mapIndexed { hour, rate -> if (hour == 5) rate + 10 else rate })

    /** Runs [during] once the request's status read has had its answer, before the driver keeps it. */
    private fun requestWhile(during: suspend () -> Unit): PumpEnactResult {
        val base = radio.readsOf(SYSTEM_STATUS)
        radio.afterRead = { c, n -> if (c == SYSTEM_STATUS && n == base + 1) during() }
        return runBlocking { plugin.setNewBasalProfile(requested) }.also { radio.afterRead = { _, _ -> } }
    }

    @Test
    fun `a request to a stopped plugin, or after the pump was removed, answers not read and sends nothing`() {
        paired()
        requested = differing()
        val before = operations()
        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        assertThat(runBlocking { plugin.setNewBasalProfile(requested) }.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")
        assertThat(operations()).isEqualTo(before)
        assertThat(queuedNames()).isEmpty()
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
        runQueue()
        emulator.adapter.removeBond(pump.address)
        runBlocking { plugin.removePump().join() }
        val removed = operations()

        assertThat(runBlocking { plugin.setNewBasalProfile(requested) }.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")

        assertThat(operations()).isEqualTo(removed)
        assertThat(queuedNames()).isEmpty()
    }

    @Test
    fun `a stop during the request's status read keeps nothing, answers not read, and the history read it queued reads nothing`() {
        paired()
        requested = differing()

        val answer = requestWhile { plugin.setPluginEnabledBlocking(PluginType.PUMP, false) }

        assertThat(answer.success).isFalse()
        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")
        assertThat(plugin.driver.reading.value).isNull()
        assertThat(queuedNames()).doesNotContain("YpsoReadSchedule")
        val operations = operations()
        runQueue()
        assertThat(operations()).isEqualTo(operations)
    }

    @Test
    fun `another pump selected during the request's status read still answers for this pump, and its stop forgets it`() {
        paired()
        requested = differing()
        plugin.pluginDescription.enforce(app.aaps.core.interfaces.plugin.EnforcedState.Disabled) { deselected }

        val answer = requestWhile { deselected = true }

        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_differs} A 05:00")
        runBlocking { plugin.onStop() }
        assertThat(plugin.isThisProfileSet(requested)).isFalse()
        assertThat(plugin.driver.basal.schedule).isNull()
    }

    @Volatile private var deselected = false

    @Test
    fun `a pump removed during the request's status read is forgotten, the answer is not read, and nothing is queued`() {
        paired()
        requested = differing()
        emulator.adapter.removeBond(pump.address)

        val answer = requestWhile { plugin.removePump().join() }

        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")
        assertThat(plugin.identity).isNull()
        assertThat(queuedNames()).isEmpty()
    }

    @Test
    fun `another pump paired during the request's status read keeps nothing of the first, and no schedule is read without its key`() {
        paired()
        requested = differing()

        val answer = requestWhile { assertThat(plugin.pairPump(YpsoIdentity(other.serial, other.address), other.name)).isTrue() }

        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")
        assertThat(plugin.driver.reading.value).isNull()
        assertThat(queuedNames()).doesNotContain("YpsoReadSchedule")
        runQueue()
        assertThat(scheduleReads).isEmpty()
    }

    @Test
    fun `a key offered during the request's status read changes nothing, as only a queued key check installs one`() {
        paired()
        requested = differing()

        val answer = requestWhile { plugin.offerKey(other.key) }

        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_differs} A 05:00")
        assertThat(plugin.driver.reading.value).isNotNull()
        assertThat(queuedNames()).containsExactly("YpsoReadHistory")
    }

    @Test
    fun `a pump restart seen by the request's status read is followed by one schedule read in the request, which answers from it`() {
        paired()
        requested = differing()
        emulator.reboot()
        runBlocking { connect() }
        val settings = radio.readsOf(SETTING_VALUE)

        val answers = listOf(runBlocking { plugin.setNewBasalProfile(requested) }, runBlocking { plugin.setNewBasalProfile(requested) })

        assertThat(answers.map { it.comment }).containsExactly("${R.string.ypsopump_basal_differs} A 05:00", "${R.string.ypsopump_basal_differs} A 05:00")
        assertThat(radio.readsOf(SETTING_VALUE) - settings).isEqualTo(SETTINGS_PER_READ)
        assertThat(queuedNames()).containsExactly("YpsoReadHistory")
    }

    // What can happen while the request reads the schedule, its other suspension point.

    /** Runs [during] once the request's schedule read has had its third setting, of 26. */
    private fun requestWhileReadingSchedule(during: suspend () -> Unit): PumpEnactResult {
        val base = radio.readsOf(SETTING_VALUE)
        radio.afterRead = { c, n -> if (c == SETTING_VALUE && n == base + 3) during() }
        return runBlocking { plugin.setNewBasalProfile(requested) }.also {
            radio.afterRead = { _, _ -> }
            assertThat(radio.readsOf(SETTING_VALUE)).isAtLeast(base + 3)
        }
    }

    /** A schedule that differs and is due to be read again by the next request. */
    private fun dueForARead() {
        paired()
        requested = differing()
        minutes(10)
    }

    @Test
    fun `a stop during the request's schedule read keeps nothing and answers not read`() {
        dueForARead()

        val answer = requestWhileReadingSchedule { plugin.setPluginEnabledBlocking(PluginType.PUMP, false) }

        assertThat(answer.success).isFalse()
        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")
        assertThat(plugin.driver.basal.schedule).isNull()
        assertThat(queuedNames()).doesNotContain("YpsoReadSchedule")
    }

    @Test
    fun `a pump removed during the request's schedule read is forgotten, and the answer is not read`() {
        dueForARead()
        emulator.adapter.removeBond(pump.address)

        val answer = requestWhileReadingSchedule { plugin.removePump().join() }

        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")
        assertThat(plugin.identity).isNull()
        assertThat(plugin.driver.basal.schedule).isNull()
    }

    @Test
    fun `another pump paired during the request's schedule read keeps nothing of the first`() {
        dueForARead()

        val answer = requestWhileReadingSchedule { assertThat(plugin.pairPump(YpsoIdentity(other.serial, other.address), other.name)).isTrue() }

        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_read}")
        assertThat(plugin.driver.basal.schedule).isNull()
    }

    @Test
    fun `a link lost during the request's schedule read leaves the schedule unconfirmed, and a later request reads it again`() {
        dueForARead()

        val answer = requestWhileReadingSchedule { emulator.breakLink() }

        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_not_confirmed}")
        runQueue()
        assertThat(keepAlive()!!.comment).isEqualTo("${R.string.ypsopump_basal_differs} A 05:00")
        assertThat(scheduleReads).hasSize(1)
    }

    @Test
    fun `a request that cannot read status reads no schedule and counts no read again`() {
        dueForARead()
        emulator.breakLink()
        runBlocking { withTimeout(5_000) { while (plugin.isConnected()) delay(10) } }
        val settings = radio.readsOf(SETTING_VALUE)

        repeat(3) { assertThat(runBlocking { plugin.setNewBasalProfile(requested) }.success).isFalse() }
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(settings)

        runBlocking { connect() }
        runBlocking { plugin.setNewBasalProfile(requested) }
        assertThat(radio.readsOf(SETTING_VALUE)).isEqualTo(settings + SETTINGS_PER_READ)
    }

    @Test
    fun `a request on a link that went down still answers, and sends nothing`() {
        paired()
        requested = differing()
        emulator.breakLink()
        runBlocking { withTimeout(5_000) { while (plugin.isConnected()) delay(10) } }
        val before = operations()

        val answer = runBlocking { plugin.setNewBasalProfile(requested) }

        assertThat(answer.comment).isEqualTo("${R.string.ypsopump_basal_differs} A 05:00")
        assertThat(operations()).isEqualTo(before)
        assertThat(queuedNames()).isEmpty()
    }

    private companion object {

        const val FILE = "ypso_profile_answer_test.db"
        val A = List(24) { 50 + 5 * it }
        val B = List(24) { 40 + it }
        const val BASAL_STEP = 0.01
        const val DAY_MILLIS = 24 * 3_600_000L
        const val DAY_TICKS = 24 * 12

        /** The longest interval: the request at which a read is due reads, and answers from it. */
        const val FOUND_WITHIN_MILLIS = 60 * 60_000L

        /** The active program twice and 24 hourly rates. */
        const val SETTINGS_PER_READ = 26
        val START: Long = LocalDateTime.of(2026, 12, 15, 6, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
