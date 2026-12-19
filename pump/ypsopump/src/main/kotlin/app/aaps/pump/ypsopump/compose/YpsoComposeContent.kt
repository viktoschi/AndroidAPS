package app.aaps.pump.ypsopump.compose

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import app.aaps.core.interfaces.pump.BlePreCheck
import app.aaps.core.ui.compose.ComposablePluginContent
import app.aaps.core.ui.compose.ToolbarConfig
import app.aaps.core.ui.compose.dialogs.OkCancelDialog
import app.aaps.core.ui.compose.metroViewModel
import app.aaps.core.ui.compose.pump.BlePreCheckHost
import app.aaps.core.ui.compose.pump.KeepScreenOnEffect
import app.aaps.core.ui.compose.pump.PumpOverviewScreen
import app.aaps.pump.ypsopump.R

class YpsoComposeContent(
    private val pluginName: String,
    private val blePreCheck: BlePreCheck
) : ComposablePluginContent {

    @Composable
    override fun Render(setToolbarConfig: (ToolbarConfig) -> Unit, onNavigateBack: () -> Unit, onSettings: (() -> Unit)?) {
        val overview: YpsoOverviewViewModel = metroViewModel()
        val pairing: YpsoPairWizardViewModel = metroViewModel()
        var wizard by rememberSaveable { mutableStateOf<YpsoWizardMode?>(null) }
        var bleReady by rememberSaveable { mutableStateOf(false) }
        var confirmUnpair by rememberSaveable { mutableStateOf(false) }
        val pairingTitle = stringResource(R.string.ypsopump_pairing)
        val back = stringResource(app.aaps.core.ui.R.string.back)
        val leaveWizard = {
            pairing.end()
            wizard = null
            bleReady = false
        }

        LaunchedEffect(wizard) {
            setToolbarConfig(
                if (wizard == null) ToolbarConfig(
                    title = pluginName,
                    navigationIcon = { IconButton(onClick = onNavigateBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = back) } },
                    actions = { onSettings?.let { IconButton(onClick = it) { Icon(Icons.Filled.Settings, contentDescription = null) } } }
                ) else ToolbarConfig(
                    title = pairingTitle,
                    navigationIcon = { IconButton(onClick = leaveWizard) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = back) } },
                    actions = {}
                )
            )
        }
        NavigationBackHandler(
            state = rememberNavigationEventState(NavigationEventInfo.None),
            isBackEnabled = wizard != null,
            onBackCompleted = leaveWizard
        )
        LaunchedEffect(overview) {
            overview.events.collect { event ->
                when (event) {
                    YpsoOverviewEvent.PAIR           -> wizard = YpsoWizardMode.PAIR
                    YpsoOverviewEvent.IMPORT_KEY     -> wizard = YpsoWizardMode.IMPORT_KEY
                    YpsoOverviewEvent.BOND_AGAIN     -> wizard = YpsoWizardMode.BOND_AGAIN
                    YpsoOverviewEvent.CONFIRM_UNPAIR -> confirmUnpair = true
                }
            }
        }
        if (confirmUnpair) OkCancelDialog(
            title = pluginName,
            icon = Icons.Filled.Bluetooth,
            message = remember { overview.unpairQuestion() },
            onConfirm = {
                overview.unpair()
                confirmUnpair = false
            },
            onDismiss = { confirmUnpair = false }
        )

        when (val mode = wizard) {
            null -> {
                val state by overview.uiState.collectAsStateWithLifecycle()
                PumpOverviewScreen(state = state)
            }

            else -> {
                KeepScreenOnEffect()
                if (!bleReady) BlePreCheckHost(blePreCheck = blePreCheck, onReady = { bleReady = true }, onFailed = leaveWizard)
                else {
                    LaunchedEffect(pairing, mode) { pairing.begin(mode) }
                    YpsoPairWizardScreen(viewModel = pairing, mode = mode, onFinish = leaveWizard, onCancel = leaveWizard)
                }
            }
        }
    }
}
