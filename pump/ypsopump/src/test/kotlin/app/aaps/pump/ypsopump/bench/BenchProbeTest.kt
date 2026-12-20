package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.YpsoAccessPassword
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ACCESS_PASSWORD
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ALARM_COUNT
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ALARM_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ALARM_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BASE_SERVICE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.CONTROL_SERVICE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_COUNT
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EXTENDED_READ
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.HISTORY_SERVICE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTINGS_SERVICE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTING_ID
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTING_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SUPERVISOR_SOFTWARE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_DATE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_HISTORY_COUNT
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_HISTORY_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_HISTORY_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_TIME
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattStep
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

class BenchProbeTest {

    private val keyHex = "c0ffee00".repeat(8)
    private val key = ByteArray(32) { keyHex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private val address = "EC:2A:F0:12:34:56"
    private val base = mapOf("key" to keyHex, "address" to address)
    private val bench = base + ("bench" to BENCH_STATEMENT)
    private val rateArgs = mapOf("program" to "B", "hour" to "5", "rate" to "55")
    private val clockArgs = mapOf("clockChecksum" to "yes", "offsetMinutes" to "30")
    private val rateRun = bench + rateArgs + ("step" to "basal-rate") + ("startCounter" to "4001")

    private class Phone(private val scope: TestScope, private val start: LocalDateTime) : BenchPhone {

        var bluetooth = true
        override val androidVersion = "16"
        override fun elapsedMillis(): Long = scope.testScheduler.currentTime
        override fun now(): LocalDateTime = start.plusNanos(elapsedMillis() * 1_000_000)
        override fun bluetoothOn(): Boolean = bluetooth
    }

    private class Run(val pump: ScriptedPump, val report: BenchReport?, val log: List<String>, val events: List<String>) {

        val text: String get() = report?.render() ?: log.joinToString("\n")
        val sent: List<ScriptedPump.Write> get() = pump.writes
    }

    private fun TestScope.probe(
        args: Map<String, String>,
        clock: LocalDateTime = LocalDateTime.of(2026, 12, 14, 12, 0),
        cancelAtMillis: Long? = null,
        onLog: ScriptedPump.(String) -> Unit = {},
        setUp: ScriptedPump.(Phone) -> Unit = {}
    ): Run {
        val pump = ScriptedPump(key, address, backgroundScope) { testScheduler.currentTime }
        val phone = Phone(this, clock)
        val events = mutableListOf<String>()
        pump.mirror = { events += it }
        pump.setUp(phone)
        val log = mutableListOf<String>()
        var report: BenchReport? = null
        val job = launch {
            report = BenchProbe(pump, phone, { log += it; events += "LOG $it"; pump.onLog(it) }, { events += "SYNC" }).run(args)
        }
        if (cancelAtMillis != null) {
            testScheduler.advanceTimeBy(cancelAtMillis)
            job.cancel()
        }
        testScheduler.advanceUntilIdle()
        check(job.isCompleted) { "the probe did not finish" }
        return Run(pump, report, log, events)
    }

    private fun r(characteristic: YpsoCharacteristic, frames: Int = 4) = listOf("R $characteristic") + List(frames - 1) { "R $EXTENDED_READ" }
    private fun w(characteristic: YpsoCharacteristic, frames: Int = 4) = List(frames) { "W $characteristic" }
    private val open = listOf("connect", "W $ACCESS_PASSWORD", "N ${YpsoCharacteristic.BOLUS_NOTIFICATION}", "R ${YpsoCharacteristic.MASTER_SOFTWARE_VERSION}")
    private val close = listOf("close")
    private val status = r(SYSTEM_STATUS)
    private fun select(already: Boolean = false) = r(SETTING_ID) + if (already) emptyList() else w(SETTING_ID) + r(SETTING_ID)
    private val witness = r(EVENT_COUNT) + r(EVENT_INDEX) + r(EVENT_INDEX) + w(EVENT_INDEX) + r(EVENT_INDEX)
    private fun newest(rows: Int = 3) = w(EVENT_INDEX) + r(EVENT_INDEX) + List(rows) { r(EVENT_VALUE) }.flatten()

    // Interlocks

    @Test
    fun `no step named sends nothing and lists the steps`() = runTest {
        val run = probe(base)
        assertThat(run.pump.ops).isEmpty()
        assertThat(run.text).contains("nothing was sent")
        BenchSteps.all.forEach { assertThat(run.text).contains("  ${it.name}: ") }
    }

    @Test
    fun `an unknown step sends nothing`() = runTest {
        val run = probe(bench + ("step" to "basal-profile"))
        assertThat(run.pump.ops).isEmpty()
        assertThat(run.text).contains("no step is called \"basal-profile\"")
    }

    @Test
    fun `a writing step without the bench statement sends nothing`() = runTest {
        for (step in BenchSteps.all.filter { it.writes }) {
            val run = probe(base + rateArgs + ("step" to step.name) + ("bench" to "yes"))
            assertThat(run.pump.ops).isEmpty()
            assertThat(run.text).contains("REFUSED: step ${step.name} writes to the pump")
        }
    }

    @Test
    fun `every step that writes says so in its definition`() {
        assertThat(BenchSteps.all.filter { it.writes }.map { it.name }).containsExactly(
            "basal-rate", "program-switch", "clock-date", "clock-time", "counter-floor", "counter-jump", "counter-reuse",
            "reboot-before", "reboot-after", "setting-selector-advance", "tag-flip", "history-scan", "ring-rows", "bolus-watch", "bolus", "bolus-over-limit", "square-bolus", "temp-basal"
        )
    }

    @Test
    fun `a read-only step cannot write past the guard`() = runTest {
        val pump = ScriptedPump(key, address, backgroundScope)
        val guarded = GuardedTransport(pump, BenchReport(), Phone(this, LocalDateTime.of(2026, 12, 14, 12, 0)), writable = emptySet())
        pump.connect(address)
        pump.ops.clear()
        for (characteristic in YpsoCharacteristic.entries - ACCESS_PASSWORD) {
            val refused = runCatching { guarded.write(characteristic, byteArrayOf(0x11, 0)) }.exceptionOrNull()
            assertThat(refused).isInstanceOf(ProbeRefusal::class.java)
        }
        assertThat(pump.ops).isEmpty()
    }

    @Test
    fun `no characteristic outside the ten the probe needs can be written or notified even with the bench statement`() = runTest {
        val pump = ScriptedPump(key, address, backgroundScope)
        val guarded = GuardedTransport(pump, BenchReport(), Phone(this, LocalDateTime.of(2026, 12, 14, 12, 0)), writable = GuardedTransport.WRITABLE)
        pump.connect(address)
        pump.ops.clear()
        val writable = setOf(
            ACCESS_PASSWORD, SETTING_ID, SETTING_VALUE, SYSTEM_DATE, SYSTEM_TIME, EVENT_INDEX, ALARM_INDEX, SYSTEM_HISTORY_INDEX,
            YpsoCharacteristic.BOLUS_START_STOP, YpsoCharacteristic.TEMP_BASAL_START_STOP
        )
        for (characteristic in YpsoCharacteristic.entries - writable) {
            assertThat(runCatching { guarded.write(characteristic, byteArrayOf(0x11, 0)) }.exceptionOrNull()).isInstanceOf(ProbeRefusal::class.java)
        }
        for (characteristic in YpsoCharacteristic.entries - YpsoCharacteristic.BOLUS_NOTIFICATION) {
            assertThat(runCatching { guarded.enableNotifications(characteristic) }.exceptionOrNull()).isInstanceOf(ProbeRefusal::class.java)
        }
        assertThat(pump.ops).isEmpty()
    }

    @Test
    fun `a step that needs a start counter sends nothing without one`() = runTest {
        val run = probe(bench + rateArgs + ("step" to "basal-rate"))
        assertThat(run.pump.ops).isEmpty()
        assertThat(run.text).contains("needs -e startCounter")
    }

    @Test
    fun `a missing or invalid step argument sends nothing`() = runTest {
        val run = probe(bench + ("step" to "basal-rate") + ("startCounter" to "4001") + ("program" to "B") + ("hour" to "24") + ("rate" to "55"))
        assertThat(run.pump.ops).isEmpty()
        assertThat(run.text).contains("-e hour 24 is outside 0..23")
    }

    @Test
    fun `a malformed key or address sends nothing`() = runTest {
        assertThat(probe(mapOf("step" to "session", "key" to "abc", "address" to address)).pump.ops).isEmpty()
        assertThat(probe(mapOf("step" to "session", "key" to keyHex, "address" to "EC2AF0123456")).pump.ops).isEmpty()
    }

    @Test
    fun `the rate step refuses the active program`() = runTest {
        val run = probe(rateRun + ("program" to "A"))
        assertThat(run.pump.ops).isEqualTo(open + status + select() + r(SETTING_VALUE) + close)
        assertThat(run.sent.map { it.characteristic }).containsExactly(SETTING_ID)
        assertThat(run.text).contains("REFUSED: program A is active")
    }

    @Test
    fun `the rate and program steps write and restore on a pump that reports a reservoir level`() = runTest {
        val rate = probe(rateRun) { reservoir = 12_000 }
        assertThat(rate.sent.filter { it.characteristic == SETTING_VALUE }.map { it.plaintext.toList() }).containsExactly(glb(55).toList(), glb(83).toList()).inOrder()
        assertThat(rate.pump.settings[43]).isEqualTo(83)
        assertThat(rate.report!!.restoreFailed).isFalse()
        val switch = probe(switchRun) { reservoir = 12_000 }
        assertThat(switch.sent.filter { it.characteristic == SETTING_VALUE }.map { it.plaintext.toList() }).containsExactly(glb(10).toList(), glb(3).toList()).inOrder()
        assertThat(switch.pump.settings[1]).isEqualTo(3)
        assertThat(switch.text).contains("LOOK AT THE PUMP'S SCREEN NOW")
        assertThat(switch.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `a failed restore is the report's first line`() = runTest {
        val run = probe(rateRun) { reject = { if (it.characteristic == SETTING_VALUE && it.plaintext.contentEquals(glb(83))) 8 else null } }
        assertThat(run.text.lines().first()).isEqualTo("RESTORE FAILED: program B hour 05 (setting 43) most probably holds 55 cU/h (read back); it held 83 cU/h before. Set program B hour 05 back to 0.83 U/h on the pump's menu.")
        assertThat(run.pump.settings[43]).isEqualTo(55)
    }

    @Test
    fun `the key, the address, the password and the serial appear nowhere in the report or the log`() = runTest {
        val password = (YpsoAccessPassword.forAddress(address) as YpsoEncoding.Ok).value.hex()
        val forbidden = listOf(keyHex, password, address.replace(":", ""), address.replace(":", "-"), "10123456", "123456") + address.split(":").windowed(3).map { it.joinToString(":") }
        for (step in BenchSteps.all.map { it.name } + listOf("")) {
            val run = probe(bench + rateArgs + clockArgs + ("startCounter" to "4001") + ("rebootBefore" to "20") + ("lastCounterBefore" to "4000") + ("lastReadCounter" to "9") + ("step" to step))
            val everything = (run.text + "\n" + run.log.joinToString("\n")).lowercase()
            assertThat(everything).doesNotContain(address.lowercase())
            forbidden.forEach { assertThat(everything).doesNotContain(it.lowercase()) }
        }
    }

    @Test
    fun `every run ends with the counters, and a writing run with its last write counter`() = runTest {
        val run = probe(rateRun)
        assertThat(run.text.lines()).contains("LAST WRITE COUNTER USED: 4007; next run: -e startCounter 4008")
        assertThat(run.text.lines().last()).isEqualTo("  [ ] program B at 05:00: 0.83 U/h")
        assertThat(run.text).contains("counters seen: reboot 21, read counter first 1001")
        assertThat(probe(base + ("step" to "session")).text.lines().last()).isEqualTo("no write counter used this run")
    }

    // Steps

    @Test
    fun `session reads versions and one encrypted status`() = runTest {
        val run = probe(base + ("step" to "session"))
        assertThat(run.pump.ops).isEqualTo(
            open + listOf(SUPERVISOR_SOFTWARE_VERSION, CONTROL_SERVICE_VERSION, BASE_SERVICE_VERSION, SETTINGS_SERVICE_VERSION, HISTORY_SERVICE_VERSION).map { "R $it" } + status + close
        )
        assertThat(run.text).contains("firmware (master): V05.00.52")
        assertThat(run.text).contains("OBSERVATION: an encrypted status read opened under the key and decoded")
        assertThat(run.sent).isEmpty()
    }

    @Test
    fun `session reports a key the pump does not use`() = runTest {
        val run = probe(base + ("step" to "session") + ("key" to "00".repeat(32)))
        assertThat(run.text).contains("do not open: envelope does not authenticate under this key")
    }

    @Test
    fun `a link that does not open ends the run after the connect`() = runTest {
        val run = probe(base + ("step" to "session")) { connectResult = GattConnect.NotBonded }
        assertThat(run.pump.ops).isEqualTo(listOf("connect") + close)
        assertThat(run.text).contains("connect: NotBonded")
    }

    @Test
    fun `close-without-disconnect closes and times the pump's next advertisement`() = runTest {
        val run = probe(base + ("step" to "close-without-disconnect")) { advertiseAfterMillis = 3_500 }
        assertThat(run.pump.ops).isEqualTo(open + status + listOf("close", "scan start", "scan stop") + close)
        assertThat(run.text).contains("OBSERVATION: the pump advertised 3500 ms after the close")
    }

    @Test
    fun `idle-link waits for the drop and times the advertisement`() = runTest {
        val run = probe(base + ("step" to "idle-link")) {
            advertiseAfterMillis = 4_000
            launchDrop(this, 125_000)
        }
        assertThat(run.pump.ops).isEqualTo(open + status + listOf("scan start", "scan stop") + close)
        assertThat(run.text).contains("OBSERVATION: the link ended after 125000 ms idle: Dropped(status=8)")
        assertThat(run.text).contains("OBSERVATION: the pump advertised 4000 ms after the link ended")
    }

    @Test
    fun `idle-link reports a link still ready at its limit`() = runTest {
        val run = probe(base + ("step" to "idle-link") + ("idleSeconds" to "60"))
        assertThat(run.pump.ops).isEqualTo(open + status + close)
        assertThat(run.text).contains("OBSERVATION: the link was still ready after 60 s idle")
    }

    @Test
    fun `drop-watch records Bluetooth off, the bond state while off and the drop`() = runTest {
        val run = probe(base + ("step" to "drop-watch")) { phone ->
            val pump = this
            backgroundScope.launch {
                delay(7_000)
                phone.bluetooth = false
                pump.bluetoothOn = false
                delay(1_200)
                pump.drop(19)
            }
        }
        assertThat(run.pump.ops).isEqualTo(open + status + listOf("bond state") + close)
        assertThat(run.text).contains("OBSERVATION: Bluetooth off at +7000 ms; link then Ready(number=1); bond state while off: NONE")
        assertThat(run.text).contains("OBSERVATION: the link left ready at +8500 ms: Dropped(status=19)")
    }

    @Test
    fun `drop-watch reports no disconnect after Bluetooth off`() = runTest {
        val run = probe(base + ("step" to "drop-watch")) { phone ->
            backgroundScope.launch {
                delay(3_000)
                phone.bluetooth = false
            }
        }
        assertThat(run.text).contains("OBSERVATION: no disconnect reached the transport within 10 s of Bluetooth off; the link still reads Ready(number=1)")
    }

    @Test
    fun `basal-rate writes the inactive program, reads back, restores and reads again`() = runTest {
        val run = probe(rateRun)
        assertThat(run.pump.ops).isEqualTo(
            open + status +
                select() + r(SETTING_VALUE) +
                select() + r(SETTING_VALUE) +
                select() + r(SETTING_VALUE) +
                select() + w(SETTING_VALUE) +
                select(already = true) + r(SETTING_VALUE) +
                select(already = true) + r(SETTING_VALUE) +
                select(already = true) + w(SETTING_VALUE) +
                select(already = true) + r(SETTING_VALUE) +
                select() + r(SETTING_VALUE) +
                close
        )
        assertThat(run.sent.map { it.characteristic to it.counter }).containsExactly(
            SETTING_ID to 4001L, SETTING_ID to 4002L, SETTING_ID to 4003L, SETTING_ID to 4004L, SETTING_VALUE to 4005L, SETTING_VALUE to 4006L, SETTING_ID to 4007L
        ).inOrder()
        assertThat(run.sent[4].plaintext).isEqualTo(glb(55))
        assertThat(run.sent[5].plaintext).isEqualTo(glb(83))
        assertThat(run.pump.settings[43]).isEqualTo(83)
        assertThat(run.text).contains("ORIGINAL: program B hour 05 (setting 43) holds 83 cU/h")
        assertThat(run.text).contains("OBSERVATION: read-back of program B hour 05 (setting 43): 55 cU/h (wrote 55, held 83)")
        assertThat(run.text).contains("RESTORED: program B hour 05 (setting 43) holds 83 cU/h")
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `basal-rate reselects when the selector moved after a value read`() = runTest {
        val run = probe(rateRun) { settingAdvancesOnValueRead = true }
        assertThat(run.sent.filter { it.characteristic == SETTING_VALUE }.map { it.applied }).containsExactly(true, true)
        assertThat(run.pump.settings[43]).isEqualTo(83)
        assertThat(run.pump.settings[44]).isEqualTo(84)
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `basal-rate does not restore a rate the pump refused`() = runTest {
        val run = probe(rateRun) { reject = { if (it.characteristic == SETTING_VALUE) 8 else null } }
        assertThat(run.sent.filter { it.characteristic == SETTING_VALUE }).hasSize(1)
        assertThat(run.text).contains("OBSERVATION: rate write of 55 cU/h to program B hour 05 (setting 43): frame 4 status 8: unknown outcome (fact X19)")
        assertThat(run.text).contains("RESTORED: program B hour 05 (setting 43) holds 83 cU/h")
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `program-switch switches, waits for the operator, switches back and reads the newest events`() = runTest {
        val run = probe(bench + ("step" to "program-switch") + ("startCounter" to "4001") + ("screenSeconds" to "20"))
        assertThat(run.pump.ops).isEqualTo(
            open + status +
                select() + r(SETTING_VALUE) +
                select(already = true) + w(SETTING_VALUE) +
                select(already = true) + r(SETTING_VALUE) +
                status + status + status +
                select(already = true) + w(SETTING_VALUE) +
                select(already = true) + r(SETTING_VALUE) +
                newest() + close
        )
        assertThat(run.sent.filter { it.characteristic == SETTING_VALUE }.map { it.plaintext.toList() }).containsExactly(glb(10).toList(), glb(3).toList()).inOrder()
        assertThat(run.pump.settings[1]).isEqualTo(3)
        assertThat(run.text).contains("LOOK AT THE PUMP'S SCREEN NOW: which program does it show as active?")
        assertThat(run.text).contains("waiting 20 s, reading status every 5 s")
    }

    @Test
    fun `clock-date writes tomorrow, reads back, writes the phone's date and reads again`() = runTest {
        val run = probe(bench + ("step" to "clock-date") + ("startCounter" to "4001") + ("clockChecksum" to "yes"))
        assertThat(run.pump.ops).isEqualTo(
            open + status + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) + w(SYSTEM_DATE) + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) +
                w(SYSTEM_DATE) + w(SYSTEM_TIME, 3) + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) + newest() + close
        )
        assertThat(run.sent.take(2).map { it.plaintext.toList() }).containsExactly(
            ProbeEncoders.date(LocalDate.of(2026, 12, 15), true).toList(), ProbeEncoders.date(LocalDate.of(2026, 12, 14), true).toList()
        ).inOrder()
        assertThat(run.text).contains("OBSERVATION: after writing date 2026-12-15 the pump reads 2026-12-15 12:00 (it read 2026-12-14T12:00)")
        assertThat(run.pump.date).isEqualTo(LocalDate.of(2026, 12, 14))
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `clock-date without a checksum sends three-frame writes and still ends with the phone's date and time`() = runTest {
        val run = probe(bench + ("step" to "clock-date") + ("startCounter" to "4001") + ("clockChecksum" to "no"))
        assertThat(run.pump.ops).isEqualTo(
            open + status + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) + w(SYSTEM_DATE, 3) + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) +
                w(SYSTEM_DATE, 3) + w(SYSTEM_TIME, 3) + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) + newest() + close
        )
        assertThat(run.text).contains("RESTORED: the pump clock")
    }

    @Test
    fun `clock-date reconnects when the link drops after the write, and says so first when it cannot`() = runTest {
        val reconnected = probe(bench + ("step" to "clock-date") + ("startCounter" to "4001") + ("clockChecksum" to "yes")) { dropAfterWriteTo = SYSTEM_DATE }
        assertThat(reconnected.pump.date).isEqualTo(LocalDate.of(2026, 12, 14))
        assertThat(reconnected.text).contains("reopen attempt 1 of 6")
        assertThat(reconnected.report!!.restoreFailed).isFalse()

        val lost = probe(bench + ("step" to "clock-date") + ("startCounter" to "4001") + ("clockChecksum" to "yes")) {
            dropAfterWriteTo = SYSTEM_DATE
            connectResultAfterFirst(this)
        }
        assertThat(lost.text.lines().first()).isEqualTo(
            "RESTORE FAILED: the pump clock most probably holds date 2026-12-15 (the change write was accepted at the transport); it held 2026-12-14T12:00 (phone 2026-12-14T12:00) before. Set the pump's date and time to the phone's on its menu."
        )
    }

    @Test
    fun `the clock steps write nothing when the pump's clock does not read`() = runTest {
        val date = probe(bench + ("step" to "clock-date") + ("startCounter" to "4001") + ("clockChecksum" to "yes")) { unreadable += SYSTEM_DATE }
        assertThat(date.sent).isEmpty()
        assertThat(date.text).contains("REFUSED: the pump's date did not read, so nothing was written")
        val time = probe(bench + ("step" to "clock-time") + ("startCounter" to "4001") + ("clockChecksum" to "yes") + ("offsetMinutes" to "30")) { unreadable += SYSTEM_TIME }
        assertThat(time.sent).isEmpty()
        assertThat(time.text).contains("REFUSED: the pump's time did not read, so nothing was written")
    }

    @Test
    fun `clock-date refuses near midnight`() = runTest {
        val run = probe(bench + ("step" to "clock-date") + ("startCounter" to "4001") + ("clockChecksum" to "yes"), clock = LocalDateTime.of(2026, 12, 14, 23, 50))
        assertThat(run.sent).isEmpty()
        assertThat(run.text).contains("within 15 minutes of midnight")
    }

    @Test
    fun `clock-time writes the offset time, reads back, writes the phone's time and reads again`() = runTest {
        val run = probe(bench + ("step" to "clock-time") + ("startCounter" to "4001") + ("clockChecksum" to "yes") + ("offsetMinutes" to "-30"))
        assertThat(run.pump.ops).isEqualTo(
            open + status + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) + w(SYSTEM_TIME, 3) + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) +
                w(SYSTEM_DATE) + w(SYSTEM_TIME, 3) + r(SYSTEM_DATE, 3) + r(SYSTEM_TIME, 3) + newest() + close
        )
        assertThat(run.sent.first().plaintext).isEqualTo(ProbeEncoders.time(LocalTime.of(11, 30), true))
        assertThat(run.text).contains("OBSERVATION: after writing time 11:30 the pump reads 2026-12-14 11:30 (it read 2026-12-14T12:00)")
        assertThat(run.pump.time).isEqualTo(LocalTime.of(12, 0))
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `clock-time reports a restore the pump refused first`() = runTest {
        val run = probe(bench + ("step" to "clock-time") + ("startCounter" to "4001") + ("clockChecksum" to "yes") + ("offsetMinutes" to "45")) {
            reject = { if (it.characteristic == SYSTEM_TIME && it.counter == 4003L) 130 else null }
        }
        assertThat(run.text.lines().first()).isEqualTo(
            "RESTORE FAILED: the pump clock most probably holds 2026-12-14T12:45 (read back while the phone read 2026-12-14T12:00); it held 2026-12-14T12:00 (phone 2026-12-14T12:00) before. Set the pump's date and time to the phone's on its menu."
        )
    }

    @Test
    fun `counter-floor raises the counter until a witnessed selector write is applied`() = runTest {
        val run = probe(bench + ("step" to "counter-floor") + ("floorJump" to "3000") + ("attempts" to "2")) { writeFloor = 4000 }
        assertThat(run.pump.ops).isEqualTo(open + status + witness + witness + close)
        assertThat(run.sent.map { it.counter to it.status }).containsExactly(1L to 139, 3001L to 139).inOrder()
        assertThat(run.text).contains("OBSERVATION: floor attempt 1: final frame status 139 (COUNTER_BELOW_FLOOR); not applied: the selector stayed at 5")
        assertThat(run.text).contains("OBSERVATION: no attempt was accepted; the floor is at or above 3001")
        assertThat(run.text).contains("this step is designed to provoke final-frame status 139")
        assertThat(run.text.lines()).contains("LAST WRITE COUNTER USED: 3001; no write counter is known to be accepted: the floor is at or above 3001; next run: counter-floor -e startCounter 6001")
    }

    @Test
    fun `counter-floor stops at the first accepted counter`() = runTest {
        val run = probe(bench + ("step" to "counter-floor") + ("startCounter" to "10") + ("floorJump" to "4096")) { writeFloor = 4000 }
        assertThat(run.sent.map { it.counter to it.status }).containsExactly(10L to 139, 4106L to 0).inOrder()
        assertThat(run.text).contains("OBSERVATION: write counter 4106 was accepted; the floor is 4106")
    }

    @Test
    fun `counter-floor tells auto-advance from acceptance`() = runTest {
        val run = probe(bench + ("step" to "counter-floor") + ("attempts" to "1")) { reject = { eventIndex++; 139 } }
        assertThat(run.text).contains("not applied: the selector moved one step (5 -> 6), as a value read's auto-advance would (fact H6)")
    }

    @Test
    fun `a witnessed write is not sent when an index read moves the index`() = runTest {
        val moving = probe(bench + ("step" to "counter-jump") + ("startCounter" to "4001")) { movingIndex(this) }
        assertThat(moving.sent).isEmpty()
        assertThat(moving.text).contains("the event index moved between two index reads")
    }

    @Test
    fun `counter-jump writes a baseline and a jump, each witnessed`() = runTest {
        val run = probe(bench + ("step" to "counter-jump") + ("startCounter" to "4001")) { maxJump = 500 }
        assertThat(run.pump.ops).isEqualTo(open + status + witness + witness + close)
        assertThat(run.sent.map { it.counter to it.status }).containsExactly(4001L to 0, 5001L to 139).inOrder()
        assertThat(run.text).contains("OBSERVATION: a jump of 1000 from accepted 4001: not applied: the selector stayed at")
    }

    @Test
    fun `counter-reuse reuses the accepted counter towards a far target`() = runTest {
        val run = probe(bench + ("step" to "counter-reuse") + ("startCounter" to "4001")) { reuseApplies = true }
        assertThat(run.pump.ops).isEqualTo(open + status + witness + witness + close)
        assertThat(run.sent.map { it.counter to it.status }).containsExactly(4001L to 0, 4001L to 139).inOrder()
        assertThat(run.text).contains("the next write reuses counter 4001 and is designed to return status 139")
        assertThat(run.text).contains("OBSERVATION: reused counter 4001: final frame status 139 (COUNTER_BELOW_FLOOR); applied: the selector moved")
        assertThat(run.text.lines()).contains("LAST WRITE COUNTER USED: 4001; next run: -e startCounter 4002")
    }

    @Test
    fun `reboot-before prints the reboot counter and the accepted write counter`() = runTest {
        val run = probe(bench + ("step" to "reboot-before") + ("startCounter" to "4001"))
        assertThat(run.pump.ops).isEqualTo(open + status + witness + close)
        assertThat(run.text).contains("NEXT: reboot the pump by storage mode (fact R1), then run reboot-after with -e rebootBefore 21 -e lastCounterBefore 4001")
    }

    @Test
    fun `reboot-after refuses a pump that has not rebooted`() = runTest {
        val run = probe(bench + ("step" to "reboot-after") + ("rebootBefore" to "21") + ("lastCounterBefore" to "4001"))
        assertThat(run.pump.ops).isEqualTo(open + status + close)
        assertThat(run.sent).isEmpty()
        assertThat(run.text).contains("REFUSED: the reboot counter still reads 21")
    }

    @Test
    fun `reboot-after tries counter 1, then the counter after the old floor`() = runTest {
        val run = probe(bench + ("step" to "reboot-after") + ("rebootBefore" to "21") + ("lastCounterBefore" to "4001")) {
            reboot = 22
            writeFloor = 4001
        }
        assertThat(run.pump.ops).isEqualTo(open + status + witness + witness + close)
        assertThat(run.sent.map { it.counter to it.status }).containsExactly(1L to 139, 4002L to 0).inOrder()
        assertThat(run.text).contains("reboot counter 21 -> 22")
    }

    @Test
    fun `key-change compares the first read counter with the old key's last`() = runTest {
        val run = probe(base + ("step" to "key-change") + ("lastReadCounter" to "1500"))
        assertThat(run.pump.ops).isEqualTo(open + status + close)
        assertThat(run.text).contains("OBSERVATION: read counter 1001 under this key, reboot 21; the old key's last was 1500: lower")
    }

    @Test
    fun `setting-selector-advance reads the selector around one value read`() = runTest {
        val stays = probe(bench + ("step" to "setting-selector-advance") + ("startCounter" to "4001"))
        assertThat(stays.pump.ops).isEqualTo(open + status + select(already = true) + r(SETTING_ID) + r(SETTING_VALUE) + r(SETTING_ID) + close)
        assertThat(stays.text).contains("it stayed")
        val moves = probe(bench + ("step" to "setting-selector-advance") + ("startCounter" to "4001")) {
            settingSelector = 1
            settingAdvancesOnValueRead = true
        }
        assertThat(moves.pump.ops).isEqualTo(open + status + select() + r(SETTING_ID) + r(SETTING_VALUE) + r(SETTING_ID) + close)
        assertThat(moves.text).contains("it advanced by one")
    }

    @Test
    fun `history-counts reads the three rings' counts and indexes`() = runTest {
        val run = probe(base + ("step" to "history-counts"))
        assertThat(run.pump.ops).isEqualTo(
            open + status + listOf(EVENT_COUNT, EVENT_INDEX, ALARM_COUNT, ALARM_INDEX, SYSTEM_HISTORY_COUNT, SYSTEM_HISTORY_INDEX).flatMap { r(it) } + close
        )
        assertThat(run.text).contains("alarm count = 200")
        assertThat(run.text).contains("system count = 600")
    }

    @Test
    fun `ring-rows reads the newest rows of both rings through their value characteristics`() = runTest {
        val run = probe(bench + ("step" to "ring-rows") + ("startCounter" to "4001"))
        assertThat(run.pump.ops).isEqualTo(
            open + status +
                listOf(r(ALARM_COUNT), w(ALARM_INDEX), r(ALARM_INDEX)).flatten() + List(5) { r(ALARM_VALUE) }.flatten() +
                listOf(r(SYSTEM_HISTORY_COUNT), w(SYSTEM_HISTORY_INDEX), r(SYSTEM_HISTORY_INDEX)).flatten() + List(5) { r(SYSTEM_HISTORY_VALUE) }.flatten() +
                close
        )
        assertThat(run.text).contains("read 5 of 5 alarm rows; rows per type: type 101: 3, type 104: 2")
        assertThat(run.text).contains("read 5 of 5 system rows; rows per type: type 0: 5")
    }

    @Test
    fun `extended-read-interleave reads a selector frame between status frames 1 and 2`() = runTest {
        val run = probe(base + ("step" to "extended-read-interleave"))
        assertThat(run.pump.ops).isEqualTo(open + status + listOf("R $SYSTEM_STATUS", "R $SETTING_ID") + List(3) { "R $EXTENDED_READ" } + status + close)
        assertThat(run.text).contains("OBSERVATION: status read: frames 0x14 0x24 0x34 0x44 reassemble but do not open")
        assertThat(run.text).contains("OBSERVATION: selector read: frames 0x14 0x24 0x34 0x44 reassemble and open")
    }

    @Test
    fun `tag-flip sends one damaged selector write and checks the session after`() = runTest {
        val run = probe(bench + ("step" to "tag-flip") + ("startCounter" to "4001"))
        assertThat(run.pump.ops).isEqualTo(open + status + witness + status + close)
        assertThat(run.sent.single().status).isEqualTo(138)
        assertThat(run.text).contains("tag byte 0 flipped")
        assertThat(run.text).contains("OBSERVATION: damaged tag: frame 4 status 138: unknown outcome (fact X19); not applied: the selector stayed at 5")
    }


    // Review of pull request 29

    private val switchRun = bench + ("step" to "program-switch") + ("startCounter" to "4001") + ("screenSeconds" to "60")
    private val dateRun = bench + ("step" to "clock-date") + ("startCounter" to "4001") + ("clockChecksum" to "yes")
    private val timeRun = bench + ("step" to "clock-time") + ("startCounter" to "4001") + ("clockChecksum" to "yes") + ("offsetMinutes" to "30")
    private fun ScriptedPump.noReconnect() {
        onConnect = { count -> if (count > 1) GattConnect.NoCallback(GattStep.CONNECTION) else null }
    }

    @Test
    fun `item 1 - a change write is preceded by a synced line saying what the pump held and will hold`() = runTest {
        val run = probe(rateRun)
        val pending = run.events.indexOfFirst { it.startsWith("LOG PUMP CHANGE PENDING: program B hour 05 (setting 43) holds 83 cU/h, about to hold 55 cU/h") }
        assertThat(pending).isAtLeast(0)
        assertThat(run.events[pending]).contains("set program B hour 05 back to 0.83 U/h on the pump's menu")
        assertThat(run.events[pending + 1]).isEqualTo("SYNC")
        assertThat(pending).isLessThan(run.events.indexOf("W $SETTING_VALUE"))
    }

    @Test
    fun `item 1 - basal-rate reconnects and restores after the link drops following the rate write`() = runTest {
        val run = probe(rateRun) { dropAfterWriteTo = SETTING_VALUE }
        assertThat(run.pump.settings[43]).isEqualTo(83)
        assertThat(run.text).contains("RESTORED: program B hour 05 (setting 43) holds 83 cU/h")
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `item 1 - program-switch restores when the run is cancelled during the operator's wait`() = runTest {
        val run = probe(switchRun, cancelAtMillis = 30_000)
        assertThat(run.pump.settings[1]).isEqualTo(3)
        assertThat(run.text).contains("RESTORED: the active program (setting 1) holds A")
    }

    @Test
    fun `item 1 - basal-rate restores when the transport throws after the rate write`() = runTest {
        var thrown = false
        val run = probe(rateRun) {
            val pump = this
            onRead = { if (!thrown && pump.writes.any { it.characteristic == SETTING_VALUE }) { thrown = true; throw IllegalStateException("scripted") } }
        }
        assertThat(run.pump.settings[43]).isEqualTo(83)
        assertThat(run.text).contains("RESTORED: program B hour 05 (setting 43) holds 83 cU/h")
    }

    @Test
    fun `item 1 - a failed restore after an accepted change names the probable value and what to do`() = runTest {
        val run = probe(rateRun) { dropAfterWriteTo = SETTING_VALUE; noReconnect() }
        val first = run.text.lines().first()
        assertThat(first).startsWith("RESTORE FAILED: program B hour 05 (setting 43) most probably holds 55 cU/h")
        assertThat(first).contains("it held 83 cU/h before")
        assertThat(first).contains("Set program B hour 05 back to 0.83 U/h on the pump's menu")
    }

    @Test
    fun `item 2 - program-switch asks for the screen and writes the original back when setting 1 does not follow`() = runTest {
        val run = probe(switchRun) { programWritesIgnored = true }
        assertThat(run.text).contains("LOOK AT THE PUMP'S SCREEN NOW")
        assertThat(run.sent.filter { it.characteristic == SETTING_VALUE }.map { it.plaintext.toList() }).containsExactly(glb(10).toList(), glb(3).toList()).inOrder()
    }

    @Test
    fun `item 2 - program-switch still asks for the screen when the switch is refused`() = runTest {
        val run = probe(switchRun) { reject = { if (it.characteristic == SETTING_VALUE && it.plaintext.contentEquals(glb(10))) 130 else null } }
        assertThat(run.text).contains("LOOK AT THE PUMP'S SCREEN NOW")
    }

    @Test
    fun `item 2 - program-switch keeps the link in use during the wait`() = runTest {
        val run = probe(switchRun) { idleDropMillis = 20_000 }
        assertThat(run.text).doesNotContain("reopen attempt")
        assertThat(run.pump.settings[1]).isEqualTo(3)
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `item 2 - program-switch reconnects and restores after a drop during the wait`() = runTest {
        val run = probe(switchRun) {
            val pump = this
            backgroundScope.launch { delay(10_000); pump.drop(8) }
        }
        assertThat(run.pump.settings[1]).isEqualTo(3)
        assertThat(run.text).contains("RESTORED: the active program (setting 1) holds A")
    }

    @Test
    fun `item 3 - basal-rate writes nothing when the active program changes before the value write`() = runTest {
        var activeReads = 0
        val run = probe(rateRun) {
            val pump = this
            onRead = { if (it == SETTING_VALUE && pump.settingSelector == 1L && ++activeReads == 2) pump.settings[1] = 10 }
        }
        assertThat(run.sent.filter { it.characteristic == SETTING_VALUE }).isEmpty()
        assertThat(run.text.lines().first()).startsWith("ACTIVE PROGRAM CHANGED")
    }

    @Test
    fun `item 3 - an active program change after the rate write is the first line`() = runTest {
        val run = probe(rateRun) {
            val pump = this
            onRead = { if (it == SETTING_VALUE && pump.settingSelector == 1L && pump.writes.any { w -> w.characteristic == SETTING_VALUE }) pump.settings[1] = 10 }
        }
        assertThat(run.text.lines().first()).startsWith("ACTIVE PROGRAM CHANGED")
    }

    @Test
    fun `item 4 - clock-date on a pump an hour ahead says so and ends with the phone's date and time`() = runTest {
        val run = probe(dateRun) { clockTicks = true; setClock(LocalDateTime.of(2026, 12, 14, 13, 0)) }
        assertThat(run.text).contains("PUMP CLOCK DIFFERS FROM THE PHONE")
        assertThat(run.text.indexOf("PUMP CLOCK DIFFERS FROM THE PHONE")).isLessThan(run.text.indexOf("write $SYSTEM_DATE"))
        assertThat(java.time.Duration.between(LocalDateTime.of(2026, 12, 14, 12, 0).plusNanos(testScheduler.currentTime * 1_000_000), run.pump.clock).abs().seconds).isAtMost(5)
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `item 4 - clock-time on a pump an hour ahead ends with the phone's date and time`() = runTest {
        val run = probe(timeRun) { clockTicks = true; setClock(LocalDateTime.of(2026, 12, 14, 13, 0)) }
        assertThat(java.time.Duration.between(LocalDateTime.of(2026, 12, 14, 12, 0).plusNanos(testScheduler.currentTime * 1_000_000), run.pump.clock).abs().seconds).isAtMost(5)
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `item 4 - the clock steps refuse when the pump's clock is near midnight`() = runTest {
        for (args in listOf(dateRun, timeRun)) {
            val run = probe(args) { setClock(LocalDateTime.of(2026, 12, 14, 23, 50)) }
            assertThat(run.sent).isEmpty()
            assertThat(run.text).contains("the pump's clock")
        }
    }

    @Test
    fun `item 5 - every writing step ends with an operator checklist`() = runTest {
        val rate = probe(rateRun).text.lines()
        val checklist = rate.indexOfFirst { it.startsWith("OPERATOR CHECKLIST") }
        assertThat(checklist).isGreaterThan(rate.indexOfFirst { it.startsWith("LAST WRITE COUNTER USED") })
        assertThat(rate.drop(checklist).joinToString("\n")).contains("program A")
        assertThat(rate.drop(checklist).joinToString("\n")).contains("program B at 05:00: 0.83 U/h")
        val date = probe(dateRun).text.lines()
        assertThat(date.drop(date.indexOfFirst { it.startsWith("OPERATOR CHECKLIST") }).joinToString("\n")).contains("date and time")
        val reuse = probe(bench + ("step" to "counter-reuse") + ("startCounter" to "4001")).text.lines()
        assertThat(reuse.drop(reuse.indexOfFirst { it.startsWith("OPERATOR CHECKLIST") }).joinToString("\n")).contains("nothing to confirm")
    }

    @Test
    fun `item 6 - no write is handed to a link that is down, and the footer counts only writes handed over`() = runTest {
        var dropped = false
        val run = probe(rateRun) {
            val pump = this
            noReconnect()
            onRead = { if (it == SETTING_ID && !dropped) { dropped = true; pump.drop(8) } }
        }
        assertThat(run.pump.ops.filter { it.startsWith("W ") && it != "W $ACCESS_PASSWORD" }).isEmpty()
        assertThat(run.text).contains("not sent: link down")
        assertThat(run.text).contains("no write counter used this run")
    }

    @Test
    fun `item 7 - counter-floor without an accepted counter advises the next counter-floor start`() = runTest {
        val run = probe(bench + ("step" to "counter-floor") + ("floorJump" to "3000") + ("attempts" to "2")) { writeFloor = 4000 }
        assertThat(run.text).contains("LAST WRITE COUNTER USED: 3001")
        assertThat(run.text).contains("next run: counter-floor -e startCounter 6001")
        assertThat(run.text).doesNotContain("-e startCounter 3002")
    }

    @Test
    fun `item 9 - the guard refuses bond changes and the generic GATT calls`() = runTest {
        val pump = ScriptedPump(key, address, backgroundScope)
        val guarded = GuardedTransport(pump, BenchReport(), Phone(this, LocalDateTime.of(2026, 12, 14, 12, 0)), writable = GuardedTransport.WRITABLE)
        val calls = listOf<() -> Unit>(
            { guarded.adapter.removeBond(address) }, { guarded.adapter.createBond(address) }, { guarded.adapter.enable() },
            { guarded.gatt.writeCharacteristic(byteArrayOf(1)) }, { guarded.gatt.enableNotifications() }, { guarded.gatt.connect(address) }, { guarded.gatt.discoverServices() }
        )
        calls.forEach { assertThat(runCatching { it() }.exceptionOrNull()).isInstanceOf(ProbeRefusal::class.java) }
        assertThat(pump.ops).isEmpty()
    }


    @Test
    fun `item 9 - the guard allows only the characteristics the step declares`() = runTest {
        val pump = ScriptedPump(key, address, backgroundScope)
        val guarded = GuardedTransport(pump, BenchReport(), Phone(this, LocalDateTime.of(2026, 12, 14, 12, 0)), writable = setOf(EVENT_INDEX))
        pump.connect(address)
        pump.ops.clear()
        assertThat(runCatching { guarded.write(SETTING_VALUE, byteArrayOf(0x11, 0)) }.exceptionOrNull()).isInstanceOf(ProbeRefusal::class.java)
        assertThat(pump.ops).isEmpty()
    }

    @Test
    fun `item 9 - each step declares only what it writes`() {
        assertThat(BenchSteps.all.filter { it.writesTo.isNotEmpty() }.associate { it.name to it.writesTo }).isEqualTo(
            mapOf(
                "basal-rate" to setOf(SETTING_ID, SETTING_VALUE),
                "program-switch" to setOf(SETTING_ID, SETTING_VALUE, EVENT_INDEX),
                "clock-date" to setOf(SYSTEM_DATE, SYSTEM_TIME, EVENT_INDEX),
                "clock-time" to setOf(SYSTEM_DATE, SYSTEM_TIME, EVENT_INDEX),
                "counter-floor" to setOf(EVENT_INDEX),
                "counter-jump" to setOf(EVENT_INDEX),
                "counter-reuse" to setOf(EVENT_INDEX),
                "reboot-before" to setOf(EVENT_INDEX),
                "reboot-after" to setOf(EVENT_INDEX),
                "setting-selector-advance" to setOf(SETTING_ID),
                "tag-flip" to setOf(EVENT_INDEX),
                "history-scan" to setOf(EVENT_INDEX),
                "ring-rows" to setOf(ALARM_INDEX, SYSTEM_HISTORY_INDEX),
                "bolus-watch" to setOf(EVENT_INDEX),
                "bolus" to setOf(YpsoCharacteristic.BOLUS_START_STOP, EVENT_INDEX),
                "bolus-over-limit" to setOf(YpsoCharacteristic.BOLUS_START_STOP, EVENT_INDEX),
                "square-bolus" to setOf(YpsoCharacteristic.BOLUS_START_STOP, EVENT_INDEX),
                "temp-basal" to setOf(YpsoCharacteristic.TEMP_BASAL_START_STOP, EVENT_INDEX)
            )
        )
    }

    @Test
    fun `item 8 - redaction trims the secrets it is given`() {
        val cleaned = Redaction(listOf(" $keyHex ", "\t${address.lowercase()}\n")).clean("key ${keyHex.uppercase()} address $address")
        assertThat(cleaned.lowercase()).doesNotContain(keyHex)
        assertThat(cleaned.lowercase()).doesNotContain(address.lowercase())
    }


    // Second review of pull request 29

    private fun Run.originalWrites() = sent.count { it.characteristic == SETTING_VALUE && it.plaintext.contentEquals(glb(3)) }
    private fun Run.reopens() = log.count { it.startsWith("reopen attempt") }

    @Test
    fun `r1 - program-switch writes the original back after a refused switch that setting 1 reads as the original`() = runTest {
        for (code in listOf(130, 139)) {
            val run = probe(switchRun) { reject = { if (it.characteristic == SETTING_VALUE && it.plaintext.contentEquals(glb(10))) code else null } }
            assertWithMessage("status $code").that(run.originalWrites()).isEqualTo(1)
            assertWithMessage("status $code").that(run.text).contains("RESTORED: the active program (setting 1) holds A")
        }
    }

    @Test
    fun `r1 - program-switch writes the original back whatever the switch write returned`() = runTest {
        val outcomes: Map<String, ScriptedPump.() -> Unit> = mapOf(
            "accepted" to {},
            "named status 130" to { reject = { if (it.characteristic == SETTING_VALUE && it.plaintext.contentEquals(glb(10))) 130 else null } },
            "named status 139" to { reject = { if (it.characteristic == SETTING_VALUE && it.plaintext.contentEquals(glb(10))) 139 else null } },
            "unknown" to { failFrame = Triple(SETTING_VALUE, 2, 133) }
        )
        for ((outcome, setUp) in outcomes) {
            val run = probe(switchRun) { setUp() }
            assertWithMessage(outcome).that(run.originalWrites()).isEqualTo(1)
            assertWithMessage(outcome).that(run.pump.settings[1]).isEqualTo(3)
            assertWithMessage(outcome).that(run.report!!.restoreFailed).isFalse()
        }
        val notSent = probe(switchRun, onLog = { if (it.startsWith("PUMP CHANGE PENDING")) drop(8) })
        assertThat(notSent.text).contains("program switch not sent: link down")
        assertThat(notSent.originalWrites()).isEqualTo(1)
        assertThat(notSent.text).contains("RESTORED: the active program (setting 1) holds A")
    }

    @Test
    fun `r2 - a clock restore whose write is followed by a drop reconnects and verifies by reading without writing again`() = runTest {
        val run = probe(dateRun) {
            val pump = this
            dropAfter = { it.characteristic == SYSTEM_TIME && pump.writes.count { w -> w.characteristic == SYSTEM_TIME } == 1 }
        }
        assertThat(run.sent.count { it.characteristic == SYSTEM_DATE }).isEqualTo(2)
        assertThat(run.sent.count { it.characteristic == SYSTEM_TIME }).isEqualTo(1)
        assertThat(run.reopens()).isAtLeast(1)
        assertThat(run.report!!.restoreFailed).isFalse()
        assertThat(run.text).contains("RESTORED: the pump clock")
    }

    @Test
    fun `r3 - the clock restored line reports what the pump reads and that it was set to the phone clock, and the old offset has its own line`() = runTest {
        val run = probe(dateRun) { clockTicks = true; setClock(LocalDateTime.of(2026, 12, 14, 13, 0)) }
        assertThat(run.text).contains("RESTORED: the pump clock was set to the phone's date and time; it reads 2026-12-14T12:00")
        assertThat(run.text).contains("ORIGINAL OFFSET: before this step the pump clock was 3600 s ahead of the phone; setting it to the phone's clock loses that offset")
        assertThat(run.text).doesNotContain("RESTORED: the pump clock holds")
    }

    @Test
    fun `r4 - a restore says what it does and for how long it may go on`() = runTest {
        val run = probe(rateRun) { dropAfterWriteTo = SETTING_VALUE }
        assertThat(run.text).contains("RESTORING program B hour 05 (setting 43): this may take up to 5 minutes (no reconnect starts after 3); do not interrupt")
        assertThat(run.text).contains("restore of program B hour 05 (setting 43): reconnecting, attempt 1, at most 180 s left")
    }

    @Test
    fun `r5 - program-switch reads first after a reconnect and does not write the original twice`() = runTest {
        val run = probe(switchRun) {
            val pump = this
            dropAfter = { it.characteristic == SETTING_VALUE && it.plaintext.contentEquals(glb(3)) && pump.writes.count { w -> w.plaintext.contentEquals(glb(3)) } == 1 }
        }
        assertThat(run.originalWrites()).isEqualTo(1)
        assertThat(run.reopens()).isAtLeast(1)
        assertThat(run.text).contains("RESTORED: the active program (setting 1) holds A")
    }

    @Test
    fun `r6 - the streamed report is never replaced, the rendered one is a second file`(@TempDir dir: java.io.File) {
        val file = java.io.File(dir, "report.txt")
        val onDisk = ReportFile(file)
        val report = BenchReport(onDisk::line, onDisk::sync)
        report.line("first")
        report.restoreFailed("x")
        onDisk.finish(report.render())
        assertThat(file.readLines()).containsExactly("first", "RESTORE FAILED: x").inOrder()
        assertThat(java.io.File(dir, "report-final.txt").readLines()).containsExactly("RESTORE FAILED: x", "first").inOrder()
    }

    @Test
    fun `r7 - after counter-reuse the footer keeps the counter the baseline proved accepted`() = runTest {
        val run = probe(bench + ("step" to "counter-reuse") + ("startCounter" to "4001"))
        assertThat(run.text.lines()).contains("LAST WRITE COUNTER USED: 4001; next run: -e startCounter 4002")
    }

    @Test
    fun `r7 - a change write that ends in an exception leaves either value as probable`() = runTest {
        val run = probe(rateRun) {
            val pump = this
            noReconnect()
            onWrite = { c, frame -> if (c == SETTING_VALUE && frame == 4 && pump.writes.none { it.characteristic == SETTING_VALUE }) { pump.drop(8); throw IllegalStateException("scripted") } }
        }
        assertThat(run.text.lines().first()).startsWith("RESTORE FAILED: program B hour 05 (setting 43) most probably holds 55 cU/h or 83 cU/h")
    }

    @Test
    fun `m1 - an exception in a restore while the link is up is a failure, not a reconnect`() = runTest {
        var thrown = false
        val run = probe(rateRun) {
            val pump = this
            onRead = { if (!thrown && it == SETTING_VALUE && pump.writes.count { w -> w.characteristic == SETTING_VALUE } == 2) { thrown = true; throw IllegalStateException("scripted") } }
        }
        assertThat(run.reopens()).isEqualTo(0)
        assertThat(run.text.lines().first()).startsWith("RESTORE FAILED")
    }

    @Test
    fun `m2 - a restore survives two drops`() = runTest {
        var drops = 0
        val run = probe(rateRun) {
            dropAfter = { it.characteristic == SETTING_VALUE && ++drops <= 2 }
        }
        assertThat(run.reopens()).isAtLeast(2)
        assertThat(run.pump.settings[43]).isEqualTo(83)
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `m3 - a restore that cannot reconnect stops after one round of reconnects`() = runTest {
        val run = probe(rateRun) { dropAfterWriteTo = SETTING_VALUE; noReconnect() }
        assertThat(run.reopens()).isEqualTo(6)
    }

    @Test
    fun `m4 - an unknown change outcome leaves either value as probable`() = runTest {
        var dropped = false
        val run = probe(rateRun) {
            val pump = this
            noReconnect()
            failFrame = Triple(SETTING_VALUE, 2, 133)
            onRead = { if (!dropped && pump.ops.count { it == "W $SETTING_VALUE" } >= 2) { dropped = true; pump.drop(8) } }
        }
        assertThat(run.text.lines().first()).startsWith("RESTORE FAILED: program B hour 05 (setting 43) most probably holds 55 cU/h or 83 cU/h")
    }

    @Test
    fun `m5 - the operator's wait ends when the link drops`() = runTest {
        val run = probe(bench + ("step" to "program-switch") + ("startCounter" to "4001") + ("screenSeconds" to "300")) {
            val pump = this
            backgroundScope.launch { delay(10_000); pump.drop(8) }
        }
        assertThat(run.text).contains("RESTORED: the active program (setting 1) holds A")
        assertThat(testScheduler.currentTime).isLessThan(120_000)
    }

    @Test
    fun `m6 - a reconnect counts only when status reads on the new link`() = runTest {
        val run = probe(rateRun) {
            dropAfterWriteTo = SETTING_VALUE
            failRead = { c, count -> if (c == SYSTEM_STATUS && count > 1) 131 else null }
        }
        assertThat(run.text.lines().first()).startsWith("RESTORE FAILED")
    }

    @Test
    fun `m7 - a restored line is synced`() = runTest {
        val run = probe(rateRun)
        val restored = run.events.indexOfFirst { it.startsWith("LOG RESTORED:") }
        assertThat(restored).isAtLeast(0)
        assertThat(run.events[restored + 1]).isEqualTo("SYNC")
    }

    @Test
    fun `m11 - the guard refuses a step that declares a characteristic the probe never writes`() = runTest {
        val pump = ScriptedPump(key, address, backgroundScope)
        for (characteristic in YpsoCharacteristic.entries - GuardedTransport.WRITABLE) {
            val refused = runCatching { GuardedTransport(pump, BenchReport(), Phone(this, LocalDateTime.of(2026, 12, 14, 12, 0)), writable = setOf(characteristic)) }.exceptionOrNull()
            assertWithMessage("$characteristic").that(refused).isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `m12 - the guard refuses connection priority requests`() = runTest {
        val pump = ScriptedPump(key, address, backgroundScope)
        val guarded = GuardedTransport(pump, BenchReport(), Phone(this, LocalDateTime.of(2026, 12, 14, 12, 0)), writable = emptySet())
        assertThat(runCatching { guarded.gatt.requestConnectionPriority(1) }.exceptionOrNull()).isInstanceOf(ProbeRefusal::class.java)
    }

    @Test
    fun `m13 - nothing is read on a link that dropped after the change write`() = runTest {
        val run = probe(rateRun) { dropAfterWriteTo = SETTING_VALUE; noReconnect() }
        val ops = run.pump.ops
        val afterChange = ops.subList(ops.lastIndexOf("W $SETTING_VALUE") + 1, ops.size)
        assertThat(afterChange.takeWhile { it != "close" }.filter { it.startsWith("R ") }).isEmpty()
    }


    @Test
    fun `r1 - a switch answered 139 may have taken effect, so a failed restore names both programs`() = runTest {
        val run = probe(switchRun, onLog = { if (it.startsWith("OBSERVATION: switch")) drop(8) }) {
            reject = { if (it.characteristic == SETTING_VALUE && it.plaintext.contentEquals(glb(10))) 139 else null }
            noReconnect()
        }
        assertThat(run.text.lines().first()).startsWith("RESTORE FAILED: the active program (setting 1) most probably holds A or program B")
    }

    // Item 10: what eight mutations left untested

    @Test
    fun `a selector write the pump does not apply stops the value write`() = runTest {
        val select43 = (app.aaps.pump.ypsopump.protocol.YpsoCommands.selectSetting(43) as YpsoEncoding.Ok).value
        val run = probe(rateRun) { reject = { if (it.characteristic == SETTING_ID && it.plaintext.contentEquals(select43)) 139 else null } }
        assertThat(run.sent.filter { it.characteristic == SETTING_VALUE }).isEmpty()
    }

    @Test
    fun `an active program that is neither A nor B stops both program steps`() = runTest {
        for (args in listOf(rateRun, switchRun)) {
            val run = probe(args) { settings[1] = 7 }
            assertThat(run.sent.filter { it.characteristic == SETTING_VALUE }).isEmpty()
            assertThat(run.text).contains("REFUSED")
        }
    }

    @Test
    fun `program-switch writes the original back when its read-back fails`() = runTest {
        var failed = false
        val run = probe(switchRun) {
            val pump = this
            failRead = { c, _ -> if (c == SETTING_VALUE && !failed && pump.writes.any { it.characteristic == SETTING_VALUE }) { failed = true; 131 } else null }
        }
        assertThat(run.sent.filter { it.characteristic == SETTING_VALUE }.map { it.plaintext.toList() }).contains(glb(3).toList())
        assertThat(run.pump.settings[1]).isEqualTo(3)
    }

    @Test
    fun `basal-rate restores when its read-back and the restore's first read fail`() = runTest {
        var failed = 0
        val run = probe(rateRun) {
            val pump = this
            failRead = { c, _ -> if (c == SETTING_VALUE && failed < 2 && pump.writes.any { it.characteristic == SETTING_VALUE }) { failed++; 131 } else null }
        }
        assertThat(run.pump.settings[43]).isEqualTo(83)
        assertThat(run.report!!.restoreFailed).isFalse()
    }

    @Test
    fun `an unread time after the time restore is the first line`() = runTest {
        val run = probe(timeRun) {
            val pump = this
            failRead = { c, _ -> if (c == SYSTEM_TIME && pump.writes.count { it.characteristic == SYSTEM_TIME } >= 2) 131 else null }
        }
        assertThat(run.text.lines().first()).startsWith("RESTORE FAILED")
    }

    @Test
    fun `a refused date restore is the first line`() = runTest {
        val run = probe(dateRun) {
            val pump = this
            reject = { if (it.characteristic == SYSTEM_DATE && pump.writes.any { w -> w.characteristic == SYSTEM_DATE }) 130 else null }
        }
        assertThat(run.text.lines().first()).startsWith("RESTORE FAILED")
    }

    @Test
    fun `clock-time refuses near midnight on the phone`() = runTest {
        val run = probe(timeRun, clock = LocalDateTime.of(2026, 12, 14, 23, 40)) { setClock(LocalDateTime.of(2026, 12, 14, 12, 0)) }
        assertThat(run.sent).isEmpty()
        assertThat(run.text).contains("midnight")
    }

    // Scripted modes that do not mirror the steps' assumptions

    private val writingRuns = mapOf(
        "basal-rate" to rateArgs + ("startCounter" to "4001"),
        "program-switch" to mapOf("startCounter" to "4001", "screenSeconds" to "60"),
        "clock-date" to mapOf("startCounter" to "4001", "clockChecksum" to "yes"),
        "clock-time" to mapOf("startCounter" to "4001", "clockChecksum" to "yes", "offsetMinutes" to "30"),
        "counter-floor" to mapOf("startCounter" to "4001"),
        "counter-jump" to mapOf("startCounter" to "4001"),
        "counter-reuse" to mapOf("startCounter" to "4001"),
        "reboot-before" to mapOf("startCounter" to "4001"),
        "setting-selector-advance" to mapOf("startCounter" to "4001"),
        "tag-flip" to mapOf("startCounter" to "4001")
    )

    private val modes: Map<String, ScriptedPump.() -> Unit> = mapOf(
        "setting 1 does not follow" to { programWritesIgnored = true },
        "a reused counter is applied and answers 139" to { reuseApplies = true },
        "the link drops after 20 s idle" to { idleDropMillis = 20_000 },
        "a ticking clock an hour ahead" to { clockTicks = true; setClock(LocalDateTime.of(2026, 12, 14, 13, 0)) },
        "frame 2 of the first setting value, date or time write fails" to { failFirstChangeFrame = true }
    )

    @Test
    fun `every writing step leaves the pump as it found it in every scripted mode`() = runTest {
        for ((mode, setUp) in modes) for ((step, args) in writingRuns) {
            val run = probe(bench + args + ("step" to step)) { setUp() }
            val where = "$step with $mode"
            assertWithMessage(where).that(run.text).doesNotContain("STOPPED by")
            assertWithMessage(where).that(run.report!!.restoreFailed).isFalse()
            assertWithMessage(where).that(run.pump.settings[1]).isEqualTo(3)
            assertWithMessage(where).that(run.pump.settings[43]).isEqualTo(83)
            val phoneNow = LocalDateTime.of(2026, 12, 14, 12, 0).plusNanos(testScheduler.currentTime * 1_000_000)
            if (step.startsWith("clock")) assertWithMessage(where).that(java.time.Duration.between(phoneNow, run.pump.clock).abs().seconds).isAtMost(5)
        }
    }


    private fun glb(value: Long): ByteArray = ProbeEncoders.settingValue(value)

    private fun TestScope.launchDrop(pump: ScriptedPump, afterMillis: Long) {
        backgroundScope.launch {
            delay(afterMillis)
            pump.drop(8)
        }
    }

    private fun connectResultAfterFirst(pump: ScriptedPump) {
        pump.onConnect = { count -> if (count > 1) GattConnect.NoCallback(GattStep.CONNECTION) else null }
    }

    private fun movingIndex(pump: ScriptedPump) {
        pump.onEventIndexRead = { pump.eventIndex++ }
    }
}
