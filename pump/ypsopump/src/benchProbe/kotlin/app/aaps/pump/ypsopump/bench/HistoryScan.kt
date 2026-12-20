package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object HistoryScan {

    private val rows = ArgumentSpec.Number("rows", 10L..3000L, false, "how many event rows to read, newest first", 1000)
    private val ringRows = ArgumentSpec.Number("ringRows", 1L..20L, false, "how many rows to read from each of the alarm and system rings, newest first", 5)

    private class Ring(
        val name: String,
        val countCharacteristic: YpsoCharacteristic,
        val indexCharacteristic: YpsoCharacteristic,
        val valueCharacteristic: YpsoCharacteristic,
        val select: (Int) -> YpsoEncoding<ByteArray>
    )

    private val rings = listOf(
        Ring("alarm", YpsoCharacteristic.ALARM_COUNT, YpsoCharacteristic.ALARM_INDEX, YpsoCharacteristic.ALARM_VALUE, YpsoCommands::selectAlarm),
        Ring("system", YpsoCharacteristic.SYSTEM_HISTORY_COUNT, YpsoCharacteristic.SYSTEM_HISTORY_INDEX, YpsoCharacteristic.SYSTEM_HISTORY_VALUE, YpsoCommands::selectSystemHistory)
    )

    val ringStep = BenchStep(
        name = "ring-rows",
        answers = "Q37: reads the newest rows of the alarm and system history rings through their value characteristics",
        writesTo = rings.map { it.indexCharacteristic }.toSet(), counter = CounterNeed.REQUIRED, arguments = listOf(ringRows),
        sends = "ALARM_INDEX GLB(0) and SYSTEM_HISTORY_INDEX GLB(0); no delivery command",
        restores = "nothing to restore: the alarm and system selectors are read cursors"
    ) {
        status()
        val wanted = args.number(ringRows).toInt()
        for (ring in rings) {
            val count = glb(ring.countCharacteristic, "${ring.name} count") ?: continue
            val select = (ring.select(0) as YpsoEncoding.Ok).value
            val selected = session.write(ring.indexCharacteristic, select, "select newest ${ring.name} row", quiet = true)
            if (selected != MessageWrite.Accepted || glb(ring.indexCharacteristic, "${ring.name} index") != 0L) {
                observe("the ${ring.name} selector is not on the newest row; no ${ring.name} rows read")
                continue
            }
            val toRead = minOf(wanted.toLong(), count).toInt()
            say("reading $toRead of $count ${ring.name} rows, newest first; frames are reported only when they fail")
            val types = sortedMapOf<Int, Int>()
            var read = 0
            while (read < toRead) {
                currentCoroutineContext().ensureActive()
                if (!session.linkReady) {
                    observe("the link went down after $read of $toRead ${ring.name} rows: ${session.pump.link.value}")
                    break
                }
                val body = session.read(ring.valueCharacteristic, "${ring.name} row $read", quiet = true)
                if (body == null) {
                    observe("${ring.name} row $read did not read; stopped after $read of $toRead rows")
                    break
                }
                say(
                    when (val row = YpsoHistory.decodeRow(body)) {
                        is YpsoDecoding.Ok      -> "${ring.name} row $read: ${StepRun.describe(row.value)}; raw ${body.hex()}".also { types.merge(row.value.type, 1, Int::plus) }
                        is YpsoDecoding.Failure -> "${ring.name} row $read does not decode (${row.reason}); raw ${body.hex()}"
                    }
                )
                read++
            }
            observe("read $read of $toRead ${ring.name} rows; rows per type: ${types.entries.joinToString { "type ${it.key}: ${it.value}" }}")
        }
    }

    val step = BenchStep(
        name = "history-scan",
        answers = "Q16 and the aborted-delivery rows: reads the event ring from the newest row back, and the counts and indexes of the event, alarm and system rings",
        writesTo = setOf(YpsoCharacteristic.EVENT_INDEX), counter = CounterNeed.REQUIRED, arguments = listOf(rows),
        sends = "EVENT_INDEX GLB(0) once; no delivery command",
        restores = "nothing to restore: the event selector is a read cursor"
    ) {
        status()
        val count = glb(YpsoCharacteristic.EVENT_COUNT, "event count") ?: throw ProbeRefusal("the event count did not read, so nothing was written")
        val wanted = minOf(args.number(rows), count)
        val select = session.write(YpsoCharacteristic.EVENT_INDEX, (YpsoCommands.selectEvent(0) as YpsoEncoding.Ok).value, "select newest event")
        if (select != MessageWrite.Accepted || glb(YpsoCharacteristic.EVENT_INDEX, "event index") != 0L) {
            observe("the event selector is not on the newest row; no rows read")
            return@BenchStep
        }
        say("reading $wanted of $count event rows, newest first; frames are reported only when they fail")
        val types = sortedMapOf<Int, Int>()
        var read = 0L
        while (read < wanted) {
            currentCoroutineContext().ensureActive()
            if (!session.linkReady) {
                observe("the link went down after $read of $wanted rows: ${session.pump.link.value}")
                break
            }
            val body = session.read(YpsoCharacteristic.EVENT_VALUE, "event row $read", quiet = true)
            if (body == null) {
                observe("event row $read did not read; stopped after $read of $wanted rows")
                break
            }
            say(
                when (val row = YpsoHistory.decodeRow(body)) {
                    is YpsoDecoding.Ok      -> "row $read: ${StepRun.describe(row.value)}; raw ${body.hex()}".also { types.merge(row.value.type, 1, Int::plus) }
                    is YpsoDecoding.Failure -> "row $read does not decode (${row.reason}); raw ${body.hex()}"
                }
            )
            read++
        }
        observe("read $read of $wanted rows; rows per type: ${types.entries.joinToString { "type ${it.key}: ${it.value}" }}")
        if (!session.linkReady) return@BenchStep
        for ((characteristic, label) in listOf(
            YpsoCharacteristic.EVENT_COUNT to "event count", YpsoCharacteristic.EVENT_INDEX to "event index",
            YpsoCharacteristic.ALARM_COUNT to "alarm count", YpsoCharacteristic.ALARM_INDEX to "alarm index",
            YpsoCharacteristic.SYSTEM_HISTORY_COUNT to "system count", YpsoCharacteristic.SYSTEM_HISTORY_INDEX to "system index"
        )) glb(characteristic, label)
    }
}
