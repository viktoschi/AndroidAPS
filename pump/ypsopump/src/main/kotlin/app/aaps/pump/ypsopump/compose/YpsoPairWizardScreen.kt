package app.aaps.pump.ypsopump.compose

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aaps.core.ui.compose.pump.BleScanStep
import app.aaps.core.ui.compose.pump.WizardButton
import app.aaps.core.ui.compose.pump.WizardScreen
import app.aaps.core.ui.compose.pump.WizardStepLayout
import app.aaps.pump.ypsopump.R
import app.aaps.pump.ypsopump.driver.YpsoIdentity
import java.io.InputStream

@Composable
fun YpsoPairWizardScreen(viewModel: YpsoPairWizardViewModel, mode: YpsoWizardMode, onFinish: () -> Unit, onCancel: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    WizardScreen(
        currentStep = state.step.takeIf { state.mode == mode },
        totalSteps = YpsoPairStep.entries.size,
        currentStepIndex = state.step.ordinal,
        canGoBack = true,
        onBack = onCancel,
        cancelDialogTitle = stringResource(R.string.ypsopump_pairing),
        cancelDialogText = stringResource(R.string.ypsopump_pairing_leave_question)
    ) { step, cancel ->
        when (step) {
            YpsoPairStep.SCAN  -> BleScanStep(
                devices = state.devices,
                onSelectDevice = viewModel::selectDevice,
                onStartScan = viewModel::startScan,
                onStopScan = viewModel::stopScan,
                onCancel = cancel,
                deviceNameFilter = YpsoIdentity.DEVICE_NAME,
                subtitle = state.message ?: stringResource(app.aaps.core.ui.R.string.ble_scan_scanning)
            )

            YpsoPairStep.BOND  -> Progress(stringResource(R.string.ypsopump_bonding), cancel)
            YpsoPairStep.CHECK -> Progress(stringResource(R.string.ypsopump_checking_key), cancel)
            YpsoPairStep.KEY   -> KeyStep(state.message, viewModel::submitKey, cancel)
            YpsoPairStep.DONE  -> WizardStepLayout(primaryButton = WizardButton(stringResource(app.aaps.core.ui.R.string.ok), onFinish)) {
                Text(state.message ?: state.done, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun Progress(text: String, onCancel: () -> Unit) {
    WizardStepLayout(secondaryButton = WizardButton(stringResource(app.aaps.core.ui.R.string.cancel), onCancel)) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
        CircularProgressIndicator()
    }
}

@Composable
private fun KeyStep(message: String?, onSubmit: (String) -> Unit, onCancel: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val resolver = LocalContext.current.contentResolver
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val content = runCatching {
            resolver.openInputStream(uri)?.use { input -> String(input.readAtMost(MAX_FILE_BYTES), Charsets.UTF_8) }
        }.getOrNull()
        if (content != null) onSubmit(content)
    }
    WizardStepLayout(
        primaryButton = WizardButton(
            stringResource(R.string.ypsopump_key_check),
            {
                val typed = text
                text = ""
                onSubmit(typed)
            },
            enabled = text.isNotBlank()
        ),
        secondaryButton = WizardButton(stringResource(app.aaps.core.ui.R.string.cancel), onCancel)
    ) {
        Text(stringResource(R.string.ypsopump_key_title), style = MaterialTheme.typography.bodyLarge)
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.trim() },
            label = { Text(stringResource(R.string.ypsopump_key_label)) },
            isError = message != null,
            supportingText = message?.let { { Text(it) } },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedButton(onClick = { openFile.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) {
            Text(stringResource(R.string.ypsopump_key_open_file))
        }
    }
}

internal fun InputStream.readAtMost(limit: Int): ByteArray {
    val bytes = ByteArray(limit)
    var filled = 0
    while (filled < limit) {
        val read = read(bytes, filled, limit - filled)
        if (read < 0) break
        filled += read
    }
    return bytes.copyOf(filled)
}

private const val MAX_FILE_BYTES = 64 * 1024
