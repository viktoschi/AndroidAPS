package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.YpsoLimits
import app.aaps.pump.ypsopump.protocol.YpsoSettings
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import kotlin.math.abs

enum class CounterNeed { NONE, REQUIRED, OPTIONAL }

class BenchStep(
    val name: String,
    val answers: String,
    val writesTo: Set<YpsoCharacteristic>,
    val counter: CounterNeed,
    val arguments: List<ArgumentSpec> = emptyList(),
    val sends: String,
    val restores: String,
    val provokes139: Boolean = false,
    /** What insulin the run is about to deliver, from its checked arguments; null for a step that delivers none. */
    val delivers: (BenchArguments.() -> String)? = null,
    /** A check across arguments, run with the others before anything is sent. */
    val validate: (BenchArguments.() -> Unit)? = null,
    val run: suspend StepRun.() -> Unit
) {

    val writes: Boolean get() = writesTo.isNotEmpty()
}

object BenchSteps {

    private val program = ArgumentSpec.Choice("program", BasalProgram.entries.map { it.name }, true, "the program to write, which must not be the active one")
    private val hour = ArgumentSpec.Number("hour", 0L..23L, true, "the hour of the program whose rate is written")
    private val rate = ArgumentSpec.Number("rate", 0L..YpsoLimits.HOURLY_RATE_MAX_CENTI_UNITS_PER_HOUR, true, "the rate to write, in centi-units per hour")
    private val screenSeconds = ArgumentSpec.Number("screenSeconds", 5L..300L, false, "seconds to look at the pump's screen before switching back", 30)
    private val clockChecksum = ArgumentSpec.Choice("clockChecksum", listOf("yes", "no"), true, "yes to append a checksum as fact C4 reports, no to send the bare bytes fact K1 reads")
    private val offsetMinutes = ArgumentSpec.Number("offsetMinutes", -120L..120L, true, "minutes added to the phone's time for the test write, 2 to 120 either way")
    private val idleSeconds = ArgumentSpec.Number("idleSeconds", 10L..3600L, false, "longest wait for the pump to end an idle link", 900)
    private val watchSeconds = ArgumentSpec.Number("watchSeconds", 5L..600L, false, "longest wait for the observed event", 60)
    private val floorJump = ArgumentSpec.Number("floorJump", 1L..1_000_000L, false, "how far each attempt raises the counter", 4096)
    private val attempts = ArgumentSpec.Number("attempts", 1L..4L, false, "selector writes at most", 3)
    private val jump = ArgumentSpec.Number("jump", 2L..1_000_000L, false, "how far above the accepted counter the second write goes", 1000)
    private val rebootBefore = ArgumentSpec.Number("rebootBefore", 0L..0xFFFF_FFFFL, true, "the reboot counter reboot-before printed")
    private val lastCounterBefore = ArgumentSpec.Number("lastCounterBefore", 1L..0xFFFF_FFFFL, true, "the last write counter reboot-before printed as accepted")
    private val lastReadCounter = ArgumentSpec.Number("lastReadCounter", 0L..Long.MAX_VALUE, true, "the last read counter a run printed under the previous key")

    val all: List<BenchStep> = listOf(
        BenchStep(
            name = "session", answers = "session check: connect, password, versions, one encrypted status read (facts G2-G5, A4, E2-E4, S1)",
            writesTo = emptySet(), counter = CounterNeed.NONE,
            sends = "access password; reads only", restores = "nothing changes"
        ) {
            for (characteristic in listOf(
                YpsoCharacteristic.SUPERVISOR_SOFTWARE_VERSION, YpsoCharacteristic.CONTROL_SERVICE_VERSION, YpsoCharacteristic.BASE_SERVICE_VERSION,
                YpsoCharacteristic.SETTINGS_SERVICE_VERSION, YpsoCharacteristic.HISTORY_SERVICE_VERSION
            )) {
                val read = session.pump.read(characteristic)
                if (read is GattRead.Value) say("  $characteristic: \"${String(read.bytes, Charsets.US_ASCII).trimEnd('\u0000')}\" (${read.bytes.hex()})")
            }
            val status = status()
            observe(if (status != null) "an encrypted status read opened under the key and decoded" else "no decoded status: see the lines above")
        },

        BenchStep(
            name = "close-without-disconnect", answers = "transport observation 1: does closing the GATT client without a disconnect end the link, and when does the pump advertise again",
            writesTo = emptySet(), counter = CounterNeed.NONE, arguments = listOf(watchSeconds),
            sends = "access password; reads only", restores = "nothing changes"
        ) {
            status()
            say("closing the GATT client without a disconnect call")
            session.close()
            val seen = advertisingWithin(args.number(watchSeconds))
            observe(seen?.let { "the pump advertised $it ms after the close" } ?: "the pump was not seen advertising within ${args.number(watchSeconds)} s of the close (the scan matches names starting YpsoPump_, fact G25)")
        },

        BenchStep(
            name = "idle-link", answers = "bench question 9 and transport observation 1: how long the pump keeps an idle link, and whether it advertises within 10 s after",
            writesTo = emptySet(), counter = CounterNeed.NONE, arguments = listOf(idleSeconds, watchSeconds),
            sends = "access password; one status read, then nothing", restores = "nothing changes"
        ) {
            status()
            val limit = args.number(idleSeconds)
            val started = phone.elapsedMillis()
            say("idle: no reads or writes for up to $limit s")
            val ended = withTimeoutOrNull(limit * 1000) { session.pump.link.first { it !is GattLink.Ready } }
            if (ended == null) {
                observe("the link was still ready after $limit s idle")
                return@BenchStep
            }
            observe("the link ended after ${phone.elapsedMillis() - started} ms idle: $ended")
            val seen = advertisingWithin(args.number(watchSeconds))
            observe(seen?.let { "the pump advertised $it ms after the link ended" } ?: "the pump was not seen advertising within ${args.number(watchSeconds)} s")
        },

        BenchStep(
            name = "drop-watch", answers = "transport observations 2 and 3: a disconnect callback when Bluetooth goes off or the phone leaves range, and the bond state while Bluetooth is off",
            writesTo = emptySet(), counter = CounterNeed.NONE, arguments = listOf(watchSeconds),
            sends = "access password; one status read, then nothing", restores = "nothing changes; switch Bluetooth back on afterwards"
        ) {
            status()
            val limit = args.number(watchSeconds) * 1000
            val started = phone.elapsedMillis()
            say("NOW: switch Bluetooth off, or carry the phone out of range, within ${args.number(watchSeconds)} s")
            var offAt: Long? = null
            var droppedAt: Long? = null
            while (phone.elapsedMillis() - started < limit) {
                val now = phone.elapsedMillis() - started
                if (offAt == null && !phone.bluetoothOn()) {
                    offAt = now
                    observe("Bluetooth off at +$now ms; link then ${session.pump.link.value}; bond state while off: ${session.bondState()}")
                }
                if (droppedAt == null && session.pump.link.value !is GattLink.Ready) {
                    droppedAt = now
                    observe("the link left ready at +$now ms: ${session.pump.link.value}")
                }
                val off = offAt
                if (droppedAt != null && (off != null || now - droppedAt >= SETTLE_MILLIS)) break
                if (off != null && droppedAt == null && now - off >= SETTLE_MILLIS) {
                    observe("no disconnect reached the transport within ${SETTLE_MILLIS / 1000} s of Bluetooth off; the link still reads ${session.pump.link.value}")
                    break
                }
                delay(POLL_MILLIS)
            }
            if (offAt == null && droppedAt == null) observe("neither Bluetooth off nor a drop within ${args.number(watchSeconds)} s")
        },

        BenchStep(
            name = "basal-rate", answers = "bench questions 1 and 2: is a rate write to the inactive program accepted, and does it read back",
            writesTo = setOf(YpsoCharacteristic.SETTING_ID, YpsoCharacteristic.SETTING_VALUE), counter = CounterNeed.REQUIRED, arguments = listOf(program, hour, rate),
            sends = "SETTING_ID GLB(1), GLB(14..61); SETTING_VALUE GLB(rate), then GLB(original)",
            restores = "reads the rate and writes the original back unless it already reads so, reconnecting first if needed; a failure is the first line"
        ) {
            status()
            val target = BasalProgram.valueOf(args.choice(program))
            val hourOfDay = args.number(hour).toInt()
            val active = activeProgram() ?: throw ProbeRefusal("the active program did not read, so no rate was written")
            if (active == target) throw ProbeRefusal("program $target is active; this step writes only to the program that is not active")
            checklist += "the pump runs program $active (shown as the active basal program)"
            val id = (YpsoSettings.hourlyRateId(target, hourOfDay) as YpsoEncoding.Ok).value
            val slot = "program $target hour %02d (setting $id)".format(hourOfDay)
            val original = readSetting(id) ?: throw ProbeRefusal("$slot did not read, so no rate was written")
            say("ORIGINAL: $slot holds $original cU/h")
            checklist += "program $target at %02d:00: %s U/h".format(hourOfDay, units(original))
            val wanted = args.number(rate)
            if (wanted == original) throw ProbeRefusal("$slot already holds $wanted cU/h; a write of the same value cannot be told from no write")
            val activeNow = activeProgram()
            if (activeNow != active) {
                report.alert("ACTIVE PROGRAM CHANGED before the rate write: it read $active, now ${activeNow ?: "nothing"}; no rate was written. Check the active program on the pump's screen.")
                return@BenchStep
            }
            if (!ensureSetting(id)) throw ProbeRefusal("the selector did not confirm setting $id, so no rate was written")
            val restore = settingRestore(id, slot, original, "cU/h", "Set program $target hour %02d back to %s U/h on the pump's menu.".format(hourOfDay, units(original)))
            val written = change(restore, "$wanted cU/h") { session.write(YpsoCharacteristic.SETTING_VALUE, ProbeEncoders.settingValue(wanted), "rate write") }
            observe("rate write of $wanted cU/h to $slot: ${SessionText.write(written)}")
            val readBack = if (session.linkReady) readSetting(id) else null
            readBack?.let { restore.probable = "$it cU/h (read back)" }
            observe("read-back of $slot: ${readBack?.let { "$it cU/h" } ?: "no value"} (wrote $wanted, held $original)")
            restoreAll()
            if (!session.linkReady) return@BenchStep
            val after = activeProgram()
            if (after != active) report.alert("ACTIVE PROGRAM CHANGED during the step: it read $active before, ${after ?: "nothing"} after. Check the active program on the pump's screen.")
        },

        BenchStep(
            name = "program-switch", answers = "bench question 3: does writing setting 1 switch the program on the pump's screen",
            writesTo = setOf(YpsoCharacteristic.SETTING_ID, YpsoCharacteristic.SETTING_VALUE, YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED, arguments = listOf(screenSeconds),
            sends = "SETTING_ID GLB(1); SETTING_VALUE GLB(3 or 10), then GLB(original); EVENT_INDEX GLB(0)",
            restores = "always writes the original program back, unless the switch was refused with a named status and setting 1 still reads the original; reconnects first if needed; a failure is the first line"
        ) {
            status()
            val active = activeProgram() ?: throw ProbeRefusal("the active program did not read, so nothing was written")
            val other = if (active == BasalProgram.A) BasalProgram.B else BasalProgram.A
            checklist += "the pump runs program $active (shown as the active basal program)"
            if (!ensureSetting(YpsoSettings.ACTIVE_PROGRAM)) throw ProbeRefusal("the selector did not confirm setting 1, so nothing was written")
            val restore = programRestore(active)
            val written = change(restore, "program $other") { session.write(YpsoCharacteristic.SETTING_VALUE, ProbeEncoders.settingValue(other.wire), "program switch") }
            observe("switch $active -> $other: ${SessionText.write(written)}")
            val readBack = if (session.linkReady) activeProgram() else null
            observe("setting 1 reads ${readBack ?: "nothing"} after the switch")
            say("LOOK AT THE PUMP'S SCREEN NOW: which program does it show as active? Note it with the time (setting 1 reads ${readBack ?: "nothing"}; the switch asked for $other).")
            waitKeepingLink(args.number(screenSeconds), "for the operator to read the pump's screen")
            restoreAll()
            if (session.linkReady) newestEvents(NEWEST_ROWS)
        },

        clockStep(
            name = "clock-date", answers = "bench question 4: is a date write accepted, and which type 12 row does it add",
            arguments = listOf(clockChecksum),
            sends = "SYSTEM_DATE year u16 LE, month, day (+ checksum if asked): the phone's date + 1 day; then the phone's date and time; EVENT_INDEX GLB(0)"
        ) { now, checksum ->
            val test = now.toLocalDate().plusDays(1)
            Triple("date $test", YpsoCharacteristic.SYSTEM_DATE, ProbeEncoders.date(test, checksum))
        },

        clockStep(
            name = "clock-time", answers = "bench question 5: is a time write accepted, and which type 13 row does it add",
            arguments = listOf(clockChecksum, offsetMinutes),
            sends = "SYSTEM_TIME hour, minute, second (+ checksum if asked): the phone's time + offsetMinutes; then the phone's date and time; EVENT_INDEX GLB(0)"
        ) { now, checksum ->
            val offset = args.number(offsetMinutes)
            if (abs(offset) < 2) throw ProbeRefusal("-e offsetMinutes must be at least 2 either way, so the change shows on the pump's screen")
            val test = now.plusMinutes(offset)
            if (test.toLocalDate() != now.toLocalDate() || test.toLocalTime() !in CLOCK_WINDOW)
                throw ProbeRefusal("the phone's time ${now.toLocalTime()} plus $offset minutes comes within 15 minutes of midnight (fact K2); run this step later")
            val time = test.toLocalTime().truncatedTo(ChronoUnit.SECONDS)
            Triple("time $time", YpsoCharacteristic.SYSTEM_TIME, ProbeEncoders.time(time, checksum))
        },

        BenchStep(
            name = "counter-floor", answers = "establishes the write counter floor with event selector writes, for the next run's -e startCounter",
            writesTo = setOf(YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.OPTIONAL, arguments = listOf(floorJump, attempts),
            sends = "EVENT_INDEX GLB(far index) at startCounter (default 1), then + floorJump per attempt",
            restores = "nothing to restore: the event selector is a read cursor", provokes139 = true
        ) {
            status()
            var counter = args.startCounter() ?: 1L
            val avoid = mutableSetOf<Long>()
            for (attempt in 1..args.number(attempts)) {
                say("attempt $attempt at write counter $counter: a counter below the floor is designed to return status 139")
                val witness = witnessedEventWrite("floor attempt $attempt", counter, avoid) ?: return@BenchStep
                avoid += witness.target
                if (witness.applied) {
                    observe("write counter $counter was accepted; the floor is $counter")
                    return@BenchStep
                }
                if (witness.after == null) return@BenchStep
                counter += args.number(floorJump)
            }
            val last = counter - args.number(floorJump)
            observe("no attempt was accepted; the floor is at or above $last")
            session.nextRunAdvice = "no write counter is known to be accepted: the floor is at or above $last; next run: counter-floor -e ${BenchArgumentNames.START_COUNTER} $counter"
        },

        BenchStep(
            name = "counter-jump", answers = "bench question 7: is a selector write whose counter is far above the last accepted one accepted",
            writesTo = setOf(YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED, arguments = listOf(jump),
            sends = "EVENT_INDEX GLB(far index) at startCounter, then at startCounter + jump",
            restores = "nothing to restore: the event selector is a read cursor"
        ) {
            status()
            val base = args.startCounter()!!
            val first = witnessedEventWrite("baseline", base) ?: return@BenchStep
            if (!first.applied) {
                observe("the baseline at $base was not accepted, so the jump says nothing; run counter-floor first")
                return@BenchStep
            }
            val second = witnessedEventWrite("jump of ${args.number(jump)}", base + args.number(jump), setOf(first.target)) ?: return@BenchStep
            observe("a jump of ${args.number(jump)} from accepted $base: ${if (second.applied) "accepted" else second.classify()}")
        },

        BenchStep(
            name = "counter-reuse", answers = "bench question 8: does a selector write that reuses the last accepted counter return 139 and leave the selector",
            writesTo = setOf(YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED,
            sends = "EVENT_INDEX GLB(far index) at startCounter, then GLB(another far index) at startCounter again",
            restores = "nothing to restore: the event selector is a read cursor", provokes139 = true
        ) {
            status()
            val base = args.startCounter()!!
            val first = witnessedEventWrite("baseline", base) ?: return@BenchStep
            if (!first.applied) {
                observe("the baseline at $base was not accepted, so a reuse says nothing; run counter-floor first")
                return@BenchStep
            }
            say("the next write reuses counter $base and is designed to return status 139")
            val reuse = witnessedEventWrite("reuse of $base", base, setOf(first.target)) ?: return@BenchStep
            observe("reused counter $base: ${SessionText.write(reuse.write)}; ${reuse.classify()}")
        },

        BenchStep(
            name = "reboot-before", answers = "bench question 6, first run: the reboot counter and an accepted write counter before a storage-mode reboot",
            writesTo = setOf(YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED,
            sends = "EVENT_INDEX GLB(far index) at startCounter",
            restores = "nothing to restore: the event selector is a read cursor"
        ) {
            status() ?: return@BenchStep
            val base = args.startCounter()!!
            val witness = witnessedEventWrite("before reboot", base) ?: return@BenchStep
            if (!witness.applied) {
                observe("write counter $base was not accepted; run counter-floor first, then this step again")
                return@BenchStep
            }
            observe("reboot counter ${session.reboot}, write counter $base accepted")
            say("NEXT: reboot the pump by storage mode (fact R1), then run reboot-after with -e rebootBefore ${session.reboot} -e lastCounterBefore $base")
        },

        BenchStep(
            name = "reboot-after", answers = "bench question 6, second run: after a storage-mode reboot, is write counter 1 accepted, and if not, the counter after the old floor",
            writesTo = setOf(YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.NONE, arguments = listOf(rebootBefore, lastCounterBefore),
            sends = "EVENT_INDEX GLB(far index) at write counter 1; if not accepted, at lastCounterBefore + 1",
            restores = "nothing to restore: the event selector is a read cursor", provokes139 = true
        ) {
            status() ?: return@BenchStep
            val previous = args.number(rebootBefore)
            if (session.reboot == previous) throw ProbeRefusal("the reboot counter still reads $previous: the pump has not rebooted, so nothing was written")
            observe("reboot counter $previous -> ${session.reboot}; read counter now ${session.firstReadCounter}")
            say("the next write uses counter 1 and returns status 139 if the floor survived the reboot")
            val first = witnessedEventWrite("counter 1 after reboot", 1) ?: return@BenchStep
            if (first.applied) {
                observe("write counter 1 was accepted after the reboot")
                return@BenchStep
            }
            val next = args.number(lastCounterBefore) + 1
            val second = witnessedEventWrite("counter $next after reboot", next, setOf(first.target)) ?: return@BenchStep
            observe("write counter 1 ${first.classify()}; write counter $next ${second.classify()}")
        },

        BenchStep(
            name = "key-change", answers = "bench question 11: is the first read counter under a new key lower than the last under the old key",
            writesTo = emptySet(), counter = CounterNeed.NONE, arguments = listOf(lastReadCounter),
            sends = "access password; one status read", restores = "nothing changes"
        ) {
            status() ?: return@BenchStep
            val old = args.number(lastReadCounter)
            val now = session.firstReadCounter!!
            observe("read counter $now under this key, reboot ${session.reboot}; the old key's last was $old: ${if (now < old) "lower" else "not lower"}")
        },

        BenchStep(
            name = "setting-selector-advance", answers = "bench question 12: after reading setting 14's value once, does the setting selector still read 14",
            writesTo = setOf(YpsoCharacteristic.SETTING_ID), counter = CounterNeed.REQUIRED,
            sends = "SETTING_ID GLB(14) unless it already reads 14",
            restores = "nothing to restore: the setting selector is a read cursor"
        ) {
            status()
            if (!ensureSetting(14)) return@BenchStep
            val again = glb(YpsoCharacteristic.SETTING_ID, "setting selector, second read before the value")
            if (again != 14L) {
                observe("the setting selector moved to $again on a selector read alone; a value read cannot be judged")
                return@BenchStep
            }
            glb(YpsoCharacteristic.SETTING_VALUE, "setting 14 value")
            val after = glb(YpsoCharacteristic.SETTING_ID, "setting selector after the value read")
            observe("after one value read the setting selector reads ${after ?: "nothing"}: ${if (after == 14L) "it stayed" else if (after == 15L) "it advanced by one" else "unexplained"}")
        },

        BenchStep(
            name = "history-counts", answers = "bench questions 13 and 14: event, alarm and system history counts and indexes; run before and after an alarm or a system event",
            writesTo = emptySet(), counter = CounterNeed.NONE,
            sends = "access password; reads only", restores = "nothing changes"
        ) {
            status()
            for ((characteristic, label) in listOf(
                YpsoCharacteristic.EVENT_COUNT to "event count", YpsoCharacteristic.EVENT_INDEX to "event index",
                YpsoCharacteristic.ALARM_COUNT to "alarm count", YpsoCharacteristic.ALARM_INDEX to "alarm index",
                YpsoCharacteristic.SYSTEM_HISTORY_COUNT to "system count", YpsoCharacteristic.SYSTEM_HISTORY_INDEX to "system index"
            )) glb(characteristic, label)
        },

        BenchStep(
            name = "extended-read-interleave", answers = "bench question 25: does a read of the setting selector between frames 1 and 2 of a status read spoil the status read",
            writesTo = emptySet(), counter = CounterNeed.NONE,
            sends = "access password; reads only", restores = "nothing changes"
        ) {
            status("system status, uninterrupted")
            val statusFirst = session.pump.read(YpsoCharacteristic.SYSTEM_STATUS)
            val selectorFirst = session.pump.read(YpsoCharacteristic.SETTING_ID)
            if (statusFirst !is GattRead.Value || selectorFirst !is GattRead.Value) {
                observe("a first frame did not read; nothing to judge")
                return@BenchStep
            }
            val statusFrames = (YpsoFraming.totalFrames(statusFirst.bytes) as? YpsoDecoding.Ok)?.value ?: 0
            val selectorFrames = (YpsoFraming.totalFrames(selectorFirst.bytes) as? YpsoDecoding.Ok)?.value ?: 0
            val rest = mutableListOf<ByteArray>()
            repeat(maxOf(statusFrames, selectorFrames) - 1) {
                val frame = session.pump.read(YpsoCharacteristic.EXTENDED_READ)
                if (frame is GattRead.Value) rest += frame.bytes
            }
            observe("status read: ${interleaved(statusFirst.bytes, rest, statusFrames)}")
            observe("selector read: ${interleaved(selectorFirst.bytes, rest, selectorFrames)}")
            status("system status, uninterrupted, after")
        },

        BenchStep(
            name = "tag-flip", answers = "bench question 27: the final-frame code of a selector write whose tag has one byte flipped",
            writesTo = setOf(YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED,
            sends = "EVENT_INDEX GLB(far index) with tag byte 0 flipped",
            restores = "nothing to restore: the event selector is a read cursor"
        ) {
            status()
            say("the next write carries a damaged tag and is built to fail authentication")
            val witness = witnessedEventWrite("damaged tag", tamper = true) ?: return@BenchStep
            observe("damaged tag: ${SessionText.write(witness.write)}; ${witness.classify()}")
            status("system status after the damaged write")
        }
    ) + HistoryScan.step + BolusSteps.all + TempBasalStep.step

    /** Left out, with the reason, so the list shows what the probe does not ask. */
    val notCovered: List<String> = listOf(
        "bench questions 10, 15-18, 21-24, 26 and transport observations 4, 5 and 8: they need delivery, a pump-menu action that cannot be bounded, or a key exchange",
        "bench questions 19 and 20 and transport observations 7 and 9: the transport reaches only the characteristics in YpsoCharacteristic and exposes no service table; see the pull request",
        "transport observations 6 and 10: every step reports each GATT status (5 and 15 flagged) and the phone's Android version",
        "a standard bolus above 5 U or a square bolus above 2 U (Q24, Q29 at those amounts), and a standard bolus while the fast block delivers (Q28): the bolus steps refuse them",
        "the alarm and system rings' rows: the protocol module has their value characteristics and selectors now, but history-scan reads the event ring only and no probe step reads their rows yet",
        "a combination bolus over the link, and a square bolus left to run: start one on the pump's menu and watch it with bolus-watch (Q32, Q33, Q35)"
    )

    private fun StepRun.interleaved(first: ByteArray, rest: List<ByteArray>, frames: Int): String {
        if (frames < 1 || rest.size < frames - 1) return "too few frames to reassemble"
        val headers = (listOf(first) + rest.take(frames - 1)).joinToString(" ") { "0x%02x".format(it[0]) }
        return when (val message = YpsoFraming.reassemble(listOf(first) + rest.take(frames - 1))) {
            is YpsoDecoding.Failure -> "frames $headers do not reassemble: ${message.reason}"
            is YpsoDecoding.Ok      -> when (val opened = session.open(message.value)) {
                is YpsoDecoding.Ok      -> "frames $headers reassemble and open: body ${opened.value.body.hex()}"
                is YpsoDecoding.Failure -> "frames $headers reassemble but do not open: ${opened.reason}"
            }
        }
    }

    private fun units(centiUnits: Long): String = "%d.%02d".format(centiUnits / 100, centiUnits % 100)

    private fun settingRestore(id: Int, slot: String, original: Long, unit: String, manual: String) =
        StepRun.Restore(
            slot, "$original $unit", manual, writeFirst = false,
            read = { restore -> readSetting(id)?.also { restore.probable = "$it $unit (read back)" }?.let { it == original } },
            write = {
                val written = writeSetting(id, original, "restore $slot") ?: throw ProbeRefusal("the selector did not confirm setting $id")
                observe("restore of $slot to $original $unit: ${SessionText.write(written)}")
            }
        )

    private fun programRestore(active: BasalProgram) =
        StepRun.Restore(
            "the active program (setting 1)", "$active", "Switch the pump back to program $active on its menu.", writeFirst = true,
            read = { restore -> activeProgram()?.also { restore.probable = "$it (setting 1 reads so)" }?.let { it == active } },
            write = {
                val written = writeSetting(YpsoSettings.ACTIVE_PROGRAM, active.wire, "restore program $active") ?: throw ProbeRefusal("the selector did not confirm setting 1")
                observe("restore of program $active: ${SessionText.write(written)}")
            }
        )

    /**
     * A clock step: reads the pump's clock and its offset from the phone, refuses near midnight on either, makes one
     * test write, reads back, and always ends by writing the phone's date and time and comparing both.
     */
    private fun clockStep(
        name: String,
        answers: String,
        arguments: List<ArgumentSpec>,
        sends: String,
        test: StepRun.(LocalDateTime, Boolean) -> Triple<String, YpsoCharacteristic, ByteArray>
    ) = BenchStep(
        name = name, answers = answers,
        writesTo = setOf(YpsoCharacteristic.SYSTEM_DATE, YpsoCharacteristic.SYSTEM_TIME, YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED,
        arguments = arguments, sends = sends,
        restores = "writes the phone's date and time and reads both back, reconnecting first if needed; more than $TIME_TOLERANCE_SECONDS s off is the first line"
    ) {
        val checksum = args.choice(clockChecksum) == "yes"
        status()
        val pumpDate = date("pump date") ?: throw ProbeRefusal("the pump's date did not read, so nothing was written")
        val pumpTime = time("pump time") ?: throw ProbeRefusal("the pump's time did not read, so nothing was written")
        val now = phone.now()
        val pumpClock = LocalDateTime.of(pumpDate, pumpTime)
        val offset = Duration.between(now, pumpClock).seconds
        say("pump clock $pumpClock, phone ${now.truncatedTo(ChronoUnit.SECONDS)}: the pump is ${offset} s ${if (offset < 0) "behind" else "ahead"}")
        if (now.toLocalTime() !in CLOCK_WINDOW) throw ProbeRefusal("the phone's time ${now.toLocalTime()} is within 15 minutes of midnight (fact K2); run this step later")
        if (pumpTime !in CLOCK_WINDOW) throw ProbeRefusal("the pump's clock reads $pumpTime, within 15 minutes of midnight (fact K2); run this step later")
        if (abs(offset) > CLOCK_DIFFERENCE_SECONDS) say("PUMP CLOCK DIFFERS FROM THE PHONE by $offset s; this step ends by setting the pump to the phone's date and time")
        say("ORIGINAL OFFSET: before this step the pump clock was ${abs(offset)} s ${if (offset < 0) "behind" else "ahead of"} the phone; setting it to the phone's clock loses that offset")
        val (intended, characteristic, plaintext) = test(now, checksum)
        checklist += "the date and time on the pump's screen match the phone's"
        val restore = StepRun.Restore(
            "the pump clock", "$pumpClock (phone ${now.truncatedTo(ChronoUnit.SECONDS)})", "Set the pump's date and time to the phone's on its menu.", writeFirst = true,
            read = { restore -> pumpClockMatchesPhone(restore) },
            write = { writePhoneClock(checksum) }
        )
        val written = change(restore, intended) { session.write(characteristic, plaintext, "test $intended") }
        observe("$intended write, checksum ${if (checksum) "appended" else "absent"}: ${SessionText.write(written)}")
        if (!session.linkReady) observe("the link is ${session.pump.link.value} after the test write (fact K7)")
        else {
            val readDate = date("pump date after the test write")
            val readTime = time("pump time after the test write")
            if (readDate != null && readTime != null) restore.probable = "${LocalDateTime.of(readDate, readTime)} (read back)"
            observe("after writing $intended the pump reads ${readDate ?: "no date"} ${readTime ?: "no time"} (it read $pumpClock)")
        }
        restoreAll()
        if (session.linkReady) newestEvents(NEWEST_ROWS)
    }

    private suspend fun StepRun.writePhoneClock(checksum: Boolean) {
        if (phone.now().toLocalTime() !in CLOCK_WINDOW) say("the phone's clock is near midnight; the date and time are written anyway")
        session.write(YpsoCharacteristic.SYSTEM_DATE, ProbeEncoders.date(phone.now().toLocalDate(), checksum), "set date to the phone's")
        session.write(YpsoCharacteristic.SYSTEM_TIME, ProbeEncoders.time(phone.now().toLocalTime().truncatedTo(ChronoUnit.SECONDS), checksum), "set time to the phone's")
    }

    private suspend fun StepRun.pumpClockMatchesPhone(restore: StepRun.Restore): Boolean? {
        val readDate = date("pump date") ?: return null
        val readTime = time("pump time") ?: return null
        val pumpNow = LocalDateTime.of(readDate, readTime)
        val phoneNow = phone.now().truncatedTo(ChronoUnit.SECONDS)
        restore.probable = "$pumpNow (read back while the phone read $phoneNow)"
        restore.restoredText = "the pump clock was set to the phone's date and time; it reads $pumpNow while the phone reads $phoneNow"
        return abs(Duration.between(phone.now(), pumpNow).seconds) <= TIME_TOLERANCE_SECONDS
    }

    private val CLOCK_WINDOW = LocalTime.of(0, 15)..LocalTime.of(23, 45)
    private const val TIME_TOLERANCE_SECONDS = 5
    private const val CLOCK_DIFFERENCE_SECONDS = 180
    private const val NEWEST_ROWS = 3
    private const val POLL_MILLIS = 500L
    private const val SETTLE_MILLIS = 10_000L
}
