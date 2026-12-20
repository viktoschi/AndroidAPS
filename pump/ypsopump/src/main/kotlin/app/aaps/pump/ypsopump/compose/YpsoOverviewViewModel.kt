package app.aaps.pump.ypsopump.compose

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Update
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.ui.compose.ScreenAction
import app.aaps.core.ui.compose.StatusLevel
import app.aaps.core.ui.compose.pump.PumpCommunicationStatus
import app.aaps.core.ui.compose.pump.PumpInfoRow
import app.aaps.core.ui.compose.pump.PumpOverviewUiState
import app.aaps.core.ui.compose.pump.StatusBanner
import app.aaps.core.ui.compose.pump.tickerFlow
import app.aaps.pump.ypsopump.R
import app.aaps.pump.ypsopump.YpsoPumpPlugin
import app.aaps.pump.ypsopump.driver.YpsoProblem
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import app.aaps.core.interfaces.R as InterfacesR
import app.aaps.core.ui.R as CoreUiR

enum class YpsoOverviewEvent { PAIR, IMPORT_KEY, BOND_AGAIN, CONFIRM_UNPAIR }

@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@ViewModelKey
@Stable
@Inject
class YpsoOverviewViewModel(
    private val plugin: YpsoPumpPlugin,
    private val rh: ResourceHelper,
    private val commandQueue: CommandQueue,
    private val dateUtil: DateUtil,
    rxBus: RxBus
) : ViewModel() {

    private val _events = MutableSharedFlow<YpsoOverviewEvent>(extraBufferCapacity = 5)
    val events: SharedFlow<YpsoOverviewEvent> = _events

    private val communicationStatus = PumpCommunicationStatus(rxBus, commandQueue, rh, viewModelScope)

    val uiState: StateFlow<PumpOverviewUiState> =
        combine(
            listOf(plugin.driver.paired, plugin.driver.reading, plugin.driver.problem, plugin.driver.firmware, plugin.removing, communicationStatus.refreshTrigger, tickerFlow(60_000L))
        ) { build() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), build())

    fun unpair() {
        plugin.removePump()
    }

    fun unpairQuestion(): String = rh.gs(if (plugin.storesKey()) R.string.ypsopump_unpair_confirm else R.string.ypsopump_unpair_confirm_no_key)

    private fun build(): PumpOverviewUiState {
        val driver = plugin.driver
        val active = plugin.isEnabled()
        val removing = plugin.removing.value
        val paired = if (active) driver.address != null else plugin.identity != null
        val reading = driver.reading.value
        val status = reading?.status
        val problem = driver.problem.value
        val rows = if (!paired) emptyList() else buildList {
            add(PumpInfoRow(rh.gs(CoreUiR.string.serial_number), plugin.serialNumber()))
            if (!active) return@buildList
            add(
                PumpInfoRow(
                    rh.gs(R.string.ypsopump_key),
                    when {
                        problem == YpsoProblem.KEY_REJECTED -> rh.gs(R.string.ypsopump_key_rejected)
                        driver.hasKey                       -> rh.gs(R.string.ypsopump_key_ok)
                        else                                -> rh.gs(R.string.ypsopump_key_missing)
                    },
                    if (driver.hasKey) StatusLevel.NORMAL else StatusLevel.CRITICAL
                )
            )
            if (problem == YpsoProblem.BOND_LOST) add(PumpInfoRow(rh.gs(R.string.ypsopump_bond), rh.gs(R.string.ypsopump_bond_lost_here), StatusLevel.CRITICAL))
            driver.firmware.value?.let { add(PumpInfoRow(rh.gs(CoreUiR.string.firmware), rh.gs(R.string.ypsopump_firmware_version, it.major, it.minor, it.patch))) }
            if (reading != null && status != null) {
                add(PumpInfoRow(rh.gs(CoreUiR.string.last_connection_label), dateUtil.timeString(reading.at)))
                add(
                    PumpInfoRow(
                        rh.gs(R.string.ypsopump_mode),
                        rh.gs(if (status.mode == PumpMode.RUNNING) R.string.ypsopump_running else R.string.ypsopump_stopped),
                        if (reading.delivering) StatusLevel.NORMAL else StatusLevel.WARNING
                    )
                )
                add(
                    PumpInfoRow(
                        rh.gs(CoreUiR.string.reservoir_label),
                        when (val level = status.reservoir) {
                            is Reservoir.Level -> rh.gs(InterfacesR.string.format_insulin_units, level.centiUnits / 100.0)
                            Reservoir.Unknown  -> rh.gs(R.string.ypsopump_level_unknown)
                        },
                        if (status.reservoir is Reservoir.Unknown) StatusLevel.WARNING else StatusLevel.NORMAL
                    )
                )
                add(PumpInfoRow(rh.gs(CoreUiR.string.battery_label), rh.gs(R.string.ypsopump_battery_bars, status.batteryBars)))
                if (status.tempBasalMinutesRemaining > 0)
                    add(PumpInfoRow(rh.gs(CoreUiR.string.tempbasal_label), rh.gs(R.string.ypsopump_temp_basal, status.tempBasalPercent.toInt(), status.tempBasalMinutesRemaining.toInt())))
            }
        }
        val primary = if (!active || removing) emptyList() else listOf(
            ScreenAction(rh.gs(CoreUiR.string.refresh), Icons.Filled.Refresh, visible = plugin.isConfigured()) {
                if (plugin.isEnabled()) viewModelScope.launch { commandQueue.readStatus(rh.gs(CoreUiR.string.clicked_connect_to_pump)) }
            },
            ScreenAction(rh.gs(R.string.ypsopump_read_basal_program), Icons.Filled.Schedule, visible = paired && driver.hasKey) {
                if (plugin.isEnabled()) plugin.readScheduleNow()
            },
            ScreenAction(rh.gs(R.string.ypsopump_read_rings), Icons.Filled.Notifications, visible = paired && driver.hasKey) {
                if (plugin.isEnabled()) plugin.readRingsNow()
            },
            ScreenAction(rh.gs(R.string.ypsopump_sync_clock), Icons.Filled.Update, visible = paired && driver.hasKey) {
                if (plugin.isEnabled()) plugin.syncClockNow()
            }
        )
        val management = when {
            removing -> emptyList()
            !paired  -> if (active) listOf(ScreenAction(rh.gs(CoreUiR.string.pump_pair), Icons.Filled.Bluetooth) { _events.tryEmit(YpsoOverviewEvent.PAIR) }) else emptyList()
            else     -> buildList {
                if (active) {
                    add(ScreenAction(rh.gs(R.string.ypsopump_import_key), Icons.Filled.Key) { _events.tryEmit(YpsoOverviewEvent.IMPORT_KEY) })
                    if (problem == YpsoProblem.BOND_LOST)
                        add(ScreenAction(rh.gs(R.string.ypsopump_bond_again), Icons.Filled.Bluetooth) { _events.tryEmit(YpsoOverviewEvent.BOND_AGAIN) })
                }
                add(ScreenAction(rh.gs(CoreUiR.string.pump_unpair), Icons.Filled.Bluetooth) { _events.tryEmit(YpsoOverviewEvent.CONFIRM_UNPAIR) })
            }
        }
        val banner = when {
            removing -> StatusBanner(rh.gs(R.string.ypsopump_unpairing), StatusLevel.WARNING)
            !active  -> StatusBanner(rh.gs(if (paired) R.string.ypsopump_not_selected_paired else R.string.ypsopump_not_selected), StatusLevel.WARNING)
            !paired  -> StatusBanner(rh.gs(R.string.ypsopump_no_pump))
            else     -> communicationStatus.statusBanner()
        }
        return PumpOverviewUiState(
            statusBanner = banner,
            queueStatus = communicationStatus.queueStatus(),
            infoRows = rows,
            primaryActions = primary,
            managementActions = management
        )
    }
}
