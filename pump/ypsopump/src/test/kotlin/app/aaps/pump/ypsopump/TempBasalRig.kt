package app.aaps.pump.ypsopump

import android.content.Context
import androidx.room.Room
import app.aaps.core.data.model.BS
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.insulin.ConcentrationHelper
import app.aaps.core.interfaces.logging.UserEntryLogger
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.BlePreCheck
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.DetailedBolusInfo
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
import app.aaps.pump.ypsopump.driver.YpsoIdentity
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator
import app.aaps.pump.ypsopump.history.FakeAaps
import app.aaps.pump.ypsopump.history.ScanRadio
import app.aaps.pump.ypsopump.history.YpsoHistoryDatabase
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.shared.tests.AAPSLoggerTest
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random

/**
 * The plugin on the emulator with the phone's and the pump's time virtual and the frames instant, for the temporary basal
 * and bolus commands. The command queue is a stand-in: it runs a delivery command on the link it opened, and keeps what
 * the commands queue (history, schedule and status reads) until [runQueue] runs them in order, as the queue would.
 * The plugin's waits move the virtual time. [rates] is program A, the pump's active program, in centi-units per hour.
 */
class TempBasalRig(context: Context, val rates: List<Int>, file: String, start: Long = START, seed: Int = 61) {

    private val context = context
    private val file = file
    @Volatile var phone = start

    /** How far the phone's clock was set from the time the pump and [phone] keep. */
    @Volatile var phoneClockSetBy = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pump = YpsoPumpEmulator(clock = { phone }, random = Random(seed))
    val emulator = YpsoEmulatorBleTransport(pump, scope = scope, callbackTimeoutMillis = 300, frameMillis = 0)
    val radio = ScanRadio(emulator)
    private val stored = mutableMapOf<String, String>()
    private val preferences: Preferences = mock {
        on { get(any<StringNonPreferenceKey>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] ?: "" }
        on { put(any<StringNonPreferenceKey>(), any<String>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] = it.arguments[1] as String }
        on { remove(any<NonPreferenceKey>()) } doAnswer { stored.remove((it.arguments[0] as NonPreferenceKey).key); Unit }
    }
    private val rh: ResourceHelper = mock(defaultAnswer = { call ->
        if (call.method.returnType == String::class.java) call.arguments.joinToString(" ") { arg -> (arg as? Array<*>)?.joinToString(" ") ?: arg.toString() } else null
    })

    /** What the commands queued, in order: a custom command, or [STATUS] for a status read. */
    private val queued = mutableListOf<Any>()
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
        // AAPS queues this read 6 s of real time after the plugin starts, at no fixed point of the virtual time.
        onBlocking { readStatus(any()) } doSuspendableAnswer { call ->
            if (call.arguments[0] != rh.gs(InterfacesStrings.pump_driver_changed)) synchronized(queued) { queued += STATUS }
            awaitCancellation()
        }
        on { isCustomCommandInQueue(anyOrNull()) } doAnswer { call -> synchronized(queued) { queued.any { (call.arguments[0] as kotlin.reflect.KClass<*>).isInstance(it) } } }
        on { isCustomCommandRunning(anyOrNull()) } doAnswer { call -> running(call.arguments[0]) }
        on { isRunning(any()) } doAnswer { call -> running(call.arguments[0]) }
    }

    /** What the queue answers when asked whether a custom command of a class, or a command of a type, runs now. */
    @Volatile var running: (Any) -> Boolean = { false }
    val notificationManager: NotificationManager = mock()
    val aaps = FakeAaps().also { it.now = { phone + phoneClockSetBy } }
    private val database = Room.databaseBuilder(context, YpsoHistoryDatabase::class.java, file).allowMainThreadQueries().build()
    val ledger = YpsoHistoryLedger(database)
    val logger = AAPSLoggerTest()

    /** The bolus progress AAPS shows; [bolus] starts it as the command queue does. */
    val progress = BolusProgressData(mock(defaultAnswer = { if (it.method.returnType == String::class.java) "" else RETURNS_DEFAULTS.answer(it) }), scope)
    /** Insulin units per unit of pump insulin, as the concentration AAPS runs at. */
    @Volatile var concentration = 1.0
    private val concentrationHelper: ConcentrationHelper = mock {
        on { fromPump(any<PumpInsulin>(), any()) } doAnswer { (it.arguments[0] as PumpInsulin).iU(concentration) }
    }
    val plugin = YpsoPumpPlugin(
        logger, rh, preferences, commandQueue, notificationManager, mock<BlePreCheck>(),
        radio, MemorySessionStore(), TestVault(), aaps, mock<UserEntryLogger>(), ledger, aaps.persistence, progress, concentrationHelper, { FakeResult() }
    )

    init {
        plugin.now = { phone + phoneClockSetBy }
        plugin.elapsed = { phone }
        plugin.pause = { phone += it }
        pump.switchProgramOnPump(BasalProgram.A)
        repeat(24) { hour -> pump.setHourlyRateOnPump(BasalProgram.A, hour, rates[hour] / 100.0) }
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
    }

    fun close() {
        scope.cancel()
        database.close()
        context.deleteDatabase(file)
    }

    val serial: String get() = pump.serial

    fun profile(rates: List<Int> = this.rates): PumpProfile = mock {
        on { getBasalValues() } doReturn rates.mapIndexed { hour, rate -> Profile.ProfileValue(hour * 3600, rate / 100.0) }.toTypedArray()
    }

    fun pair() = runBlocking {
        emulator.adapter.createBond(pump.address)
        assertThat(plugin.pairPump(YpsoIdentity(pump.serial, pump.address), pump.name)).isTrue()
        plugin.offerKey(pump.key)
        connect()
        assertThat(plugin.verifyOfferedKey().success).isTrue()
    }

    suspend fun connect() {
        plugin.connect("test")
        withTimeout(5_000) { while (!plugin.isConnected() || plugin.isConnecting()) delay(10) }
    }

    /** Paired, the schedule read and confirmed, the history read whole, and the profile AAPS runs the pump's. */
    fun ready() {
        pair()
        runQueue()
        status()
        assertThat(plugin.isThisProfileSet(profile())).isTrue()
    }

    fun queuedNames(): List<String> = synchronized(queued) { queued.map { if (it === STATUS) "Status" else it::class.simpleName!! } }

    /** Runs what waits in the queue, in order, as the queue would; what those queue runs after them. At most [max]. */
    fun runQueue(max: Int = MAX_QUEUED): List<String> = runBlocking {
        val ran = mutableListOf<String>()
        repeat(max) {
            val command = synchronized(queued) { queued.removeFirstOrNull() } ?: return@runBlocking ran
            if (!plugin.isConnected()) connect()
            if (command === STATUS) plugin.getPumpStatus("queued") else plugin.executeCustomCommand(command as CustomCommand)
            ran += if (command === STATUS) "Status" else command::class.simpleName!!
        }
        if (max < MAX_QUEUED) ran else error("the queue did not empty: $ran")
    }

    fun clearQueue() = synchronized(queued) { queued.clear() }

    /** A status read as AAPS asks for one, and what it queues. */
    fun status(): List<String> {
        runBlocking {
            if (!plugin.isConnected()) connect()
            plugin.getPumpStatus("test")
        }
        return runQueue()
    }

    /** A command of the queue on the link it opened. Nothing it queued has run yet. */
    fun <T> command(block: suspend YpsoPumpPlugin.() -> T): T = runBlocking {
        if (!plugin.isConnected()) connect()
        plugin.block()
    }

    fun percent(percent: Int, minutes: Int, enforceNew: Boolean = true): PumpEnactResult =
        command { setTempBasalPercent(percent, minutes, enforceNew, PumpSync.TemporaryBasalType.NORMAL) }

    fun absolute(rate: Double, minutes: Int, enforceNew: Boolean = true): PumpEnactResult =
        command { setTempBasalAbsolute(rate, minutes, enforceNew, PumpSync.TemporaryBasalType.NORMAL) }

    fun cancel(enforceNew: Boolean = true): PumpEnactResult = command { cancelTempBasal(enforceNew) }

    /** A standard bolus of [units] of pump insulin, as the command queue runs one. */
    fun bolus(units: Double, type: BS.Type = BS.Type.NORMAL): PumpEnactResult = command {
        progress.start(units, isSMB = type == BS.Type.SMB)
        deliverTreatment(DetailedBolusInfo().apply {
            insulin = units
            bolusType = type
        })
    }

    fun minutes(minutes: Int) {
        phone += minutes * 60_000L
    }

    fun seconds(seconds: Int) {
        phone += seconds * 1_000L
    }

    fun breakLink() = runBlocking {
        emulator.breakLink()
        withTimeout(5_000) { while (plugin.isConnected()) delay(10) }
    }

    fun operations(): Int = radio.reads.values.sum() + radio.writes.values.sum()

    /** AAPS and the pump agree: both run the same percent, or neither runs one. */
    fun checkTempBasal(what: String = "") {
        val running = pump.state(linkUp = true).tempBasal
        val stored = aaps.basalAt(phone)?.takeIf { it.type != PumpSync.TemporaryBasalType.PUMP_SUSPEND }
        if (running == null) {
            assertWithMessage("$what: AAPS has a temp basal the pump does not run").that(stored).isNull()
            return
        }
        assertWithMessage("$what: the pump runs $running, AAPS has none").that(stored).isNotNull()
        assertWithMessage("$what: absolute").that(stored!!.absolute).isFalse()
        assertWithMessage("$what: percent").that(stored.rate).isEqualTo(running.percent!!.toDouble())
    }

    /** The valid temporary basal records of AAPS that are not a pump Stop, oldest first. */
    fun records(): List<FakeAaps.Basal> = aaps.validBasals.filter { it.type != PumpSync.TemporaryBasalType.PUMP_SUSPEND }.sortedBy { it.timestamp }

    fun pumpHour(): Int = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(phone), ZoneId.systemDefault()).hour

    companion object {

        const val STATUS = "status"
        private const val MAX_QUEUED = 20
        val START: Long = LocalDateTime.of(2026, 12, 15, 6, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
