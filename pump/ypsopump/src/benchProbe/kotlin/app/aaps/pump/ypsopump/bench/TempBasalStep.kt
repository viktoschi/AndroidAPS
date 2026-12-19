package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoLimits
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** One temporary basal that can only lower delivery, always ended by the step or its restore. */
object TempBasalStep {

    private val percent = ArgumentSpec.Number("percent", 0L..90L, false, "the temporary basal in percent of the basal rate: 0 to 90 in steps of 10", 0, step = 10)
    private val holdSeconds = ArgumentSpec.Number("holdSeconds", 5L..60L, false, "seconds the temporary basal runs before the step stops it", 10)

    private const val MINUTES = YpsoLimits.TEMP_BASAL_MIN_MINUTES
    private const val READ_EVERY_MILLIS = 1_000L
    private const val STOP_SHOWS_MILLIS = 5_000L

    private class Start {

        var startedAt = 0L
        var answeredAt = 0L
        var handedOver = false
        var stopSent = false
    }

    val step = BenchStep(
        name = "temp-basal",
        answers = "Q30 and the temporary basal answers: one temporary basal of at most 90 %, stopped by the step",
        writesTo = setOf(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED,
        arguments = listOf(percent, holdSeconds),
        sends = "TEMP_BASAL_START_STOP start of percent for $MINUTES min, once; then the stop; EVENT_INDEX GLB(0)",
        restores = "reads system status and sends the stop while a temporary basal runs, reconnecting first if needed; a failure is the first line",
        delivers = {
            "one temporary basal of ${number(percent)} % for $MINUTES min, stopped after ${number(holdSeconds)} s; it can only lower delivery"
        }
    ) {
        checklist += "the pump's screen shows no running temporary basal"
        val wanted = args.number(percent).toInt()
        val hold = args.number(holdSeconds)
        val plaintext = when (val start = YpsoCommands.startTempBasal(wanted, MINUTES)) {
            is YpsoEncoding.Ok      -> start.value
            is YpsoEncoding.Refused -> throw ProbeRefusal(start.reason)
        }
        val before = status("system status before the temporary basal") ?: throw ProbeRefusal("the system status did not read or decode, so nothing was sent")
        say("  mode ${before.mode}, level ${before.reservoir}, temporary basal ${before.tempBasalPercent} % with ${before.tempBasalMinutesRemaining} min left")
        if (before.tempBasalRuns()) throw ProbeRefusal("a temporary basal already runs (${before.tempBasalPercent} %, ${before.tempBasalMinutesRemaining} min left), so nothing was sent")
        val run = Start()
        val restore = StepRun.Restore(
            "the temporary basal", "none running", "End the temporary basal on the pump's menu.", writeFirst = false,
            read = { restore -> stopped(run, restore) },
            write = { stop(run, "restore: stop of the temporary basal") }
        )
        run.startedAt = phone.elapsedMillis()
        val written = change(restore, "a temporary basal of $wanted %") {
            try {
                session.write(YpsoCharacteristic.TEMP_BASAL_START_STOP, plaintext, "temporary basal of $wanted %").also { run.handedOver = true }
            } catch (e: ProbeRefusal) {
                throw e
            } catch (e: Throwable) {
                run.handedOver = true
                throw e
            }
        }
        run.answeredAt = phone.elapsedMillis()
        observe("temporary basal of $wanted %: ${SessionText.write(written)}, answered ${run.answeredAt - run.startedAt} ms after the write began")
        while (phone.elapsedMillis() - run.answeredAt < hold * 1000) {
            currentCoroutineContext().ensureActive()
            if (!session.linkReady) {
                observe("the link went down during the hold: ${session.pump.link.value}")
                break
            }
            status("+${phone.elapsedMillis() - run.answeredAt} ms after the answer: system status")
            delay(READ_EVERY_MILLIS)
        }
        if (session.linkReady) {
            stop(run, "stop of the temporary basal after $hold s")
            status("system status after the stop")
        }
        restoreAll()
        if (!session.linkReady) return@BenchStep
        newestEvents(4)
        for ((characteristic, label) in listOf(
            YpsoCharacteristic.EVENT_COUNT to "event count", YpsoCharacteristic.ALARM_COUNT to "alarm count", YpsoCharacteristic.SYSTEM_HISTORY_COUNT to "system count"
        )) glb(characteristic, label)
    }

    /** After a stop, status may show the change late, so it is read again for up to [STOP_SHOWS_MILLIS] before a stop counts as failed. */
    private suspend fun StepRun.stopped(run: Start, restore: StepRun.Restore): Boolean? {
        val since = phone.elapsedMillis()
        while (true) {
            val status = status("system status for the restore") ?: return null
            restore.probable = "${status.tempBasalPercent} % with ${status.tempBasalMinutesRemaining} min left (system status reads so)"
            if (!status.tempBasalRuns()) return !run.handedOver || run.stopSent
            if (!run.stopSent || phone.elapsedMillis() - since >= STOP_SHOWS_MILLIS || !session.linkReady) return false
            delay(READ_EVERY_MILLIS)
        }
    }

    private suspend fun StepRun.stop(run: Start, label: String) {
        val written = session.write(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.stopTempBasal(), label)
        run.stopSent = true
        observe("$label, ${phone.elapsedMillis() - run.answeredAt} ms after the start's answer: ${SessionText.write(written)}")
    }

    private fun SystemStatus.tempBasalRuns(): Boolean = tempBasalMinutesRemaining > 0 || tempBasalPercent != 100L
}
