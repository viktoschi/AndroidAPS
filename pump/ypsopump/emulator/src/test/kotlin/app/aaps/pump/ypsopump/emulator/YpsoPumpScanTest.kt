package app.aaps.pump.ypsopump.emulator

import app.aaps.core.interfaces.pump.ble.ScannedDevice
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class YpsoPumpScanTest {

    @Test
    fun `a collector that subscribes after startScan still receives the pump within a second`() = runTest {
        val phone = Phone(this)
        val scanner = phone.transport.scanner
        scanner.startScan()
        runCurrent()
        val found = mutableListOf<ScannedDevice>()
        backgroundScope.launch { scanner.scannedDevices.collect { found += it } }
        runCurrent()
        assertThat(found).isEmpty()
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(found).isNotEmpty()
        assertThat(found.first().address).isEqualTo(phone.pump.address)
        scanner.stopScan()
    }

    @Test
    fun `the pump is emitted more than once while scanning goes on`() = runTest {
        val phone = Phone(this)
        val scanner = phone.transport.scanner
        val found = mutableListOf<ScannedDevice>()
        backgroundScope.launch { scanner.scannedDevices.collect { found += it } }
        runCurrent()
        scanner.startScan()
        runCurrent()
        advanceTimeBy(2_500)
        runCurrent()
        assertThat(found.size).isGreaterThan(1)
        scanner.stopScan()
    }

    @Test
    fun `nothing is emitted after stopScan`() = runTest {
        val phone = Phone(this)
        val scanner = phone.transport.scanner
        scanner.startScan()
        runCurrent()
        val found = mutableListOf<ScannedDevice>()
        backgroundScope.launch { scanner.scannedDevices.collect { found += it } }
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(found).isNotEmpty()
        scanner.stopScan()
        val before = found.size
        advanceTimeBy(3_000)
        runCurrent()
        assertThat(found).hasSize(before)
    }

    @Test
    fun `nothing is emitted while the pump is out of range`() = runTest {
        val phone = Phone(this)
        val scanner = phone.transport.scanner
        phone.transport.setOutOfRange(true)
        scanner.startScan()
        runCurrent()
        val found = mutableListOf<ScannedDevice>()
        backgroundScope.launch { scanner.scannedDevices.collect { found += it } }
        runCurrent()
        advanceTimeBy(2_500)
        runCurrent()
        assertThat(found).isEmpty()
        phone.transport.setOutOfRange(false)
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(found).isNotEmpty()
        scanner.stopScan()
    }

    @Test
    fun `nothing is emitted while a link is up`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val scanner = phone.transport.scanner
        scanner.startScan()
        runCurrent()
        val found = mutableListOf<ScannedDevice>()
        backgroundScope.launch { scanner.scannedDevices.collect { found += it } }
        runCurrent()
        advanceTimeBy(2_500)
        runCurrent()
        assertThat(found).isEmpty()
        phone.transport.gatt.close()
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(found).isNotEmpty()
        scanner.stopScan()
    }

    @Test
    fun `calling startScan twice does not leave two advertisement loops`() = runTest {
        val phone = Phone(this)
        val scanner = phone.transport.scanner
        val found = mutableListOf<ScannedDevice>()
        backgroundScope.launch { scanner.scannedDevices.collect { found += it } }
        runCurrent()
        scanner.startScan()
        scanner.startScan()
        advanceTimeBy(2_000)
        runCurrent()
        assertThat(found).hasSize(3)
        scanner.stopScan()
    }
}
