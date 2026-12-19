package app.aaps.pump.ypsopump.bench

import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator
import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.YpsoAccessPassword
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.TEMP_BASAL_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.random.Random

/** The bolus steps against the in-tree emulator, which delivers, cancels and writes rows as the pump is known to. */
class BenchBolusTest {

    private val start = LocalDateTime.of(2026, 12, 14, 12, 0)

    private class Phone(private val scope: TestScope, private val start: LocalDateTime) : BenchPhone {

        override val androidVersion = "16"
        override fun elapsedMillis(): Long = scope.testScheduler.currentTime
        override fun now(): LocalDateTime = start.plusNanos(elapsedMillis() * 1_000_000)
        override fun bluetoothOn(): Boolean = true
    }

    /** The emulator's radio, recording every operation and every bolus start or stop body the pump received. */
    private class Bench(val emulator: YpsoEmulatorBleTransport, private val events: MutableList<String>) : YpsoBleTransport by emulator {

        val pump: YpsoPumpEmulator get() = emulator.pump
        val ops = mutableListOf<String>()
        val bolusBodies = mutableListOf<ByteArray>()
        private val frames = mutableListOf<ByteArray>()
        var throwOnRead: (YpsoCharacteristic) -> Boolean = { false }
        var afterBolusWrite: (ByteArray) -> Unit = {}
        var afterTempBasalWrite: () -> Unit = {}

        val starts: List<ByteArray> get() = bolusBodies.filter { body -> CANCELS.none { it.contentEquals(body) } }
        val cancels: List<ByteArray> get() = bolusBodies.filter { body -> CANCELS.any { it.contentEquals(body) } }

        private fun op(text: String) {
            ops += text
            events += text
        }

        override suspend fun connect(address: String): GattConnect {
            op("connect")
            return emulator.connect(address)
        }

        override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
            op("R $characteristic")
            if (throwOnRead(characteristic)) throw IllegalStateException("scripted")
            return emulator.read(characteristic)
        }

        /** The emulator refuses more than 30 U; with this set, a 30.1 U start reaches it as 30.0 U, as from a pump that took the value. */
        var acceptOverLimit = false

        val tempBasalBodies = mutableListOf<ByteArray>()
        private val tempBasalFrames = mutableListOf<ByteArray>()
        val tempBasalStarts: List<ByteArray> get() = tempBasalBodies.filterNot { it.contentEquals(YpsoCommands.stopTempBasal()) }
        val tempBasalStops: List<ByteArray> get() = tempBasalBodies.filter { it.contentEquals(YpsoCommands.stopTempBasal()) }

        override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
            op("W $characteristic")
            if (characteristic == TEMP_BASAL_START_STOP) {
                tempBasalFrames += value.copyOf()
                if (value[0].toInt() shr 4 and 0x0F == value[0].toInt() and 0x0F) {
                    val message = (YpsoFraming.reassemble(tempBasalFrames.toList()) as YpsoDecoding.Ok).value
                    tempBasalFrames.clear()
                    tempBasalBodies += (YpsoEnvelope.open(pump.key, message) as YpsoDecoding.Ok).value.body
                    return emulator.write(characteristic, value).also { afterTempBasalWrite() }
                }
                return emulator.write(characteristic, value)
            }
            if (characteristic != BOLUS_START_STOP) return emulator.write(characteristic, value)
            frames += value.copyOf()
            val last = value[0].toInt() shr 4 and 0x0F == value[0].toInt() and 0x0F
            if (!last && acceptOverLimit) return GattWrite.Success
            if (!last) return emulator.write(characteristic, value)
            val sent = frames.toList()
            frames.clear()
            val opened = (YpsoEnvelope.open(pump.key, (YpsoFraming.reassemble(sent) as YpsoDecoding.Ok).value) as YpsoDecoding.Ok).value
            bolusBodies += opened.body
            val forwarded = when {
                !acceptOverLimit                                                         -> listOf(value)
                !opened.body.contentEquals(ProbeEncoders.standardBolus(OVER_LIMIT))       -> sent
                else                                                                     -> {
                    val body = (YpsoCommands.standardBolus(3000) as YpsoEncoding.Ok).value
                    (YpsoFraming.split((YpsoEnvelope.seal(pump.key, body, opened.tail) as YpsoEncoding.Ok).value) as YpsoEncoding.Ok).value
                }
            }
            var answer: GattWrite = GattWrite.Success
            for (frame in forwarded) answer = emulator.write(characteristic, frame)
            afterBolusWrite(opened.body)
            return answer
        }

        override suspend fun enableNotifications(characteristic: YpsoCharacteristic): GattWrite {
            op("N $characteristic")
            return emulator.enableNotifications(characteristic)
        }
    }

    private class Run(val bench: Bench, val report: BenchReport, val events: List<String>) {

        val text: String get() = report.render()
        val pump: YpsoPumpEmulator get() = bench.pump
    }

    /** [slowdown] makes the pump's clock, and so its delivery, run that many times slower than the phone's. */
    private fun TestScope.bench(slowdown: Long = 1, events: MutableList<String> = mutableListOf()): Bench {
        val phoneStart = start.toInstant(ZoneOffset.UTC).toEpochMilli()
        val pump = YpsoPumpEmulator(clock = { phoneStart + testScheduler.currentTime / slowdown }, zone = ZoneOffset.UTC, random = Random(5))
        val emulator = YpsoEmulatorBleTransport(pump, scope = backgroundScope)
        assertThat(emulator.adapter.createBond(pump.address)).isTrue()
        return Bench(emulator, events)
    }

    private fun Bench.args(step: String, vararg more: Pair<String, String>): Map<String, String> =
        mapOf("key" to pump.key.hex(), "address" to pump.address, "bench" to BENCH_STATEMENT, "startCounter" to "2000000", "step" to step) + more

    private suspend fun TestScope.probe(bench: Bench, args: Map<String, String>, events: MutableList<String> = mutableListOf()): Run {
        val report = BenchProbe(bench, Phone(this, start), { events += "LOG $it" }).run(args)
        return Run(bench, report, events)
    }

    private suspend fun TestScope.run(step: String, vararg more: Pair<String, String>, slowdown: Long = 1, setUp: Bench.() -> Unit = {}): Run {
        val events = mutableListOf<String>()
        val bench = bench(slowdown, events).apply(setUp)
        return probe(bench, bench.args(step, *more), events)
    }

    private fun Run.fastIdle(): Boolean = !pump.state(linkUp = false).bolusRunning
    private fun Run.slowIdle(): Boolean = pump.state(linkUp = false).extendedBolus == null
    private fun Run.delivered(): Double = pump.state(linkUp = false).boluses.sum()

    // Whole runs

    @Test
    fun `bolus delivers once, watches the fast block to its end and sends no cancel to a bolus that finished`() = runTest {
        val run = run("bolus", "centiUnits" to "100", "rows" to "yes")
        assertThat(run.bench.starts.map { it.toList() }).containsExactly(standard(100).toList())
        assertThat(run.bench.cancels).isEmpty()
        assertThat(run.delivered()).isWithin(1e-9).of(1.0)
        assertThat(run.fastIdle()).isTrue()
        assertThat(run.report.restoreFailed).isFalse()
        assertThat(run.text).contains("RESTORED: the fast bolus block reads idle")
    }

    @Test
    fun `a bolus too small to be seen delivering gets no cancel once its time is up`() = runTest {
        val run = run("bolus", "centiUnits" to "10")
        assertThat(run.bench.starts).hasSize(1)
        assertThat(run.bench.cancels).isEmpty()
        assertThat(run.delivered()).isWithin(1e-9).of(0.1)
        assertThat(run.report.restoreFailed).isFalse()
    }

    @Test
    fun `bolus sends its one cancel at the time asked for and still delivers only once`() = runTest {
        val run = run("bolus", "centiUnits" to "500", "cancelAfterMillis" to "0")
        assertThat(run.bench.starts).hasSize(1)
        assertThat(run.bench.cancels.map { it.toList() }).containsExactly(YpsoCommands.cancelBolus(BolusBlock.FAST).toList())
        assertThat(run.delivered()).isLessThan(5.0)
        assertThat(run.fastIdle()).isTrue()
    }

    @Test
    fun `square-bolus delivers once and always ends with the slow block cancelled`() = runTest {
        val run = run("square-bolus", "centiUnits" to "100", "minutes" to "30", "holdSeconds" to "20")
        assertThat(run.bench.starts.map { it.toList() }).containsExactly(square(100, 30).toList())
        assertThat(run.bench.cancels.map { it.toList() }).containsExactly(YpsoCommands.cancelBolus(BolusBlock.SLOW).toList())
        assertThat(run.slowIdle()).isTrue()
        assertThat(run.report.restoreFailed).isFalse()
    }

    @Test
    fun `bolus-watch sends no bolus command and leaves a menu bolus running`() = runTest {
        val run = run("bolus-watch", "watchSeconds" to "30") { assertThat(pump.squareBolusOnPump(1.0, 15)).isTrue() }
        assertThat(run.bench.ops.filter { it == "W $BOLUS_START_STOP" }).isEmpty()
        assertThat(run.slowIdle()).isFalse()
        assertThat(run.text).doesNotContain("RESTORE FAILED")
    }

    @Test
    fun `history-scan reads the rows it is asked for from the newest back and sends no bolus command`() = runTest {
        val run = run("history-scan", "rows" to "50")
        assertThat(run.bench.ops.count { it == "R ${YpsoCharacteristic.EVENT_VALUE}" }).isEqualTo(50)
        assertThat(run.bench.ops.filter { it == "W $BOLUS_START_STOP" }).isEmpty()
        assertThat(run.bench.ops.count { it == "W ${YpsoCharacteristic.EVENT_INDEX}" }).isEqualTo(4)
    }

    // Q28: a 0.1 U bolus while a menu bolus delivers

    @Test
    fun `without waitForFastSeconds a fast block that delivers is still a refusal`() = runTest {
        val run = run("bolus", "centiUnits" to "10") { assertThat(pump.bolusOnPump(20.0)).isTrue() }
        assertThat(run.bench.ops.filter { it == "W $BOLUS_START_STOP" }).isEmpty()
    }

    @Test
    fun `waitForFastSeconds sends nothing when the fast block never reads delivering`() = runTest {
        val run = run("bolus", "centiUnits" to "10", "waitForFastSeconds" to "5")
        assertThat(run.bench.ops.filter { it == "W $BOLUS_START_STOP" }).isEmpty()
        assertThat(run.text).contains("REFUSED")
    }

    @Test
    fun `waitForFastSeconds refuses any amount but 0_1 U before the first byte`() = runTest {
        for (amount in listOf("20", "100", "500")) {
            val run = run("bolus", "centiUnits" to amount, "waitForFastSeconds" to "30") { assertThat(pump.bolusOnPump(5.0)).isTrue() }
            assertWithMessage(amount).that(run.bench.ops).isEmpty()
        }
    }

    @Test
    fun `waitForFastSeconds sends exactly one 0_1 U bolus once a menu bolus delivers, and the restore stops the menu bolus`() = runTest {
        val run = run("bolus", "centiUnits" to "10", "waitForFastSeconds" to "30") { assertThat(pump.bolusOnPump(20.0)).isTrue() }
        assertThat(run.bench.starts.map { it.toList() }).containsExactly(standard(10).toList())
        assertThat(run.fastIdle()).isTrue()
        assertThat(run.delivered()).isLessThan(20.0)
    }

    // Q24: a standard bolus of 30.1 U

    @Test
    fun `the probe's standard bolus encoder matches the driver's wherever the driver's accepts`() {
        for (amount in listOf(10, 500, 2990, 3000)) {
            assertWithMessage("$amount").that(ProbeEncoders.standardBolus(amount.toLong()).toList()).isEqualTo(standard(amount).toList())
        }
    }

    @Test
    fun `bolus-over-limit without the cartridge statement sends nothing`() = runTest {
        for (statement in listOf(null, "yes", "in")) {
            val bench = bench()
            val args = bench.args("bolus-over-limit").let { if (statement == null) it else it + ("cartridge" to statement) }
            assertWithMessage("$statement").that(probe(bench, args).bench.ops).isEmpty()
        }
    }

    @Test
    fun `bolus-over-limit sends one 30_1 U bolus and cancels it at once after the answer`() = runTest {
        val run = run("bolus-over-limit", "cartridge" to "removed") { acceptOverLimit = true }
        assertThat(run.bench.starts.map { it.toList() }).containsExactly(ProbeEncoders.standardBolus(OVER_LIMIT).toList())
        assertThat(run.bench.cancels).hasSize(1)
        assertThat(run.delivered()).isLessThan(1.0)
        assertThat(run.fastIdle()).isTrue()
        assertThat(run.report.restoreFailed).isFalse()
    }

    @Test
    fun `bolus-over-limit cancels once even when the pump refuses the bolus`() = runTest {
        val run = run("bolus-over-limit", "cartridge" to "removed")
        assertThat(run.bench.starts).hasSize(1)
        assertThat(run.bench.cancels).hasSize(1)
        assertThat(run.delivered()).isEqualTo(0.0)
    }

    @Test
    fun `bolus-over-limit's restore cancels a bolus still delivering when the first cancel was lost`() = runTest {
        val run = run("bolus-over-limit", "cartridge" to "removed") {
            acceptOverLimit = true
            emulator.loseCommand(EmulatedCommand.BOLUS_STOP)
        }
        assertThat(run.bench.starts).hasSize(1)
        assertThat(run.bench.cancels).hasSize(2)
        assertThat(run.delivered()).isLessThan(30.0)
        assertThat(run.fastIdle()).isTrue()
        assertThat(run.report.restoreFailed).isFalse()
    }

    @Test
    fun `the session's once-only guard covers the 30_1 U bolus`() = runTest {
        val bench = bench()
        val session = BenchSession(bench, bench.pump.key, bench.pump.address, BenchReport(), Phone(this, start), setOf(BOLUS_START_STOP), 2_000_000)
        assertThat(session.open()).isTrue()
        assertThat(session.read(BOLUS_STATUS, "bolus status")).isNotNull()
        session.write(BOLUS_START_STOP, ProbeEncoders.standardBolus(OVER_LIMIT), "first")
        assertThat(runCatching { session.write(BOLUS_START_STOP, ProbeEncoders.standardBolus(OVER_LIMIT), "second") }.exceptionOrNull()).isInstanceOf(ProbeRefusal::class.java)
        assertThat(bench.starts).hasSize(1)
    }

    // temp-basal

    private fun Run.tempBasalRuns(): Boolean = pump.state(linkUp = false).tempBasal != null

    @Test
    fun `temp-basal starts one temporary basal and always ends it`() = runTest {
        val run = run("temp-basal", "percent" to "50", "holdSeconds" to "10")
        assertThat(run.bench.tempBasalStarts.map { it.toList() }).containsExactly((YpsoCommands.startTempBasal(50, 15) as YpsoEncoding.Ok).value.toList())
        assertThat(run.bench.tempBasalStops).isNotEmpty()
        assertThat(run.tempBasalRuns()).isFalse()
        assertThat(run.report.restoreFailed).isFalse()
        assertThat(run.bench.ops.filter { it == "W $BOLUS_START_STOP" }).isEmpty()
    }

    @Test
    fun `temp-basal above 90 percent sends nothing`() = runTest {
        for (percent in listOf("100", "110", "200", "95", "-10")) {
            assertWithMessage(percent).that(run("temp-basal", "percent" to percent).bench.ops).isEmpty()
        }
    }

    @Test
    fun `temp-basal sends nothing while a temporary basal already runs`() = runTest {
        val bench = bench()
        assertThat(bench.pump.tempBasalOnPump(50, 60)).isTrue()
        delay(2_000)
        val run = probe(bench, bench.args("temp-basal"))
        assertThat(run.bench.ops.filter { it == "W $TEMP_BASAL_START_STOP" }).isEmpty()
        assertThat(run.tempBasalRuns()).isTrue()
    }

    @Test
    fun `temp-basal sends its start once when the pump refuses it or the answer is lost`() = runTest {
        val setUps = mapOf<String, Bench.() -> Unit>(
            "refused in Stop" to { assertThat(pump.suspendOnPump(true)).isTrue() },
            "answer lost" to { emulator.loseAnswer(EmulatedCommand.TEMP_BASAL_START) },
            "link lost after the write" to { afterTempBasalWrite = { if (tempBasalBodies.size == 1) emulator.breakLink() } }
        )
        for ((outcome, setUp) in setUps) {
            val run = run("temp-basal", setUp = setUp)
            assertWithMessage(outcome).that(run.bench.tempBasalStarts).hasSize(1)
            assertWithMessage(outcome).that(run.tempBasalRuns()).isFalse()
        }
    }

    @Test
    fun `temp-basal stops a temporary basal still running when the step ends by an exception`() = runTest {
        var reads = 0
        val run = run("temp-basal", "holdSeconds" to "30") { throwOnRead = { it == SYSTEM_STATUS && tempBasalStarts.isNotEmpty() && ++reads == 3 } }
        assertThat(run.text).contains("STOPPED by IllegalStateException")
        assertThat(run.bench.tempBasalStarts).hasSize(1)
        assertThat(run.bench.tempBasalStops).hasSize(1)
        assertThat(run.tempBasalRuns()).isFalse()
        assertThat(run.report.restoreFailed).isFalse()
    }

    @Test
    fun `the session's once-only guard covers a temporary basal start and passes its stop`() = runTest {
        val bench = bench()
        val session = BenchSession(bench, bench.pump.key, bench.pump.address, BenchReport(), Phone(this, start), setOf(TEMP_BASAL_START_STOP), 2_000_000)
        assertThat(session.open()).isTrue()
        assertThat(session.read(SYSTEM_STATUS, "system status")).isNotNull()
        val start = (YpsoCommands.startTempBasal(0, 15) as YpsoEncoding.Ok).value
        session.write(TEMP_BASAL_START_STOP, start, "first")
        assertThat(runCatching { session.write(TEMP_BASAL_START_STOP, start, "second") }.exceptionOrNull()).isInstanceOf(ProbeRefusal::class.java)
        session.write(TEMP_BASAL_START_STOP, YpsoCommands.stopTempBasal(), "stop")
        assertThat(bench.tempBasalStarts).hasSize(1)
        assertThat(bench.tempBasalStops).hasSize(1)
    }

    // Interlock 1: one delivery write per run, whatever its answer

    @Test
    fun `interlock 1 - a delivery step sends its bolus once whatever the answer`() = runTest {
        val outcomes = mapOf<String, Pair<Map<String, String>, Bench.() -> Unit>>(
            "refused in Stop" to (emptyMap<String, String>() to { assertThat(pump.suspendOnPump(true)).isTrue() }),
            "139" to (mapOf("startCounter" to "1") to {}),
            "answer lost" to (emptyMap<String, String>() to {
                emulator.loseAnswer(EmulatedCommand.BOLUS_START)
                emulator.loseAnswer(EmulatedCommand.EXTENDED_BOLUS_START)
            }),
            "link lost after the write" to (emptyMap<String, String>() to { afterBolusWrite = { emulator.breakLink() } })
        )
        for ((outcome, setUp) in outcomes) for ((step, amount) in listOf("bolus" to "200", "square-bolus" to "100")) {
            val run = run(step, "centiUnits" to amount, *setUp.first.toList().toTypedArray(), setUp = setUp.second)
            assertWithMessage("$step, $outcome: bolus starts handed to the pump").that(run.bench.starts).hasSize(1)
        }
    }

    @Test
    fun `interlock 1 - the session refuses a second delivery write and still passes a cancel`() = runTest {
        val bench = bench()
        val report = BenchReport()
        val session = BenchSession(bench, bench.pump.key, bench.pump.address, report, Phone(this, start), setOf(BOLUS_START_STOP), 2_000_000)
        assertThat(session.open()).isTrue()
        assertThat(session.read(BOLUS_STATUS, "bolus status")).isNotNull()
        session.write(BOLUS_START_STOP, standard(500), "first")
        val second = runCatching { session.write(BOLUS_START_STOP, standard(500), "second") }.exceptionOrNull()
        val other = runCatching { session.write(BOLUS_START_STOP, square(100, 30), "another kind") }.exceptionOrNull()
        session.write(BOLUS_START_STOP, YpsoCommands.cancelBolus(BolusBlock.FAST), "cancel")
        assertThat(second).isInstanceOf(ProbeRefusal::class.java)
        assertThat(other).isInstanceOf(ProbeRefusal::class.java)
        assertThat(bench.starts).hasSize(1)
        assertThat(bench.cancels).hasSize(1)
    }

    // Interlock 2: the undo of a delivery

    @Test
    fun `interlock 2 - a bolus still delivering at the step's deadline is cancelled`() = runTest {
        // 1 U then takes 12.6 s against the step's 11 s, and status trails a cancel by 4.2 s, inside the restore's wait.
        val run = run("bolus", "centiUnits" to "100", slowdown = 7)
        assertThat(run.bench.starts).hasSize(1)
        assertThat(run.bench.cancels).hasSize(1)
        assertThat(run.delivered()).isLessThan(1.0)
        assertThat(run.fastIdle()).isTrue()
        assertThat(run.report.restoreFailed).isFalse()
    }

    @Test
    fun `interlock 2 - a bolus still delivering when the step ends by an exception is cancelled`() = runTest {
        var bolusReads = 0
        val run = run("bolus", "centiUnits" to "500") { throwOnRead = { it == BOLUS_STATUS && starts.isNotEmpty() && ++bolusReads == 2 } }
        assertThat(run.text).contains("STOPPED by IllegalStateException")
        assertThat(run.bench.starts).hasSize(1)
        assertThat(run.bench.cancels).hasSize(1)
        assertThat(run.delivered()).isLessThan(5.0)
        assertThat(run.fastIdle()).isTrue()
    }

    @Test
    fun `interlock 2 - a bolus still delivering when the link is lost is cancelled after a reconnect`() = runTest {
        val run = run("bolus", "centiUnits" to "500") { afterBolusWrite = { if (starts.size == 1 && cancels.isEmpty()) emulator.breakLink() } }
        assertThat(run.bench.ops.count { it == "connect" }).isAtLeast(2)
        assertThat(run.bench.starts).hasSize(1)
        assertThat(run.bench.cancels).hasSize(1)
        assertThat(run.delivered()).isLessThan(5.0)
        assertThat(run.fastIdle()).isTrue()
        assertThat(run.report.restoreFailed).isFalse()
    }

    @Test
    fun `interlock 2 - a bolus still delivering when the run is cancelled is cancelled`() = runTest {
        val events = mutableListOf<String>()
        val bench = bench(events = events)
        val job = launch { probe(bench, bench.args("bolus", "centiUnits" to "500"), events) }
        while (bench.starts.isEmpty()) delay(100)
        delay(1_000)
        job.cancel()
        job.join()
        assertThat(bench.cancels).hasSize(1)
        assertThat(bench.pump.state(linkUp = false).bolusRunning).isFalse()
        assertThat(bench.pump.state(linkUp = false).boluses.sum()).isLessThan(5.0)
    }

    @Test
    fun `interlock 2 - a square bolus is cancelled when the step ends by an exception during the hold`() = runTest {
        var bolusReads = 0
        val run = run("square-bolus", "centiUnits" to "100") { throwOnRead = { it == BOLUS_STATUS && starts.isNotEmpty() && ++bolusReads == 3 } }
        assertThat(run.text).contains("STOPPED by IllegalStateException")
        assertThat(run.bench.starts).hasSize(1)
        assertThat(run.bench.cancels).hasSize(1)
        assertThat(run.slowIdle()).isTrue()
    }

    // Interlock 3: the probe's own amount limits, before the first byte

    @Test
    fun `interlock 3 - an amount or duration outside the probe's limits sends nothing`() = runTest {
        val refused = listOf(
            "bolus" to mapOf("centiUnits" to "510"), "bolus" to mapOf("centiUnits" to "3000"), "bolus" to mapOf("centiUnits" to "0"),
            "bolus" to mapOf("centiUnits" to "5"), "bolus" to mapOf("centiUnits" to "15"), "bolus" to mapOf("centiUnits" to "-10"),
            "bolus" to mapOf("centiUnits" to "0.5"), "bolus" to mapOf("centiUnits" to "100", "cancelAfterMillis" to "15001"),
            "bolus" to mapOf("centiUnits" to "100", "rows" to "maybe"),
            "square-bolus" to mapOf("centiUnits" to "210"), "square-bolus" to mapOf("centiUnits" to "25"),
            "square-bolus" to mapOf("centiUnits" to "100", "minutes" to "20"), "square-bolus" to mapOf("centiUnits" to "100", "minutes" to "75"),
            "square-bolus" to mapOf("centiUnits" to "100", "holdSeconds" to "121"), "square-bolus" to mapOf("centiUnits" to "100", "holdSeconds" to "4")
        )
        for ((step, more) in refused) {
            val run = run(step, *more.toList().toTypedArray())
            assertWithMessage("$step $more").that(run.bench.ops).isEmpty()
        }
        val largest = run("bolus", "centiUnits" to "500")
        assertThat(largest.bench.starts.map { it.toList() }).containsExactly(standard(500).toList())
    }

    // Interlock 4: only the delivery steps may write the bolus characteristic

    @Test
    fun `interlock 4 - only bolus and square-bolus declare the bolus characteristic, and the guard refuses it to every other step`() = runTest {
        assertThat(GuardedTransport.WRITABLE).contains(BOLUS_START_STOP)
        assertThat(BenchSteps.all.filter { BOLUS_START_STOP in it.writesTo }.map { it.name }).containsExactly("bolus", "bolus-over-limit", "square-bolus")
        assertThat(BenchSteps.all.filter { TEMP_BASAL_START_STOP in it.writesTo }.map { it.name }).containsExactly("temp-basal")
        val bench = bench()
        bench.emulator.connect(bench.pump.address)
        for (step in BenchSteps.all.filter { BOLUS_START_STOP !in it.writesTo }) {
            val guarded = GuardedTransport(bench, BenchReport(), Phone(this, start), step.writesTo)
            assertWithMessage(step.name).that(runCatching { guarded.write(BOLUS_START_STOP, byteArrayOf(0x11, 0)) }.exceptionOrNull()).isInstanceOf(ProbeRefusal::class.java)
        }
        assertThat(bench.ops.filter { it.startsWith("W ") }).isEmpty()
    }

    // Interlock 5: no statement, no counter, a bad argument

    @Test
    fun `interlock 5 - a bolus step without the bench statement, a start counter or its amount sends nothing`() = runTest {
        for (step in listOf("bolus", "square-bolus", "bolus-watch")) {
            val noStatement = run(step, "centiUnits" to "100", "bench" to "yes")
            assertWithMessage("$step without the statement").that(noStatement.bench.ops).isEmpty()
            val bench = bench()
            val noCounter = probe(bench, bench.args(step, "centiUnits" to "100") - "startCounter")
            assertWithMessage("$step without a start counter").that(noCounter.bench.ops).isEmpty()
        }
        for (step in listOf("bolus", "square-bolus")) assertWithMessage("$step without an amount").that(run(step).bench.ops).isEmpty()
    }

    // Interlock 6: nothing secret in the report

    @Test
    fun `interlock 6 - a bolus run's report holds no key, address, password or serial`() = runTest {
        for (step in listOf("bolus", "square-bolus", "bolus-watch")) {
            val run = run(step, "centiUnits" to "100", "watchSeconds" to "5")
            val pump = run.pump
            val password = (YpsoAccessPassword.forAddress(pump.address) as YpsoEncoding.Ok).value.hex()
            val everything = (run.text + "\n" + run.events.joinToString("\n")).lowercase()
            listOf(pump.key.hex(), password, pump.serial, pump.address, pump.address.replace(":", "")).forEach {
                assertWithMessage(step).that(everything).doesNotContain(it.lowercase())
            }
        }
    }

    // Interlock 7: the amount before the write, the screen after

    @Test
    fun `interlock 7 - the amount is announced before the bolus write and the checklist asks for the pump's screen`() = runTest {
        for ((step, amount) in listOf("bolus" to "0.50 U", "square-bolus" to "0.50 U")) {
            val run = run(step, "centiUnits" to "50")
            val announced = run.events.indexOfFirst { it.startsWith("LOG THIS RUN DELIVERS INSULIN") && it.contains(amount) }
            val written = run.events.indexOf("W $BOLUS_START_STOP")
            assertWithMessage(step).that(announced).isAtLeast(0)
            assertWithMessage(step).that(announced).isLessThan(written)
            val checklist = run.text.lines().dropWhile { !it.startsWith("OPERATOR CHECKLIST") }
            assertWithMessage(step).that(checklist.joinToString("\n")).contains("the pump's screen shows no running bolus")
        }
    }

    private fun standard(centiUnits: Int) = (YpsoCommands.standardBolus(centiUnits) as YpsoEncoding.Ok).value
    private fun square(centiUnits: Int, minutes: Int) = (YpsoCommands.extendedBolus(centiUnits, minutes) as YpsoEncoding.Ok).value

    private companion object {

        const val OVER_LIMIT = 3010L
        val CANCELS = BolusBlock.entries.map { YpsoCommands.cancelBolus(it) }
    }
}
