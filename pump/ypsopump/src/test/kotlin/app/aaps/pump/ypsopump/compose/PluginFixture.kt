package app.aaps.pump.ypsopump.compose

import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.insulin.ConcentrationHelper
import app.aaps.core.interfaces.logging.UserEntryLogger
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.pump.BlePreCheck
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.queue.CustomCommand
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.keys.interfaces.NonPreferenceKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.StringNonPreferenceKey
import app.aaps.pump.ypsopump.FakeResult
import app.aaps.pump.ypsopump.MemorySessionStore
import app.aaps.pump.ypsopump.TestVault
import app.aaps.pump.ypsopump.YpsoPumpPlugin
import app.aaps.pump.ypsopump.YpsoReadHistory
import app.aaps.pump.ypsopump.YpsoReadSchedule
import app.aaps.pump.ypsopump.driver.YpsoIdentity
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import app.aaps.shared.tests.AAPSLoggerTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import kotlinx.coroutines.runBlocking
import kotlin.random.Random

/**
 * The plugin on the emulator in real time with fast frames, for the screens' view models. The command queue runs a
 * custom command on the plugin; [rh] answers every string with its resource id and arguments.
 */
class PluginFixture(wrap: (YpsoEmulatorBleTransport) -> YpsoBleTransport = { it }) {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pump = YpsoPumpEmulator(random = Random(21))
    val emulator = YpsoEmulatorBleTransport(pump, scope = scope, callbackTimeoutMillis = 300, frameMillis = 1)
    val transport = wrap(emulator)
    val stored = mutableMapOf<String, String>()
    private val preferences: Preferences = mock {
        on { get(any<StringNonPreferenceKey>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] ?: "" }
        on { put(any<StringNonPreferenceKey>(), any<String>()) } doAnswer { stored[(it.arguments[0] as StringNonPreferenceKey).key] = it.arguments[1] as String }
        on { remove(any<NonPreferenceKey>()) } doAnswer { stored.remove((it.arguments[0] as NonPreferenceKey).key); Unit }
    }
    val rh: ResourceHelper = mock(defaultAnswer = { call ->
        if (call.method.returnType == String::class.java) call.arguments.joinToString(" ") { arg -> (arg as? Array<*>)?.joinToString(" ") ?: arg.toString() } else null
    })
    var customCommand: suspend (CustomCommand) -> PumpEnactResult = {
        if (it is YpsoReadHistory || it is YpsoReadSchedule) FakeResult().success(true) else plugin.executeCustomCommand(it) ?: FakeResult().success(true)
    }
    val commandQueue: CommandQueue = mock {
        onBlocking { customCommand(any()) } doSuspendableAnswer { customCommand(it.arguments[0] as CustomCommand) }
    }
    val store = MemorySessionStore()
    val notificationManager: NotificationManager = mock()
    val plugin = YpsoPumpPlugin(
        AAPSLoggerTest(), rh, preferences, commandQueue, notificationManager, mock<BlePreCheck>(),
        transport, store, TestVault(), mock<PumpSync>(), mock<UserEntryLogger>(), mock<YpsoHistoryLedger> {
            on { tempBasalAttempts } doReturn mock()
            on { bolusAttempts } doReturn mock()
        },
        mock<PersistenceLayer>(), mock<BolusProgressData>(), mock<ConcentrationHelper>(), { FakeResult() }
    )
    val identity = YpsoIdentity(pump.serial, pump.address)

    init {
        plugin.elapsed = { System.nanoTime() / 1_000_000 }
        plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
    }

    /** Bonded, paired and its key installed, with the link left open. */
    suspend fun pairWithKey() {
        emulator.adapter.createBond(pump.address)
        plugin.pairPump(identity, pump.name)
        plugin.offerKey(pump.key)
        connect()
        check(plugin.verifyOfferedKey().success)
    }

    /** Returns once the connection attempt has ended, so what it read is in the driver. */
    suspend fun connect() = withContext(Dispatchers.Default) {
        plugin.connect("test")
        withTimeout(5_000) { while (!plugin.isConnected() || plugin.isConnecting()) delay(10) }
    }

    fun assertNothingQueued() = runBlocking {
        verify(commandQueue, never()).customCommand(any())
        verify(commandQueue, never()).readStatus(any())
    }

    fun close() = scope.cancel()

    /** Stops the plugin, then cancels and joins what the emulator started. */
    suspend fun stop() {
        plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        scope.coroutineContext.job.cancelAndJoin()
    }
}
