package app.aaps.pump.ypsopump.compose

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aaps.core.interfaces.pump.ble.ScannedDevice
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.pump.ypsopump.R
import app.aaps.pump.ypsopump.YpsoPumpPlugin
import app.aaps.pump.ypsopump.di.YpsoBle
import app.aaps.pump.ypsopump.driver.KeyImport
import app.aaps.pump.ypsopump.driver.KeyOffer
import app.aaps.pump.ypsopump.driver.YpsoIdentity
import app.aaps.pump.ypsopump.driver.YpsoKeyImport
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class YpsoWizardMode { PAIR, IMPORT_KEY, BOND_AGAIN }

enum class YpsoPairStep { SCAN, BOND, KEY, CHECK, DONE }

/** [mode] is null until [YpsoPairWizardViewModel.begin]; no step is shown before it. */
data class YpsoPairUiState(
    val mode: YpsoWizardMode? = null,
    val step: YpsoPairStep = YpsoPairStep.SCAN,
    val devices: List<ScannedDevice> = emptyList(),
    val message: String? = null,
    val done: String = ""
)

@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@ViewModelKey
@Stable
@Inject
class YpsoPairWizardViewModel(
    private val plugin: YpsoPumpPlugin,
    private val rh: ResourceHelper,
    private val commandQueue: CommandQueue,
    @param:YpsoBle private val transport: YpsoBleTransport
) : ViewModel() {

    private val _uiState = MutableStateFlow(YpsoPairUiState())
    val uiState: StateFlow<YpsoPairUiState> = _uiState.asStateFlow()

    private var mode: YpsoWizardMode? = null
    private var work: Job? = null

    /** The pump this run of the wizard paired, until its key is verified. */
    private var pairedHere: YpsoIdentity? = null

    init {
        viewModelScope.launch {
            transport.scanner.scannedDevices.collect { scanned ->
                if (!YpsoIdentity.DEVICE_NAME.matches(scanned.name)) return@collect
                _uiState.update { state -> if (state.devices.any { it.address == scanned.address }) state else state.copy(devices = state.devices + scanned) }
            }
        }
    }

    /** Starts the wizard in [mode], once until [end]: a screen composed again does not restart it, nor drop a pump found. */
    fun begin(mode: YpsoWizardMode) {
        if (this.mode == mode) return
        work?.cancel()
        abandonPairing()
        this.mode = mode
        _uiState.update { it.copy(mode = mode) }
        when {
            mode != YpsoWizardMode.PAIR && !plugin.isEnabled() -> stopAt(mode, R.string.ypsopump_not_active_pump)
            mode == YpsoWizardMode.PAIR                        -> _uiState.update { YpsoPairUiState(mode, YpsoPairStep.SCAN, devices = (bondedPumps() + it.devices).distinctBy { d -> d.address }) }
            mode == YpsoWizardMode.IMPORT_KEY                  -> _uiState.update { YpsoPairUiState(mode, YpsoPairStep.KEY, devices = it.devices) }
            else                                               -> plugin.identity?.let { bond(it, "", again = true) } ?: stopAt(mode, R.string.ypsopump_no_pump)
        }
    }

    /** Stops the scan and whatever the wizard was doing, so the next [begin] starts clean. */
    fun end() {
        mode = null
        stopScan()
        work?.cancel()
        work = null
        abandonPairing()
        _uiState.value = YpsoPairUiState()
    }

    private fun stopAt(mode: YpsoWizardMode, message: Int) =
        _uiState.update { YpsoPairUiState(mode, YpsoPairStep.DONE, devices = it.devices, message = rh.gs(message)) }

    private fun abandonPairing() {
        pairedHere?.let(plugin::abandonPairing)
        pairedHere = null
    }

    private fun bondedPumps() = transport.bondedDevices().filter { YpsoIdentity.of(it.name, it.address) != null }

    fun startScan() = transport.scanner.startScan()
    fun stopScan() = transport.scanner.stopScan()

    fun selectDevice(device: ScannedDevice) {
        stopScan()
        val identity = YpsoIdentity.of(device.name, device.address)
        if (identity == null) {
            _uiState.update { it.copy(message = rh.gs(R.string.ypsopump_not_a_ypsopump)) }
            return
        }
        bond(identity, device.name, again = false)
    }

    private fun bond(identity: YpsoIdentity, name: String, again: Boolean) {
        _uiState.update { it.copy(step = YpsoPairStep.BOND, message = null) }
        work?.cancel()
        work = viewModelScope.launch {
            val adapter = transport.adapter
            if (!adapter.isDeviceBonded(identity.address)) adapter.createBond(identity.address)
            var waited = 0
            while (!adapter.isDeviceBonded(identity.address) && waited < BOND_WAIT_SECONDS) {
                delay(1_000)
                waited++
            }
            if (!adapter.isDeviceBonded(identity.address)) {
                _uiState.update { it.copy(step = if (again) YpsoPairStep.DONE else YpsoPairStep.SCAN, message = rh.gs(R.string.ypsopump_bond_failed)) }
                return@launch
            }
            if (again) {
                if (!plugin.isEnabled()) {
                    _uiState.update { it.copy(step = YpsoPairStep.DONE, message = rh.gs(R.string.ypsopump_not_active_pump)) }
                    return@launch
                }
                _uiState.update { it.copy(step = YpsoPairStep.DONE, done = rh.gs(R.string.ypsopump_bonded_again)) }
                commandQueue.readStatus(rh.gs(R.string.ypsopump_bonded_again))
            } else if (plugin.pairPump(identity, name)) {
                pairedHere = identity
                _uiState.update { it.copy(step = YpsoPairStep.KEY) }
            } else {
                _uiState.update { it.copy(step = YpsoPairStep.DONE, message = rh.gs(R.string.ypsopump_not_active_pump)) }
            }
        }
    }

    fun submitKey(text: String) {
        val paired = plugin.identity ?: return
        val reason = when (val read = YpsoKeyImport.parse(text, paired)) {
            is KeyImport.Candidate -> {
                val offer = plugin.offerKey(read.key)
                read.key.fill(0)
                when (offer) {
                    KeyOffer.Pending          -> null
                    KeyOffer.RejectedKey      -> R.string.ypsopump_key_rejected_again
                    KeyOffer.AlreadyInstalled -> R.string.ypsopump_key_already_installed
                    KeyOffer.NoPump           -> if (plugin.isEnabled()) R.string.ypsopump_no_pump else R.string.ypsopump_not_active_pump
                }
            }

            is KeyImport.Invalid   -> when (read.reason) {
                KeyImport.Reason.NOT_A_KEY, KeyImport.Reason.NOT_A_SESSION_FILE -> R.string.ypsopump_key_invalid
                KeyImport.Reason.ZERO_KEY                                       -> R.string.ypsopump_key_zero
                KeyImport.Reason.IDENTITY_INCONSISTENT                          -> R.string.ypsopump_key_inconsistent
                KeyImport.Reason.OTHER_PUMP                                     -> R.string.ypsopump_key_other_pump
            }
        }
        if (reason != null) {
            _uiState.update { it.copy(message = rh.gs(reason)) }
            return
        }
        _uiState.update { it.copy(step = YpsoPairStep.CHECK, message = null) }
        work?.cancel()
        work = viewModelScope.launch {
            val result = plugin.verifyOfferedKey()
            if (result.success) pairedHere = null
            _uiState.update {
                if (result.success) it.copy(step = YpsoPairStep.DONE, done = rh.gs(R.string.ypsopump_paired))
                else it.copy(step = YpsoPairStep.KEY, message = result.comment.ifEmpty { rh.gs(R.string.ypsopump_key_not_accepted) })
            }
        }
    }

    override fun onCleared() {
        work?.cancel()
        abandonPairing()
        stopScan()
        super.onCleared()
    }

    private companion object {

        const val BOND_WAIT_SECONDS = 60
    }
}
