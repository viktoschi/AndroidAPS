package app.aaps.pump.ypsopump.history

import android.content.Context
import androidx.room.Room
import app.aaps.core.interfaces.pump.emulator.EmulatedPumpState
import app.aaps.pump.ypsopump.MemorySessionStore
import app.aaps.pump.ypsopump.Rig
import app.aaps.pump.ypsopump.TestVault
import app.aaps.pump.ypsopump.bolus.BolusRecords
import app.aaps.pump.ypsopump.driver.KeyOffer
import app.aaps.pump.ypsopump.driver.RecordingAlerts
import app.aaps.pump.ypsopump.driver.YpsoPumpDriver
import app.aaps.pump.ypsopump.driver.checkOfferedKey
import app.aaps.pump.ypsopump.link.KeyCheck
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.session.YpsoSession
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneOffset

/** The alerts as the plugin would post them, in order. */
class RecordingHistoryAlerts : YpsoHistoryAlerts {

    val posted = mutableListOf<Set<HistoryProblem>>()
    var cleared = 0
    val clock = mutableListOf<Long?>()

    /** Each problem with the number of posts that newly named it. */
    fun raised(problem: HistoryProblem): Int = posted.count { problem in it }

    override fun accountingIncomplete(problems: Set<HistoryProblem>) {
        posted += problems
    }

    override fun accountingComplete() {
        cleared++
    }

    override fun pumpClockOff(minutes: Long) {
        clock += minutes
    }

    override fun pumpClockRight() {
        clock += null
    }
}

/**
 * A phone in virtual time: the driver with its own session, the ledger on a Room database in a file, and AAPS as
 * [FakeAaps]. [read] is what the command queue does: a status command, then the history command it queued.
 */
class HistoryPhone(
    val test: TestScope,
    private val context: Context,
    private val file: String,
    private val limits: ScanLimits = ScanLimits()
) {

    var radio: ScanRadio? = null
    val rig = Rig(test, wrap = { emulator -> ScanRadio(emulator).also { radio = it } })
    val store = MemorySessionStore()
    private val vault = TestVault()
    val alerts = RecordingHistoryAlerts()
    val driverAlerts = RecordingAlerts()
    val aaps = FakeAaps().also { it.now = ::now }
    private val databases = mutableListOf<YpsoHistoryDatabase>()
    var database = open()
    var ledger = YpsoHistoryLedger(database)
    var bolusRecords = BolusRecords(aaps, ledger)
    var sync = newSync()
    var driver = newDriver()

    val serial: String get() = rig.pump.serial

    fun now(): Long = Rig.PHONE_START + test.testScheduler.currentTime

    private fun open(): YpsoHistoryDatabase =
        Room.databaseBuilder(context, YpsoHistoryDatabase::class.java, file).allowMainThreadQueries().build().also { databases += it }

    private fun newSync() = YpsoHistorySync(
        ledger, YpsoHistoryImporter(aaps, aaps.persistence, ledger, PRIMING), alerts, rig.logger, ::now, { test.testScheduler.currentTime },
        afterImport = { serial, read -> bolusRecords.settle(serial, read) }
    ) { ZoneOffset.UTC }

    private fun newDriver() = YpsoPumpDriver(
        rig.transport, YpsoSession(store, vault), driverAlerts, rig.logger, StandardTestDispatcher(test.testScheduler),
        elapsed = { test.testScheduler.currentTime }, wallClock = ::now, scanLimits = limits
    )

    fun close() = databases.forEach { it.close() }

    suspend fun pair() {
        rig.bond()
        driver.start(rig.address)
        assertThat(driver.offerKey(rig.pump.key)).isEqualTo(KeyOffer.Pending)
        assertThat(connect()).isTrue()
        assertThat(driver.checkOfferedKey()).isInstanceOf(KeyCheck.Verified::class.java)
    }

    fun connect(): Boolean {
        driver.connect()
        test.advanceUntilIdle()
        return driver.isConnected
    }

    suspend fun status(): StatusRead {
        if (!driver.isConnected) connect()
        return driver.readStatus()
    }

    /** A status read, then the history command, as the queue runs them. */
    suspend fun read(): HistoryOutcome {
        assertThat(status()).isInstanceOf(StatusRead.Read::class.java)
        return driver.readHistory(serial, sync)
    }

    /** Commands until the ledger has no backlog. */
    suspend fun readAll(): List<HistoryOutcome> {
        val outcomes = mutableListOf(read())
        while (ledger.next(serial) is ScanFrom.Resume) {
            check(outcomes.size < MAX_COMMANDS) { "the backlog never ended" }
            outcomes += read()
        }
        return outcomes
    }

    /** A new process: the same session storage and database file, nothing else carried over. */
    fun restartProcess() {
        driver.stop()
        database.close()
        database = open()
        ledger = YpsoHistoryLedger(database)
        bolusRecords = BolusRecords(aaps, ledger)
        sync = newSync()
        driver = newDriver()
        driver.start(rig.address)
        bolusRecords.started(serial, now())
    }

    /** A standard bolus on the pump's menu, awaited to its end; the phone time it began. */
    suspend fun bolus(units: Double): Long {
        val at = now()
        assertThat(rig.pump.bolusOnPump(units)).isTrue()
        awaitPump { !it.bolusRunning }
        return at
    }

    suspend fun awaitPump(what: (EmulatedPumpState) -> Boolean) {
        repeat(MAX_WAITS) {
            if (what(rig.emulator.state())) return
            delay(1_000)
        }
        error("the pump never got there")
    }

    val restartSeen: Boolean get() = store.session!!.restartSeen

    /** The pump rewrites the row of [sequence] as [change] says, as seen on the wire from now on. */
    fun rewriteRow(sequence: Long, change: (HistoryRow) -> HistoryRow) {
        radio!!.rewrite = { characteristic, _, body ->
            if (characteristic != app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_VALUE) null
            else (YpsoHistory.decodeRow(body) as? YpsoDecoding.Ok)?.value?.takeIf { it.sequence == sequence }?.let { encode(change(it)) }
        }
    }

    companion object {

        const val PRIMING = "priming finished"
        const val MAX_COMMANDS = 50
        const val MAX_WAITS = 3 * 3600

        fun sequenceOf(body: ByteArray): Long = ByteBuffer.wrap(body, SEQUENCE_OFFSET, Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFF_FFFFL

        private const val SEQUENCE_OFFSET = 11

        fun encode(row: HistoryRow): ByteArray {
            val payload = ByteBuffer.allocate(YpsoHistory.ROW_SIZE - YpsoChecksum.SIZE).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(row.pumpSeconds.toInt()).put(row.type.toByte()).putShort(row.value1.toShort()).putShort(row.value2.toShort())
                .putShort(row.value3.toShort()).putInt(row.sequence.toInt()).putShort(row.ringIndex.toShort()).array()
            return YpsoChecksum.append(payload)
        }
    }
}
