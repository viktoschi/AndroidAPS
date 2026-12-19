package app.aaps.pump.ypsopump.compose

import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.pump.ble.BleAdapter
import app.aaps.core.interfaces.pump.ble.BleScanner
import app.aaps.core.interfaces.pump.ble.ScannedDevice
import app.aaps.pump.ypsopump.R
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.keys.YpsoStringNonKey
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.verifyNoInteractions
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalCoroutinesApi::class)
class YpsoPairWizardViewModelTest {

    private var bondsAccepted = true
    private var bondRequests = 0
    private var scansStopped = 0
    private var otherBonds = emptyList<ScannedDevice>()

    /**
     * The emulator, except that a bond is only asked for until [bondsAccepted], scan stops are counted, and the phone is
     * also bonded to [otherBonds].
     */
    private val fixture = PluginFixture { emulator ->
        object : YpsoBleTransport by emulator {
            override fun bondedDevices(): List<ScannedDevice> = emulator.bondedDevices() + otherBonds
            override val adapter: BleAdapter = object : BleAdapter by emulator.adapter {
                override fun createBond(address: String): Boolean {
                    bondRequests++
                    return bondsAccepted && emulator.adapter.createBond(address)
                }
            }
            override val scanner: BleScanner = object : BleScanner by emulator.scanner {
                override fun stopScan() {
                    scansStopped++
                }
            }
        }
    }
    private val emulator: YpsoEmulatorBleTransport get() = fixture.emulator

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
        fixture.close()
    }

    private fun TestScope.wizard(): YpsoPairWizardViewModel {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        return YpsoPairWizardViewModel(fixture.plugin, fixture.rh, fixture.commandQueue, fixture.transport).also { runCurrent() }
    }

    @Test
    fun `a pump the scan found before the wizard began is kept`() = runTest {
        val wizard = wizard()

        scan(wizard)
        wizard.begin(YpsoWizardMode.PAIR)

        assertThat(wizard.uiState.value.devices.map { it.address }).containsExactly(fixture.pump.address)
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.SCAN)
        assertThat(wizard.uiState.value.mode).isEqualTo(YpsoWizardMode.PAIR)
    }

    @Test
    fun `a pump the scan finds after the wizard began is listed, and beginning again on recreation keeps it`() = runTest {
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.PAIR)

        scan(wizard)
        wizard.begin(YpsoWizardMode.PAIR)

        assertThat(wizard.uiState.value.devices.map { it.address }).containsExactly(fixture.pump.address)
    }

    @Test
    fun `a pump the phone is bonded to is listed before any scan`() = runTest {
        emulator.adapter.createBond(fixture.pump.address)
        val wizard = wizard()

        wizard.begin(YpsoWizardMode.PAIR)

        assertThat(wizard.uiState.value.devices.map { it.address }).containsExactly(fixture.pump.address)
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.SCAN)
    }

    @Test
    fun `a bonded pump the scan found too is listed once`() = runTest {
        val wizard = wizard()
        scan(wizard)
        emulator.adapter.createBond(fixture.pump.address)

        wizard.begin(YpsoWizardMode.PAIR)

        assertThat(wizard.uiState.value.devices.map { it.address }).containsExactly(fixture.pump.address)
    }

    @Test
    fun `of the bonded devices only YpsoPumps whose address belongs to their name are listed, and none is chosen`() = runTest {
        emulator.adapter.createBond(fixture.pump.address)
        otherBonds = listOf(
            ScannedDevice("YpsoPump_10000002", "EC:2A:F0:00:00:02"),
            ScannedDevice("YpsoPump_10000003", "EC:2A:F0:00:00:09"),
            ScannedDevice("Headset", "00:11:22:33:44:55")
        )
        val wizard = wizard()

        wizard.begin(YpsoWizardMode.PAIR)
        runCurrent()

        assertThat(wizard.uiState.value.devices.map { it.address }).containsExactly(fixture.pump.address, "EC:2A:F0:00:00:02")
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.SCAN)
        assertThat(fixture.plugin.driver.address).isNull()
    }

    @Test
    fun `choosing a bonded pump asks for no new bond and reaches the key step`() = runTest {
        emulator.adapter.createBond(fixture.pump.address)
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.PAIR)

        wizard.selectDevice(wizard.uiState.value.devices.single())
        runCurrent()

        assertThat(bondRequests).isEqualTo(0)
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.KEY)
        assertThat(fixture.plugin.driver.address).isEqualTo(fixture.pump.address)
    }

    @Test
    fun `no step is shown until the wizard began`() = runTest {
        val wizard = wizard()
        assertThat(wizard.uiState.value.mode).isNull()

        wizard.begin(YpsoWizardMode.IMPORT_KEY)

        assertThat(wizard.uiState.value.mode).isEqualTo(YpsoWizardMode.IMPORT_KEY)
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.KEY)
    }

    @Test
    fun `cancelling while the phone bonds stops the scan and pairs nothing, even when the bond completes later`() = runTest {
        bondsAccepted = false
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.PAIR)
        scan(wizard)
        wizard.selectDevice(wizard.uiState.value.devices.single())
        runCurrent()
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.BOND)
        val stopsBefore = scansStopped

        wizard.end()
        emulator.adapter.createBond(fixture.pump.address)
        advanceTimeBy(120_000)
        runCurrent()

        assertThat(scansStopped).isGreaterThan(stopsBefore)
        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(fixture.plugin.driver.address).isNull()
    }

    @Test
    fun `entering the wizard again after a cancel starts clean`() = runTest {
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.PAIR)
        scan(wizard)

        wizard.end()
        wizard.begin(YpsoWizardMode.PAIR)

        assertThat(wizard.uiState.value.devices).isEmpty()
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.SCAN)
        assertThat(wizard.uiState.value.message).isNull()
    }

    @Test
    fun `bonding again is asked for once however often the screen begins it`() = runTest {
        fixture.plugin.pairPump(fixture.identity, fixture.pump.name)
        bondsAccepted = false
        val wizard = wizard()

        wizard.begin(YpsoWizardMode.BOND_AGAIN)
        runCurrent()
        wizard.begin(YpsoWizardMode.BOND_AGAIN)
        runCurrent()

        assertThat(bondRequests).isEqualTo(1)
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.BOND)
    }

    @Test
    fun `bonding again with no pump paired says so`() = runTest {
        val wizard = wizard()

        wizard.begin(YpsoWizardMode.BOND_AGAIN)
        runCurrent()

        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.DONE)
        assertThat(wizard.uiState.value.message).isEqualTo(fixture.rh.gs(R.string.ypsopump_no_pump))
        assertThat(bondRequests).isEqualTo(0)
    }

    @Test
    fun `a pump found and bonded is paired and the wizard asks for its key`() = runTest {
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.PAIR)
        scan(wizard)

        wizard.selectDevice(wizard.uiState.value.devices.single())
        runCurrent()

        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.KEY)
        assertThat(fixture.plugin.driver.address).isEqualTo(fixture.pump.address)
    }

    @Test
    fun `beginning another mode while the phone bonds stops that bond's pairing`() = runTest {
        bondsAccepted = false
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.PAIR)
        scan(wizard)
        wizard.selectDevice(wizard.uiState.value.devices.single())
        runCurrent()
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.BOND)

        wizard.begin(YpsoWizardMode.IMPORT_KEY)
        emulator.adapter.createBond(fixture.pump.address)
        advanceTimeBy(120_000)
        runCurrent()

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(fixture.plugin.driver.address).isNull()
    }

    @Test
    fun `pairing while YpsoPump is not the selected pump says so and pairs nothing`() = runTest {
        fixture.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.PAIR)
        scan(wizard)

        wizard.selectDevice(wizard.uiState.value.devices.single())
        runCurrent()

        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.DONE)
        assertThat(wizard.uiState.value.message).isEqualTo(fixture.rh.gs(R.string.ypsopump_not_active_pump))
        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(fixture.plugin.driver.address).isNull()
    }

    /** The emulator advertises from its own thread, so the listing is waited for. */
    private fun TestScope.scan(wizard: YpsoPairWizardViewModel) {
        wizard.startScan()
        val deadline = System.nanoTime() + 5_000_000_000
        while (wizard.uiState.value.devices.isEmpty()) {
            check(System.nanoTime() < deadline) { "the scan listed no pump" }
            Thread.sleep(5)
            runCurrent()
        }
    }

    private fun TestScope.pairToKeyStep(wizard: YpsoPairWizardViewModel) {
        wizard.begin(YpsoWizardMode.PAIR)
        scan(wizard)
        wizard.selectDevice(wizard.uiState.value.devices.single())
        runCurrent()
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.KEY)
        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isEqualTo(fixture.pump.address)
    }

    @Test
    fun `leaving at the key step removes the pump this wizard paired, quietly`() = runTest {
        val wizard = wizard()
        pairToKeyStep(wizard)
        clearInvocations(fixture.commandQueue)

        wizard.end()
        runCurrent()

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(fixture.stored[YpsoStringNonKey.Name.key]).isNull()
        assertThat(fixture.plugin.driver.address).isNull()
        fixture.assertNothingQueued()
        verifyNoInteractions(fixture.notificationManager)
    }

    @Test
    fun `leaving the key step after a key was refused still removes the pump this wizard paired`() = runTest {
        val wizard = wizard()
        pairToKeyStep(wizard)
        wizard.submitKey("zz")
        assertThat(wizard.uiState.value.message).isEqualTo(fixture.rh.gs(R.string.ypsopump_key_invalid))

        wizard.end()

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isNull()
    }

    @Test
    fun `leaving an import of a key for a pump paired before keeps the pump and its key`() = runTest {
        fixture.pairWithKey()
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.IMPORT_KEY)
        runCurrent()

        wizard.end()

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isEqualTo(fixture.pump.address)
        assertThat(fixture.plugin.driver.hasKey).isTrue()
        assertThat(fixture.store.session).isNotNull()
    }

    @Test
    fun `leaving after the key was verified keeps the pump`() = runTest {
        fixture.customCommand = { command ->
            fixture.connect()
            fixture.plugin.executeCustomCommand(command)!!
        }
        val wizard = wizard()
        pairToKeyStep(wizard)

        wizard.submitKey(fixture.pump.key.hex())
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { while (wizard.uiState.value.step == YpsoPairStep.CHECK) delay(10) }
        }
        runCurrent()
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.DONE)

        wizard.end()

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isEqualTo(fixture.pump.address)
        assertThat(fixture.plugin.driver.hasKey).isTrue()
    }

    @Test
    fun `leaving the pair wizard after choosing the pump that is already paired with its key keeps the pump and the key`() = runTest {
        fixture.pairWithKey()
        fixture.plugin.disconnect("test")
        val wizard = wizard()
        pairToKeyStep(wizard)
        wizard.submitKey(fixture.pump.key.hex())
        assertThat(wizard.uiState.value.message).isEqualTo(fixture.rh.gs(R.string.ypsopump_key_already_installed))

        wizard.end()

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isEqualTo(fixture.pump.address)
        assertThat(fixture.plugin.driver.hasKey).isTrue()
        assertThat(fixture.store.session).isNotNull()
    }

    @Test
    fun `a wizard cleared at the key step removes the pump it paired`() = runTest {
        val wizard = wizard()
        pairToKeyStep(wizard)

        YpsoPairWizardViewModel::class.java.getDeclaredMethod("onCleared").apply { isAccessible = true }.invoke(wizard)

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(fixture.plugin.driver.address).isNull()
    }

    @Test
    fun `beginning another mode after this wizard paired a pump without a key removes it`() = runTest {
        val wizard = wizard()
        pairToKeyStep(wizard)

        wizard.begin(YpsoWizardMode.IMPORT_KEY)

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isNull()
    }

    @Test
    fun `importing a key while YpsoPump is not the selected pump says so and queues nothing`() = runTest {
        fixture.pairWithKey()
        fixture.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        clearInvocations(fixture.commandQueue)
        val wizard = wizard()

        wizard.begin(YpsoWizardMode.IMPORT_KEY)
        runCurrent()

        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.DONE)
        assertThat(wizard.uiState.value.message).isEqualTo(fixture.rh.gs(R.string.ypsopump_not_active_pump))
        fixture.assertNothingQueued()
    }

    @Test
    fun `a key entered after YpsoPump stopped being the selected pump is answered with that`() = runTest {
        fixture.emulator.adapter.createBond(fixture.pump.address)
        fixture.plugin.pairPump(fixture.identity, fixture.pump.name)
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.IMPORT_KEY)
        fixture.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        clearInvocations(fixture.commandQueue)

        wizard.submitKey(fixture.pump.key.hex())
        runCurrent()

        assertThat(wizard.uiState.value.message).isEqualTo(fixture.rh.gs(R.string.ypsopump_not_active_pump))
        fixture.assertNothingQueued()
    }

    @Test
    fun `bonding again while YpsoPump is not the selected pump says so, asks for no bond and queues nothing`() = runTest {
        fixture.pairWithKey()
        fixture.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        clearInvocations(fixture.commandQueue)
        val wizard = wizard()

        wizard.begin(YpsoWizardMode.BOND_AGAIN)
        advanceTimeBy(120_000)
        runCurrent()

        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.DONE)
        assertThat(wizard.uiState.value.message).isEqualTo(fixture.rh.gs(R.string.ypsopump_not_active_pump))
        assertThat(bondRequests).isEqualTo(0)
        fixture.assertNothingQueued()
    }

    @Test
    fun `a bond made again after YpsoPump stopped being the selected pump queues no status read`() = runTest {
        fixture.pairWithKey()
        emulator.adapter.removeBond(fixture.pump.address)
        bondsAccepted = false
        val wizard = wizard()
        wizard.begin(YpsoWizardMode.BOND_AGAIN)
        runCurrent()
        fixture.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        clearInvocations(fixture.commandQueue)

        emulator.adapter.createBond(fixture.pump.address)
        advanceTimeBy(2_000)
        runCurrent()

        assertThat(wizard.uiState.value.message).isEqualTo(fixture.rh.gs(R.string.ypsopump_not_active_pump))
        fixture.assertNothingQueued()
    }

    @Test
    fun `leaving while the key is checked removes the pump this wizard paired, whatever the queued check does later`() = runTest {
        val release = CompletableDeferred<Unit>()
        val ran = CompletableDeferred<Unit>()
        fixture.customCommand = { command ->
            fixture.scope.async {
                release.await()
                if (fixture.plugin.isConfigured()) fixture.connect()
                fixture.plugin.executeCustomCommand(command)!!.also { ran.complete(Unit) }
            }.await()
        }
        val wizard = wizard()
        pairToKeyStep(wizard)
        wizard.submitKey(fixture.pump.key.hex())
        runCurrent()
        assertThat(wizard.uiState.value.step).isEqualTo(YpsoPairStep.CHECK)

        wizard.end()
        release.complete(Unit)
        withContext(Dispatchers.Default) { withTimeout(10_000) { ran.await() } }

        assertThat(fixture.stored[YpsoStringNonKey.Address.key]).isNull()
        assertThat(fixture.plugin.driver.address).isNull()
        assertThat(fixture.store.session).isNull()
    }
}


private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
