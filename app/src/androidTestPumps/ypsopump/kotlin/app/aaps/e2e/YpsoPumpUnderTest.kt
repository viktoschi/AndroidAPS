package app.aaps.e2e

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import app.aaps.core.interfaces.configuration.ExternalOptions
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.emulator.PumpEmulatorControl
import app.aaps.core.interfaces.pump.emulator.PumpEmulators
import app.aaps.di.testGraphs
import app.aaps.e2e.scenario.PumpScenario
import app.aaps.e2e.scenario.PumpUnderTest
import app.aaps.pump.ypsopump.YpsoPumpPlugin
import app.aaps.pump.ypsopump.compose.YpsoOverviewViewModel
import app.aaps.pump.ypsopump.compose.YpsoPairStep
import app.aaps.pump.ypsopump.compose.YpsoPairWizardViewModel
import app.aaps.pump.ypsopump.compose.YpsoWizardMode
import app.aaps.pump.ypsopump.di.YpsoAccessors
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator

/**
 * The YpsoPump driver for [PumpScenario]. The pump is paired as the wizard does it: scanned, picked and bonded, then
 * its key imported as the user pastes it, and checked on the pump. It is removed as the pump screen does it. Both use
 * their own ViewModels from the app's factory and no screen.
 *
 * The pump takes no basal program over Bluetooth, so [PumpScenario] programs it on the pump's menu before it asks AAPS
 * for a profile.
 */
class YpsoPumpUnderTest : PumpUnderTest {

    override val emulatorOption = ExternalOptions.EMULATE_YPSOPUMP
    override val pluginName: String = YpsoPumpPlugin::class.java.simpleName

    /**
     * The status read, then the history read it queues for the rows the pump wrote since the one before. Rows the
     * driver has never seen are read until the newest it knows, so this is set from what a run shows.
     */
    override val maxCommandsPerStatusRead = 25

    private val accessors get() = testGraphs.rootGraph as YpsoAccessors
    private val plugin get() = accessors.ypsoPumpPlugin

    private fun transport(): YpsoEmulatorBleTransport =
        checkNotNull(accessors.ypsoBleTransport as? YpsoEmulatorBleTransport) { "The YpsoPump emulator is not active" }

    override fun control(): PumpEmulatorControl = transport()

    /**
     * The plugin's start loads the pump it had, if any. The emulator logs each fault it fires under a tag that is off
     * by default. It is set here: reading the graph before the start would build it before the scenario chose its
     * database and emulator.
     */
    override fun awaitStarted(scenario: PumpScenario) {
        testGraphs.l.findByName(LTag.PUMPEMULATOR.tag).enable(true)
        scenario.awaitTrue("the YpsoPump driver holds the stored pump") { plugin.isEnabled() && plugin.driver.address == plugin.identity?.address }
    }

    /** As the wizard pairs: a scan, the pump picked and bonded, its key pasted and checked on the pump. */
    override fun pair(scenario: PumpScenario) {
        withViewModel(scenario, YpsoPairWizardViewModel::class.java) { wizard ->
            scenario.onMain {
                wizard.begin(YpsoWizardMode.PAIR)
                wizard.startScan()
            }
            scenario.awaitTrue("the emulated pump is found") { wizard.uiState.value.devices.isNotEmpty() }
            scenario.onMain { wizard.selectDevice(wizard.uiState.value.devices.first()) }
            scenario.awaitTrue("the wizard asks for the key (${wizard.uiState.value})") { wizard.uiState.value.step == YpsoPairStep.KEY }
            val key = transport().pump.key
            val text = key.joinToString("") { "%02x".format(it) }
            key.fill(0)
            scenario.onMain { wizard.submitKey(text) }
            scenario.awaitTrue("the key is checked on the pump (${wizard.uiState.value})", PAIR_TIMEOUT) {
                wizard.uiState.value.step == YpsoPairStep.DONE && wizard.uiState.value.message == null
            }
            scenario.onMain { wizard.end() }
        }
        scenario.awaitTrue("the pump is configured") { plugin.isConfigured() }
        scenario.awaitQueueIdle(PAIR_TIMEOUT)
    }

    /** As the pump screen removes it, once the user confirmed. */
    override fun unpair(scenario: PumpScenario) {
        withViewModel(scenario, YpsoOverviewViewModel::class.java) { overview -> scenario.onMain { overview.unpair() } }
        scenario.awaitTrue("the removal has ended", REMOVAL_TIMEOUT) { !plugin.removing.value }
        scenario.awaitQueueIdle()
        scenario.awaitTrue("no pump is paired") { !plugin.isConfigured() }
    }

    override fun restoreEmulator(saved: ByteArray, emulators: PumpEmulators) {
        emulators.getOrCreate(YpsoPumpEmulator.KEY) { YpsoPumpEmulator.restore(saved) }
    }

    /** A ViewModel from the app's factory, cleared after [block]. */
    private fun <T : ViewModel> withViewModel(scenario: PumpScenario, type: Class<T>, block: (T) -> Unit) {
        val viewModels = ViewModelStore()
        try {
            lateinit var viewModel: T
            scenario.onMain { viewModel = ViewModelProvider(viewModels, testGraphs.viewModelFactory).get(type) }
            block(viewModel)
        } finally {
            scenario.onMain { viewModels.clear() }
        }
    }

    private companion object {

        /** The key check runs on the queue, after the schedule read a start may have queued. */
        const val PAIR_TIMEOUT = 90_000L

        /** The removal tries the pump first, and out of range waits until the queue gives up on the link. */
        const val REMOVAL_TIMEOUT = 150_000L
    }
}
