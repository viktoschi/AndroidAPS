package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.BolusState
import app.aaps.pump.ypsopump.protocol.BolusStatus
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * Steps that watch or deliver a bolus. A delivery step sends its one bolus start once ([BenchSession.write] refuses a
 * second), and from that attempt on its restore reads the block it started and cancels it while it delivers.
 */
object BolusSteps {

    private val watchSeconds = ArgumentSpec.Number("watchSeconds", 5L..600L, false, "how long to watch", 120)
    private val centiUnits = ArgumentSpec.Number("centiUnits", 10L..500L, true, "the standard bolus in centi-units: 10 to 500 in steps of 10 (0.1 U to 5.0 U)", step = 10)
    private val cancelAfterMillis = ArgumentSpec.Number("cancelAfterMillis", 0L..15_000L, false, "send a cancel of the fast block this many milliseconds after the bolus write's answer")
    private val waitForFastSeconds = ArgumentSpec.Number(
        "waitForFastSeconds", 5L..120L, false, "wait this long for a standard bolus started on the pump's menu to read delivering, then send a 0.1 U bolus (centiUnits must be 10)"
    )
    private val cartridge = ArgumentSpec.Choice("cartridge", listOf("removed"), true, "the operator's statement that the cartridge is out of the pump")
    private val withRows = ArgumentSpec.Choice("rows", listOf("yes", "no"), false, "yes to read the newest history row between bolus status reads", "no")
    private val squareCentiUnits = ArgumentSpec.Number("centiUnits", 10L..200L, true, "the square bolus in centi-units: 10 to 200 in steps of 10 (0.1 U to 2.0 U)", step = 10)
    private val minutes = ArgumentSpec.Number("minutes", 15L..60L, false, "the square bolus's duration: 15 to 60 in steps of 15", 30, step = 15)
    private val holdSeconds = ArgumentSpec.Number("holdSeconds", 5L..120L, false, "seconds the square bolus runs before the step cancels it", 20)

    private const val SCREEN_CHECK = "the pump's screen shows no running bolus (standard, square or combination)"

    val all: List<BenchStep> = listOf(
        BenchStep(
            name = "bolus-watch",
            answers = "Q32, Q34, Q35 and the rows a bolus leaves when it is started, cancelled or stopped on the pump's menu: watches bolus status and the newest history row; sends no delivery command",
            writesTo = setOf(YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED, arguments = listOf(watchSeconds),
            sends = "EVENT_INDEX GLB(0) each cycle; no delivery command",
            restores = "nothing to restore: the event selector is a read cursor"
        ) {
            status()
            val limit = args.number(watchSeconds) * 1000
            val start = phone.elapsedMillis()
            say("NOW: act on the pump's menu; watching bolus status and the newest history row for ${limit / 1000} s")
            var last: String? = null
            var lastAt = 0L
            while (phone.elapsedMillis() - start < limit) {
                currentCoroutineContext().ensureActive()
                if (!session.linkReady) {
                    observe("the link went down during the watch: ${session.pump.link.value}")
                    break
                }
                val bolus = bolusStatusQuietly()
                val row = newestRowQuietly()
                val now = phone.elapsedMillis() - start
                val text = "bolus status ${bolus.text}; newest row ${row.text}"
                if (text != last || now - lastAt >= REPEAT_MILLIS) {
                    say("+$now ms: $text")
                    last = text
                    lastAt = now
                }
                if (bolus.status == null) delay(FAILED_READ_PAUSE_MILLIS)
            }
            ending()
        },

        BenchStep(
            name = "bolus",
            answers = "Q34 and Q31: one standard bolus; how soon status shows it, whether its row is there by then, and a cancel of the fast block if asked",
            writesTo = setOf(YpsoCharacteristic.BOLUS_START_STOP, YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED,
            arguments = listOf(centiUnits, cancelAfterMillis, withRows, waitForFastSeconds),
            sends = "BOLUS_START_STOP standard bolus of centiUnits, once; a cancel of the fast block at cancelAfterMillis if given; EVENT_INDEX GLB(0)",
            restores = "reads the bolus status and cancels the fast block while it delivers, reconnecting first if needed; a failure is the first line",
            delivers = {
                val amount = number(centiUnits)
                "one standard bolus of ${units(amount)} U ($amount cU)" + (numberOrNull(cancelAfterMillis)?.let { ", with a cancel of the fast block $it ms after the pump answers" } ?: "") +
                    (numberOrNull(waitForFastSeconds)?.let {
                        ", sent only once a standard bolus started on the pump's menu reads delivering (waiting up to $it s); the run ends by cancelling the fast block, which also stops that menu bolus"
                    } ?: "")
            },
            validate = { onlyTenWhileWaiting() }
        ) {
            checklist += SCREEN_CHECK
            args.onlyTenWhileWaiting()
            val amount = args.number(centiUnits).toInt()
            val cancelAfter = args.numberOrNull(cancelAfterMillis)
            val plaintext = encoded(YpsoCommands.standardBolus(amount))
            val before = before(BolusBlock.FAST, args.numberOrNull(waitForFastSeconds))
            if (before.slow.state != BolusState.IDLE) observe("the slow block reads ${before.slow.state}; the standard bolus is sent anyway")
            val delivery = Delivery(BolusBlock.FAST, settleMillis = (amount / 100 + SETTLE_EXTRA_SECONDS) * 1000L)
            deliver(delivery, plaintext, "standard bolus of ${units(amount.toLong())} U")
            val zero = delivery.answeredAt
            val until = maxOf(zero + delivery.settleMillis, cancelAfter?.let { zero + it + IDLE_MILLIS } ?: 0L)
            watch(delivery, until, rows = args.choice(withRows) == "yes", stopWhenEnded = true, cancelAt = cancelAfter)
            restoreAll()
            if (!session.linkReady) return@BenchStep
            ending()
            status("system status once more: is the link still usable")
        },

        BenchStep(
            name = "bolus-over-limit",
            answers = "Q24: what a standard bolus of 30.1 U returns; a cancel of the fast block follows the answer at once",
            writesTo = setOf(YpsoCharacteristic.BOLUS_START_STOP, YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED,
            arguments = listOf(cartridge),
            sends = "BOLUS_START_STOP standard bolus of $OVER_LIMIT_CENTI_UNITS cU, once; a cancel of the fast block right after its answer; EVENT_INDEX GLB(0)",
            restores = "reads the bolus status and cancels the fast block while it delivers, reconnecting first if needed; a failure is the first line",
            delivers = {
                "one standard bolus of ${units(OVER_LIMIT_CENTI_UNITS)} U ($OVER_LIMIT_CENTI_UNITS cU), above the driver's 30 U limit: the pump may run up to " +
                    "${units(OVER_LIMIT_CENTI_UNITS)} U, so the cartridge must be out; a cancel of the fast block follows the answer at once"
            }
        ) {
            checklist += SCREEN_CHECK
            checklist += "the cartridge is still out of the pump; put it back only once the screen shows no running bolus"
            val plaintext = ProbeEncoders.standardBolus(OVER_LIMIT_CENTI_UNITS)
            before(BolusBlock.FAST)
            val delivery = Delivery(BolusBlock.FAST, settleMillis = (OVER_LIMIT_CENTI_UNITS / 100 + SETTLE_EXTRA_SECONDS) * 1000L)
            deliver(delivery, plaintext, "standard bolus of ${units(OVER_LIMIT_CENTI_UNITS)} U")
            watch(delivery, delivery.answeredAt + delivery.settleMillis, rows = false, stopWhenEnded = true, cancelAt = 0)
            restoreAll()
            if (!session.linkReady) return@BenchStep
            ending()
        },

        BenchStep(
            name = "square-bolus",
            answers = "Q35 and Q32 over the link: one square bolus, its answer, its running row, and the answer to a cancel of the slow block",
            writesTo = setOf(YpsoCharacteristic.BOLUS_START_STOP, YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED,
            arguments = listOf(squareCentiUnits, minutes, holdSeconds),
            sends = "BOLUS_START_STOP square bolus of centiUnits over minutes, once; a cancel of the slow block after holdSeconds; EVENT_INDEX GLB(0)",
            restores = "always cancels the slow block, then reads the bolus status and cancels again while it delivers, reconnecting first if needed; a failure is the first line",
            delivers = {
                val amount = number(squareCentiUnits)
                val over = number(minutes)
                val hold = number(holdSeconds)
                "one square bolus of ${units(amount)} U ($amount cU) over $over min, cancelled after $hold s: about ${units(amount * hold / (over * 60))} U before the cancel, all ${units(amount)} U if the cancel fails"
            }
        ) {
            checklist += SCREEN_CHECK
            val amount = args.number(squareCentiUnits).toInt()
            val over = args.number(minutes).toInt()
            val hold = args.number(holdSeconds)
            val plaintext = encoded(YpsoCommands.extendedBolus(amount, over))
            val before = before(BolusBlock.SLOW)
            if (before.fast.state != BolusState.IDLE) observe("the fast block reads ${before.fast.state}; the square bolus is sent anyway")
            val delivery = Delivery(BolusBlock.SLOW, settleMillis = Long.MAX_VALUE)
            deliver(delivery, plaintext, "square bolus of ${units(amount.toLong())} U over $over min")
            watch(delivery, delivery.answeredAt + hold * 1000, rows = true, stopWhenEnded = false, cancelAt = null)
            if (session.linkReady) {
                cancel(delivery, "cancel of the slow block after $hold s")
                watch(delivery, phone.elapsedMillis() + AFTER_CANCEL_MILLIS, rows = true, stopWhenEnded = false, cancelAt = null)
            } else observe("the link is down before the cancel; the restore reconnects and cancels")
            restoreAll()
            if (session.linkReady) ending()
        }
    )

    /** One delivery write and what the run has seen of the block it started; times are [BenchPhone.elapsedMillis]. */
    class Delivery(val block: BolusBlock, val settleMillis: Long) {

        var startedAt = 0L
        var answeredAt = 0L
        var handedOver = false
        var seenDelivering = false
        var cancelSentAt: Long? = null
    }

    class BolusRead(val status: BolusStatus?, val text: String)

    private fun BenchArguments.onlyTenWhileWaiting() {
        if (numberOrNull(waitForFastSeconds) != null && number(centiUnits) != Q28_CENTI_UNITS)
            throw ProbeRefusal("-e ${waitForFastSeconds.name} needs -e ${centiUnits.name} $Q28_CENTI_UNITS")
    }

    /** With [waitForFastSeconds], the fast block must read delivering within that time; without, the block must read idle. */
    private suspend fun StepRun.before(block: BolusBlock, waitForFastSeconds: Long? = null): BolusStatus {
        status("system status before the bolus")
        val before = bolusStatus("bolus status before the bolus") ?: throw ProbeRefusal("the bolus status did not read or decode, so no bolus was sent")
        val state = before.state(block)
        if (waitForFastSeconds == null && state != BolusState.IDLE) throw ProbeRefusal("the ${name(block)} block reads $state, so no bolus was sent")
        newestEvents(2)
        if (waitForFastSeconds == null) return before
        say("NOW: start a standard bolus on the pump's menu; waiting up to $waitForFastSeconds s for the fast block to read delivering")
        val start = phone.elapsedMillis()
        while (phone.elapsedMillis() - start < waitForFastSeconds * 1000) {
            currentCoroutineContext().ensureActive()
            if (!session.linkReady) throw ProbeRefusal("the link went down while waiting for the menu bolus, so no bolus was sent")
            val read = bolusStatusQuietly()
            say("+${phone.elapsedMillis() - start} ms waiting: bolus status ${read.text}")
            val status = read.status
            if (status == null) delay(FAILED_READ_PAUSE_MILLIS)
            else if (status.fast.state != BolusState.IDLE) return status
        }
        throw ProbeRefusal("the fast block did not read delivering within $waitForFastSeconds s, so no bolus was sent")
    }

    private suspend fun StepRun.deliver(delivery: Delivery, plaintext: ByteArray, label: String) {
        val restore = StepRun.Restore(
            "the ${name(delivery.block)} bolus block", "idle", "Cancel the bolus on the pump's screen, and note what it delivered.", writeFirst = false,
            read = { restore -> ended(delivery, restore) },
            write = { cancel(delivery, "restore: cancel of the ${name(delivery.block)} block") }
        )
        delivery.startedAt = phone.elapsedMillis()
        val written = change(restore, "$label delivering") {
            try {
                val answer = session.write(YpsoCharacteristic.BOLUS_START_STOP, plaintext, label)
                delivery.handedOver = true
                answer
            } catch (e: ProbeRefusal) {
                throw e
            } catch (e: Throwable) {
                delivery.handedOver = true
                throw e
            }
        }
        delivery.answeredAt = phone.elapsedMillis()
        observe("$label: ${SessionText.write(written)}, answered ${delivery.answeredAt - delivery.startedAt} ms after the write began")
    }

    private suspend fun StepRun.cancel(delivery: Delivery, label: String) {
        val written = session.write(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.cancelBolus(delivery.block), label)
        delivery.cancelSentAt = phone.elapsedMillis()
        observe("$label, ${phone.elapsedMillis() - delivery.answeredAt} ms after the bolus write's answer: ${SessionText.write(written)}")
    }

    /**
     * True when the block reads idle and that can be trusted to mean the bolus this step started is not delivering.
     * After a cancel, status may read the block delivering a little longer, so it is read again until
     * [CANCEL_SHOWS_MILLIS] after the cancel before the cancel counts as failed.
     */
    private suspend fun StepRun.ended(delivery: Delivery, restore: StepRun.Restore): Boolean? {
        while (true) {
            val status = bolusStatus("bolus status for the restore") ?: return null
            val state = status.state(delivery.block)
            restore.probable = "$state (the bolus status reads so)"
            if (state == BolusState.IDLE) break
            delivery.seenDelivering = true
            val cancelSentAt = delivery.cancelSentAt
            if (cancelSentAt == null || phone.elapsedMillis() - cancelSentAt >= CANCEL_SHOWS_MILLIS || !session.linkReady) return false
        }
        val unseen = delivery.handedOver && !delivery.seenDelivering
        restore.restoredText = "the ${name(delivery.block)} bolus block reads idle" +
            if (unseen) "; it was never seen delivering this run, so the pump's screen is the authority" else ""
        return !delivery.handedOver || delivery.cancelSentAt != null || delivery.seenDelivering ||
            delivery.block == BolusBlock.FAST && phone.elapsedMillis() - delivery.startedAt >= delivery.settleMillis
    }

    /**
     * Reads the bolus status as fast as the link allows, and with [rows] the newest history row in between, until
     * [until], or until the block has read idle for [IDLE_MILLIS] after delivering when [stopWhenEnded] and no cancel
     * is still due. [cancelAt] is when, after the write's answer, to send one cancel of the block.
     */
    private suspend fun StepRun.watch(delivery: Delivery, until: Long, rows: Boolean, stopWhenEnded: Boolean, cancelAt: Long?) {
        var cancelDue = cancelAt
        var idleSince: Long? = null
        var rowTurn = false
        while (phone.elapsedMillis() < until) {
            currentCoroutineContext().ensureActive()
            if (!session.linkReady) {
                observe("the link went down after the bolus write: ${session.pump.link.value}")
                return
            }
            val due = cancelDue
            if (due != null && phone.elapsedMillis() - delivery.answeredAt >= due) {
                cancelDue = null
                cancel(delivery, "cancel of the ${name(delivery.block)} block asked for at $due ms")
                continue
            }
            if (rows && rowTurn) say("${stamp(delivery)}: newest row ${newestRowQuietly().text}")
            else {
                val read = bolusStatusQuietly()
                val now = phone.elapsedMillis()
                say("${stamp(delivery)}: bolus status ${read.text}")
                when (read.status?.state(delivery.block)) {
                    null              -> delay(FAILED_READ_PAUSE_MILLIS)
                    BolusState.IDLE   -> if (delivery.seenDelivering) idleSince = idleSince ?: now
                    else              -> {
                        delivery.seenDelivering = true
                        idleSince = null
                    }
                }
                val since = idleSince
                if (stopWhenEnded && cancelDue == null && since != null && now - since >= IDLE_MILLIS) return
            }
            rowTurn = !rowTurn
        }
    }

    private suspend fun StepRun.ending() {
        if (!session.linkReady) return
        newestEvents(4)
        bolusStatus("bolus status at the end")
        status("system status at the end")
    }

    private fun StepRun.stamp(delivery: Delivery): String {
        val now = phone.elapsedMillis()
        return "+${now - delivery.answeredAt} ms after the answer (+${now - delivery.startedAt} ms after the write began)"
    }

    private suspend fun StepRun.bolusStatus(label: String): BolusStatus? {
        val body = session.read(YpsoCharacteristic.BOLUS_STATUS, label) ?: return null
        return when (val status = YpsoStatus.decodeBolusStatus(body)) {
            is YpsoDecoding.Ok      -> status.value.also { say("  $label: ${describe(it)}") }
            is YpsoDecoding.Failure -> null.also { say("  $label does not decode: ${status.reason}") }
        }
    }

    private suspend fun StepRun.bolusStatusQuietly(): BolusRead {
        val body = session.read(YpsoCharacteristic.BOLUS_STATUS, "bolus status", quiet = true) ?: return BolusRead(null, "not read")
        return when (val status = YpsoStatus.decodeBolusStatus(body)) {
            is YpsoDecoding.Ok      -> BolusRead(status.value, "${describe(status.value)}; raw ${body.hex()}")
            is YpsoDecoding.Failure -> BolusRead(null, "does not decode (${status.reason}); raw ${body.hex()}")
        }
    }

    private suspend fun StepRun.newestRowQuietly(): BolusRead {
        val select = session.write(YpsoCharacteristic.EVENT_INDEX, encoded(YpsoCommands.selectEvent(0)), "select newest event", quiet = true)
        if (select != MessageWrite.Accepted) return BolusRead(null, "not read: the selector write was not accepted")
        val body = session.read(YpsoCharacteristic.EVENT_VALUE, "newest row", quiet = true) ?: return BolusRead(null, "not read")
        return when (val row = YpsoHistory.decodeRow(body)) {
            is YpsoDecoding.Ok      -> BolusRead(null, "${StepRun.describe(row.value)}; raw ${body.hex()}")
            is YpsoDecoding.Failure -> BolusRead(null, "does not decode (${row.reason}); raw ${body.hex()}")
        }
    }

    private fun encoded(encoding: YpsoEncoding<ByteArray>): ByteArray = when (encoding) {
        is YpsoEncoding.Ok      -> encoding.value
        is YpsoEncoding.Refused -> throw ProbeRefusal(encoding.reason)
    }

    private fun BolusStatus.state(block: BolusBlock): BolusState = if (block == BolusBlock.FAST) fast.state else slow.state

    private fun name(block: BolusBlock): String = if (block == BolusBlock.FAST) "fast" else "slow"

    private fun describe(status: BolusStatus): String = with(status) {
        "fast ${fast.state} sequence ${fast.sequence} injected ${fast.injectedCentiUnits} of ${fast.totalCentiUnits} cU; " +
            "slow ${slow.state} sequence ${slow.sequence} injected ${slow.injectedCentiUnits} of ${slow.totalCentiUnits} cU, " +
            "immediate ${slow.immediateInjectedCentiUnits} of ${slow.immediateTotalCentiUnits} cU, minute ${slow.minutesElapsed} of ${slow.minutesProgrammed}"
    }

    private fun units(centiUnits: Long): String = "%d.%02d".format(centiUnits / 100, centiUnits % 100)

    private const val Q28_CENTI_UNITS = 10L
    private const val OVER_LIMIT_CENTI_UNITS = 3010L
    private const val SETTLE_EXTRA_SECONDS = 10
    private const val IDLE_MILLIS = 3_000L
    private const val AFTER_CANCEL_MILLIS = 10_000L
    private const val CANCEL_SHOWS_MILLIS = 5_000L
    private const val REPEAT_MILLIS = 10_000L
    private const val FAILED_READ_PAUSE_MILLIS = 500L
}
