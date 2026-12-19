package app.aaps.pump.ypsopump

import app.aaps.core.data.plugin.PluginType
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.pump.ypsopump.history.FakeAaps
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.HistoryPhone
import app.aaps.pump.ypsopump.history.pumpId
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The record AAPS holds for an extended bolus start, written as the start writes it: before the write, at the phone
 * time it was sent at, under that time negated as its pump id. The emulator then runs the bolus as the pump runs one it
 * was sent, or runs none when the command was lost. Each history read settles the record or keeps it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoExtendedStartRecordPluginTest {

    private val context = RuntimeEnvironment.getApplication()
    private val rig = TempBasalRig(context, List(24) { 80 }, FILE)
    private val pump get() = rig.pump

    @After
    fun tearDown() = rig.close()

    /** Ready, and later than every row the ledger has seen so far. */
    private fun ready() {
        rig.ready()
        rig.seconds(10)
    }

    /** The start record of [units] over [minutes], written now; returns its pump id. */
    private fun startRecord(units: Double = 1.0, minutes: Int = 30): Long {
        val sentAt = rig.phone
        assertThat(runBlocking { rig.aaps.syncExtendedBolusWithPumpId(sentAt, PumpRate(units), minutes * 60_000L, false, -sentAt, PumpType.YPSOPUMP, rig.serial) }).isTrue()
        return -sentAt
    }

    /** The start reaches the pump [afterMillis] after its record, which runs it, and the start returns as it will. */
    private fun started(units: Double = 1.0, minutes: Int = 30, afterMillis: Long = 300): Long {
        val id = startRecord(units, minutes)
        rig.phone += afterMillis
        assertThat(pump.squareBolusOnPump(units, minutes)).isTrue()
        rig.phone += START_RETURNS_MILLIS
        return id
    }

    private fun read(): HistoryOutcome {
        val command = YpsoReadHistory("test")
        rig.command { executeCustomCommand(command) }
        rig.runQueue()
        return command.outcome!!
    }

    private fun valid(id: Long): Boolean = rig.aaps.extended.getValue(id).valid

    private fun held(): FakeAaps.Extended? = rig.aaps.extendedAt(rig.phone)

    private fun rowId(): Long = rig.ledger.newestOfTypes(rig.serial, listOf(1, 3, 17, 18))!!.key.pumpId

    /** Stop and Run on the menu: Stop ends every delivery. */
    private fun stopAndRun() {
        assertThat(pump.suspendOnPump(true)).isTrue()
        assertThat(pump.suspendOnPump(false)).isTrue()
    }

    private fun rewriteRows(change: (HistoryRow) -> ByteArray?) {
        rig.radio.rewrite = { c, _, body -> if (c == EVENT_VALUE) (YpsoHistory.decodeRow(body) as? YpsoDecoding.Ok)?.value?.let(change) else null }
    }

    private fun slowBlockReads(state: Int) {
        rig.radio.rewrite = { c, _, body -> if (c == BOLUS_STATUS) YpsoChecksum.append(body.copyOf(body.size - YpsoChecksum.SIZE).also { it[SLOW_STATE] = state.toByte() }) else null }
    }

    private fun original() {
        rig.radio.rewrite = { _, _, _ -> null }
    }

    @Test
    fun `the start's running row placed after its record leaves AAPS holding the row's record only`() {
        ready()
        val id = started(afterMillis = 1_000)

        read()

        val row = rig.aaps.extended.getValue(rowId())
        assertWithMessage("the row's record cut the start record").that(rig.aaps.extended.getValue(id).endId).isEqualTo(rowId())
        assertThat(row.timestamp).isGreaterThan(-id)
        assertThat(valid(id)).isFalse()
        assertThat(rig.aaps.validExtended).containsExactly(row)
        assertThat(held()).isSameInstanceAs(row)
        assertThat(row.amount).isEqualTo(1.0)
    }

    @Test
    fun `the start's running row placed at or before its record leaves AAPS holding the row's record only`() {
        ready()
        rig.phone += 500
        val id = startRecord()
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()
        rig.phone += 1_500

        read()

        val row = rig.aaps.extended.getValue(rowId())
        assertWithMessage("nothing cut the start record").that(rig.aaps.extended.getValue(id).endId).isNull()
        assertThat(row.timestamp).isAtMost(-id)
        assertThat(valid(id)).isFalse()
        assertThat(rig.aaps.validExtended).containsExactly(row)
        assertThat(held()).isSameInstanceAs(row)
    }

    @Test
    fun `a start whose command was lost leaves nothing after the read`() {
        ready()
        val id = startRecord()
        rig.phone += START_RETURNS_MILLIS
        assertThat(held()).isNotNull()

        read()

        assertThat(valid(id)).isFalse()
        assertThat(held()).isNull()
        assertThat(rig.aaps.validExtended).isEmpty()
    }

    /**
     * A square bolus given and stopped on the menu just before the start writes its record; the start's own row is
     * then the second slow row above the baseline, and its import waits on a bolus status the read could not take.
     */
    @Test
    fun `a slow row from the menu just before the start does not settle the record while the start's own row waits`() {
        ready()
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()
        rig.seconds(20)
        stopAndRun()
        rig.seconds(3)
        val id = started()
        val statusReads = rig.radio.readsOf(BOLUS_STATUS)
        rig.radio.rewrite = { c, n, body -> if (c == BOLUS_STATUS && n > statusReads + 1) ByteArray(body.size) else null }

        val first = read()

        assertThat(first).isInstanceOf(HistoryOutcome.Read::class.java)
        assertThat((first as HistoryOutcome.Read).complete).isFalse()
        assertThat(valid(id)).isTrue()
        original()
        rig.seconds(5)
        read()
        assertThat(valid(id)).isFalse()
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(0.09)
        assertThat(rig.aaps.validExtended).containsExactly(rig.aaps.extended.getValue(rowId()))
        assertThat(held()!!.amount).isEqualTo(1.0)
    }

    @Test
    fun `a read that does not reach the cursor keeps the record, and one that does removes it`() {
        ready()
        stopAndRun()
        rig.seconds(3)
        val id = started()
        rewriteRows { row -> if (row.type == STOP_OR_RUN) HistoryPhone.encode(row).also { it[4] = (it[4] + 1).toByte() } else null }

        read()

        assertThat(rig.aaps.extended).containsKey(rowId())
        assertThat(valid(id)).isTrue()
        original()
        rig.seconds(5)
        read()
        assertThat(valid(id)).isFalse()
        assertThat(rig.aaps.validExtended).containsExactly(rig.aaps.extended.getValue(rowId()))
    }

    @Test
    fun `a slow row without a time keeps the record until the row is placed`() {
        ready()
        // Its running row holds the cursor below the start's row, so that later scans read that row again.
        assertThat(pump.tempBasalOnPump(150, 60)).isTrue()
        read()
        rig.seconds(10)
        val id = started()
        assertThat(pump.driftClock(-2 * 3_600_000L)).isTrue()

        read()

        assertThat(rig.aaps.validExtended.map { it.endId }).containsExactly(null)
        assertThat(valid(id)).isTrue()
        assertThat(pump.driftClock(2 * 3_600_000L)).isTrue()
        rig.seconds(5)
        read()
        assertThat(valid(id)).isFalse()
        assertThat(rig.aaps.validExtended).containsExactly(rig.aaps.extended.getValue(rowId()))
    }

    @Test
    fun `a running row whose block reads idle at its import keeps the record until its finished row is imported`() {
        ready()
        val id = started(minutes = 15)
        slowBlockReads(IDLE)

        read()

        assertThat(rig.aaps.validExtended.map { it.endId }).containsExactly(null)
        assertThat(valid(id)).isTrue()
        original()
        rig.minutes(16)
        read()
        assertThat(valid(id)).isFalse()
        val row = rig.aaps.extended.getValue(rowId())
        assertThat(rig.aaps.validExtended).containsExactly(row)
        assertThat(row.amount).isWithin(1e-9).of(1.0)
    }

    @Test
    fun `a slow row AAPS does not take keeps the record`() {
        ready()
        val id = started()
        rig.aaps.registeredFrom = Long.MAX_VALUE

        read()

        assertThat(rig.aaps.extended.keys).containsExactly(id)
        assertThat(valid(id)).isTrue()
        assertThat(held()!!.amount).isEqualTo(1.0)
    }

    @Test
    fun `a bolus-aborted row above the baseline keeps the record`() {
        ready()
        val id = started()
        rig.seconds(20)
        stopAndRun()
        rewriteRows { row -> if (row.type == 1 || row.type == 3) HistoryPhone.encode(row.copy(type = 29)) else null }
        rig.seconds(3)

        read()

        assertThat(pump.state(linkUp = true).extendedBolus).isNull()
        assertThat(valid(id)).isTrue()
    }

    @Test
    fun `the first read of a restarted plugin keeps the record when it begins too soon after the start, and a later read removes it`() {
        ready()
        val id = started()
        rig.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        rig.plugin.setPluginEnabledBlocking(PluginType.PUMP, true)

        read()

        assertThat(rig.aaps.extended).containsKey(rowId())
        assertThat(valid(id)).isTrue()
        rig.seconds(2)
        read()
        assertThat(valid(id)).isFalse()
        assertThat(rig.aaps.validExtended).containsExactly(rig.aaps.extended.getValue(rowId()))
    }

    @Test
    fun `a start record running when the pump is removed keeps its part after the same pump is paired again and its row imported`() {
        ready()
        val id = started(afterMillis = 1_000)
        rig.minutes(5)
        rig.emulator.adapter.removeBond(pump.address)
        runBlocking { rig.plugin.removePump().join() }
        val record = rig.aaps.extended.getValue(id)
        assertWithMessage("the removal ended it").that(record.duration).isEqualTo(rig.phone + id)
        val part = record.amount
        rig.minutes(2)

        rig.pair()
        rig.runQueue()
        read()
        rig.seconds(5)
        read()

        assertWithMessage("the row's record starts after the part").that(rig.aaps.extended.getValue(rowId()).timestamp).isAtLeast(record.end)
        assertThat(valid(id)).isTrue()
        assertThat(record.amount).isEqualTo(part)
    }

    @Test
    fun `with no slow row above the baseline, a slow block reading delivering keeps the record, and the read that brings the row removes it`() {
        ready()
        val id = startRecord()
        rig.phone += START_RETURNS_MILLIS
        slowBlockReads(DELIVERING)

        read()

        assertThat(valid(id)).isTrue()
        original()
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()
        rig.seconds(2)
        read()
        assertThat(valid(id)).isFalse()
        assertThat(rig.aaps.validExtended).containsExactly(rig.aaps.extended.getValue(rowId()))
    }

    @Test
    fun `a start whose bolus was stopped having given nothing leaves nothing active after the read`() {
        ready()
        val id = started()
        stopAndRun()
        rewriteRows { row -> if (row.type == 3) HistoryPhone.encode(row.copy(value1 = 0)) else null }
        rig.seconds(3)

        read()

        assertThat(valid(id)).isFalse()
        assertThat(held()).isNull()
        assertThat(rig.aaps.validExtended).isEmpty()
    }

    private companion object {

        const val FILE = "ypso_extended_start_record_plugin_test.db"

        /** The start returns no sooner than this after its write. */
        const val START_RETURNS_MILLIS = 1_500L

        /** The state byte of the slow block in the bolus status, and two of its values. */
        const val SLOW_STATE = 13
        const val IDLE = 0
        const val DELIVERING = 1

        const val STOP_OR_RUN = 14
    }
}
