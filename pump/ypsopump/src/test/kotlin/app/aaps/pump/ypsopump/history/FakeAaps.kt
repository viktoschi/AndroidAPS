package app.aaps.pump.ypsopump.history

import app.aaps.core.data.model.BS
import app.aaps.core.data.model.EB
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.ICfg
import app.aaps.core.data.model.IDs
import app.aaps.core.data.model.TB
import app.aaps.core.data.model.TE
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.core.interfaces.pump.PumpSync
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock

/**
 * AAPS's records as [PumpSync] documents them: a record is found by its pump id, an update keeps whether it is valid,
 * a start cuts the one running before it, a stop of a temporary basal or an extended bolus is taken once per end id.
 * An extended bolus found by its pump id is found also when removed.
 * Records placed before [registeredFrom] are not taken, as for a pump registered after them, but for an extended bolus
 * still running then, which is taken from then with the part to come. After [connectNewPump] the
 * first record registers the pump under its serial, and records are taken from a minute before it and of that serial only.
 * A temporary basal or bolus recorded under a temporary id is found by it until it is given a pump id, and then by both;
 * a bolus is found by its temporary id even when removed.
 */
class FakeAaps : PumpSync {

    class Bolus(
        val serial: String, var timestamp: Long, var amount: Double, var type: BS.Type, var valid: Boolean = true, var pumpId: Long? = null, var temporaryId: Long? = null
    ) {

        override fun toString() = "Bolus($amount U $type at $timestamp, pumpId $pumpId, temporaryId $temporaryId, valid $valid)"
    }
    class Basal(
        val serial: String, var timestamp: Long, var rate: Double, var duration: Long, var absolute: Boolean, var type: PumpSync.TemporaryBasalType, var endId: Long? = null,
        var pumpId: Long? = null, var temporaryId: Long? = null, var valid: Boolean = true
    ) {

        val end: Long get() = timestamp + duration

        override fun toString() = "Basal($rate${if (absolute) " U/h" else " %"} at $timestamp for $duration ms, pumpId $pumpId, temporaryId $temporaryId, valid $valid, endId $endId)"
    }
    class Extended(val serial: String, var timestamp: Long, var amount: Double, var duration: Long, var endId: Long? = null, var valid: Boolean = true) {

        val end: Long get() = timestamp + duration
    }
    data class Event(val timestamp: Long, val type: TE.Type, val note: String?, val pumpId: Long?)

    /** By pump id, as [syncBolusWithPumpId] finds them; a record bound to its pump id is here as well. */
    val boluses = linkedMapOf<Long, Bolus>()

    /** By temporary id, as [addBolusWithTempId] made them. */
    val tempIdBoluses = linkedMapOf<Long, Bolus>()

    /** Every record, once. */
    val allBoluses: List<Bolus> @Synchronized get() = (tempIdBoluses.values + boluses.values).distinct()
    /** By pump id, as [syncTemporaryBasalWithPumpId] finds them; a record bound to its pump id is here as well. */
    val basals = linkedMapOf<Long, Basal>()

    /** By temporary id, as [addTemporaryBasalWithTempId] made them. */
    val tempIdBasals = linkedMapOf<Long, Basal>()

    /** Every record, once. */
    val allBasals: List<Basal> @Synchronized get() = (tempIdBasals.values + basals.values).distinct()

    val validBasals: List<Basal> @Synchronized get() = allBasals.filter { it.valid }

    /** The valid record running at [at], the last started of those that overlap, as AAPS's active-at query gives it. */
    @Synchronized fun basalAt(at: Long): Basal? = validBasals.filter { it.timestamp <= at && it.end > at }.maxByOrNull { it.timestamp }
    val extended = linkedMapOf<Long, Extended>()
    val validExtended: List<Extended> @Synchronized get() = extended.values.filter { it.valid }

    /** The valid extended bolus running at [at], as AAPS's active-at query gives it. */
    @Synchronized fun extendedAt(at: Long): Extended? = validExtended.filter { it.timestamp <= at && it.end > at }.maxByOrNull { it.timestamp }
    val events = mutableListOf<Event>()
    @Volatile var registeredFrom: Long? = Long.MIN_VALUE

    /** The serial the pump was registered under since the last [connectNewPump], or null for any. */
    @Volatile var registeredSerial: String? = null

    /** Each record call by its serial, and [NEW_PUMP] for each [connectNewPump], in order. */
    val journal = mutableListOf<String>()

    /** Runs after [connectNewPump] has been carried out. */
    @Volatile var afterNewPump: () -> Unit = {}
    @Volatile var now: () -> Long = System::currentTimeMillis
    @Volatile var calls = 0
    @Volatile var throwing: Exception? = null

    /** Runs before each call is carried out, as anything else on the phone could meanwhile. */
    @Volatile var beforeCall: suspend () -> Unit = {}

    /** Every record created, as kind and pump id, in order: one created twice shows here twice. */
    val created = mutableListOf<Pair<String, Long?>>()

    /** Thrown after a bolus is stored, as by a process that dies before the driver learns of it. */
    @Volatile var afterBolus: Exception? = null

    private suspend fun take(timestamp: Long, serial: String): Boolean {
        calls++
        beforeCall()
        throwing?.let { throw it }
        synchronized(journal) { journal += serial }
        val from = registeredFrom ?: (now() - REGISTERED_BACK_MILLIS).also {
            registeredFrom = it
            registeredSerial = serial
        }
        return registeredSerial.let { it == null || it == serial } && timestamp >= from
    }

    /** The user removes the bolus in AAPS. */
    @Synchronized fun remove(pumpId: Long) {
        boluses.getValue(pumpId).valid = false
    }

    val validBoluses: List<Bolus> @Synchronized get() = allBoluses.filter { it.valid }

    override suspend fun syncBolusWithPumpId(timestamp: Long, amount: PumpInsulin, type: BS.Type?, pumpId: Long, pumpType: PumpType, pumpSerial: String): Boolean {
        if (!take(timestamp, pumpSerial)) return false
        boluses[pumpId]?.let {
            it.timestamp = timestamp
            it.amount = amount.cU
            it.type = type ?: it.type
            return false
        }
        boluses[pumpId] = Bolus(pumpSerial, timestamp, amount.cU, type ?: BS.Type.NORMAL, pumpId = pumpId)
        created += "bolus" to pumpId
        afterBolus?.let { throw it }
        return true
    }

    override suspend fun addBolusWithTempId(timestamp: Long, amount: PumpInsulin, temporaryId: Long, type: BS.Type, pumpType: PumpType, pumpSerial: String): Boolean {
        if (!take(timestamp, pumpSerial)) return false
        if (tempIdBoluses.containsKey(temporaryId)) return false
        tempIdBoluses[temporaryId] = Bolus(pumpSerial, timestamp, amount.cU, type, temporaryId = temporaryId)
        created += "bolus" to null
        return true
    }

    override suspend fun syncBolusWithTempId(timestamp: Long, amount: PumpInsulin, temporaryId: Long, type: BS.Type?, pumpId: Long?, pumpType: PumpType, pumpSerial: String): Boolean {
        if (!take(timestamp, pumpSerial)) return false
        val record = tempIdBoluses[temporaryId] ?: return false
        record.timestamp = timestamp
        record.amount = amount.cU
        record.type = type ?: record.type
        record.pumpId?.let { if (it != pumpId) boluses.remove(it) }
        record.pumpId = pumpId
        pumpId?.let { boluses[it] = record }
        return true
    }

    override suspend fun syncTemporaryBasalWithPumpId(
        timestamp: Long, rate: PumpRate, duration: Long, isAbsolute: Boolean, type: PumpSync.TemporaryBasalType?, pumpId: Long, pumpType: PumpType, pumpSerial: String
    ): Boolean {
        if (!take(timestamp, pumpSerial)) return false
        require(duration > 0) { "AAPS keeps no temporary basal without a duration" }
        basals[pumpId]?.let {
            it.timestamp = timestamp
            it.rate = rate.cU
            if (it.endId == null) it.duration = duration
            it.type = type ?: it.type
            return false
        }
        basalAt(timestamp)?.takeIf { timestamp > it.timestamp }?.let {
            it.duration = timestamp - it.timestamp
            it.endId = pumpId
        }
        basals[pumpId] = Basal(pumpSerial, timestamp, rate.cU, duration, isAbsolute, type ?: PumpSync.TemporaryBasalType.NORMAL, pumpId = pumpId)
        created += "basal" to pumpId
        return true
    }

    override suspend fun syncStopTemporaryBasalWithPumpId(timestamp: Long, endPumpId: Long, pumpType: PumpType, pumpSerial: String, ignorePumpIds: Boolean): Boolean {
        if (!take(timestamp, pumpSerial)) return false
        return stopRunning(timestamp, endPumpId)
    }

    private fun stopRunning(timestamp: Long, endPumpId: Long): Boolean {
        if (allBasals.any { it.endId == endPumpId }) return false
        val running = basalAt(timestamp)?.takeIf { it.endId == null } ?: return false
        running.duration = (timestamp - running.timestamp).coerceAtLeast(1L)
        running.endId = endPumpId
        return true
    }

    override suspend fun addTemporaryBasalWithTempId(
        timestamp: Long, rate: PumpRate, duration: Long, isAbsolute: Boolean, tempId: Long, type: PumpSync.TemporaryBasalType, pumpType: PumpType, pumpSerial: String
    ): Boolean {
        if (!take(timestamp, pumpSerial)) return false
        require(duration > 0) { "AAPS keeps no temporary basal without a duration" }
        if (tempIdBasals.containsKey(tempId)) return false
        tempIdBasals[tempId] = Basal(pumpSerial, timestamp, rate.cU, duration, isAbsolute, type, temporaryId = tempId)
        created += "basal" to null
        return true
    }

    override suspend fun syncTemporaryBasalWithTempId(
        timestamp: Long, rate: PumpRate, duration: Long, isAbsolute: Boolean, temporaryId: Long, type: PumpSync.TemporaryBasalType?, pumpId: Long?, pumpType: PumpType, pumpSerial: String
    ): Boolean {
        if (!take(timestamp, pumpSerial)) return false
        require(duration > 0) { "AAPS keeps no temporary basal without a duration" }
        val record = tempIdBasals[temporaryId] ?: return false
        record.timestamp = timestamp
        record.rate = rate.cU
        record.duration = duration
        record.absolute = isAbsolute
        record.type = type ?: record.type
        record.pumpId?.let { if (it != pumpId) basals.remove(it) }
        record.pumpId = pumpId
        pumpId?.let { basals[it] = record }
        return true
    }

    override suspend fun invalidateTemporaryBasalWithTempId(temporaryId: Long): Boolean {
        calls++
        beforeCall()
        throwing?.let { throw it }
        val record = tempIdBasals[temporaryId] ?: return false
        record.valid = false
        return true
    }

    override suspend fun expectedPumpState(): PumpSync.PumpState {
        calls++
        val running = basalAt(now())
        return PumpSync.PumpState(
            temporaryBasal = running?.let {
                PumpSync.PumpState.TemporaryBasal(it.timestamp, it.duration, it.rate, it.absolute, it.type, 0L, it.pumpId, PumpType.YPSOPUMP, it.serial)
            },
            extendedBolus = null, bolus = null, profile = null, serialNumber = ""
        )
    }

    override suspend fun syncExtendedBolusWithPumpId(
        timestamp: Long, rate: PumpRate, duration: Long, isEmulatingTB: Boolean, pumpId: Long, pumpType: PumpType, pumpSerial: String
    ): Boolean {
        require(duration > 0) { "AAPS keeps no extended bolus without a duration" }
        val start = if (take(timestamp, pumpSerial)) timestamp else runningAtRegistration(timestamp, duration, pumpId, pumpSerial) ?: return false
        val length = duration - (start - timestamp)
        val amount = rate.cU * length / duration
        extended[pumpId]?.let {
            if (it.endId == null) {
                it.timestamp = start
                it.amount = amount
                it.duration = length
            }
            return false
        }
        extendedAt(start)?.takeIf { start > it.timestamp }?.let {
            it.amount *= (start - it.timestamp) / it.duration.toDouble()
            it.duration = start - it.timestamp
            it.endId = pumpId
        }
        extended[pumpId] = Extended(pumpSerial, start, amount, length)
        created += "extended" to pumpId
        return true
    }

    /** As PumpSyncImplementation takes one still running when the pump was registered: from then, with the part to come. */
    private fun runningAtRegistration(timestamp: Long, duration: Long, pumpId: Long, serial: String): Long? {
        val from = registeredFrom ?: return null
        if (registeredSerial.let { it != null && it != serial } || timestamp >= from || timestamp + duration <= from) return null
        if (extended[pumpId]?.let { it.valid && it.timestamp >= timestamp && it.timestamp < from } == true) return null
        return from
    }

    override suspend fun insertTherapyEventIfNewWithTimestamp(timestamp: Long, type: TE.Type, note: String?, pumpId: Long?, pumpType: PumpType, pumpSerial: String): Boolean {
        if (!take(timestamp, pumpSerial)) return false
        if (events.any { it.timestamp == timestamp && it.type == type }) return false
        events += Event(timestamp, type, note, pumpId)
        created += "event" to pumpId
        return true
    }

    /** The reads the importer makes, from the records above; a removed record is not among the valid ones. */
    val persistence: PersistenceLayer = mock {
        onBlocking { getBolusesFromTimeToTime(any(), any(), any()) } doSuspendableAnswer { call ->
            val (from, to) = call.arguments[0] as Long to call.arguments[1] as Long
            synchronized(this@FakeAaps) {
                allBoluses.filter { it.valid && it.timestamp in from..to }.map {
                    BS(
                        timestamp = it.timestamp, amount = it.amount, type = it.type,
                        ids = IDs(pumpType = PumpType.YPSOPUMP, pumpSerial = it.serial, pumpId = it.pumpId, temporaryId = it.temporaryId), iCfg = ICfg("test", 0L, 0L)
                    )
                }
            }
        }
        onBlocking { getTemporaryBasalsStartingFromTimeToTime(any(), any(), any()) } doSuspendableAnswer { call ->
            val (from, to) = call.arguments[0] as Long to call.arguments[1] as Long
            synchronized(this@FakeAaps) {
                validBasals.filter { it.timestamp in from..to }.map {
                    TB(
                        timestamp = it.timestamp, type = it.type.toDbType(), isAbsolute = it.absolute, rate = it.rate, duration = it.duration,
                        ids = IDs(pumpType = PumpType.YPSOPUMP, pumpSerial = it.serial, pumpId = it.pumpId, temporaryId = it.temporaryId)
                    )
                }
            }
        }
        onBlocking { getExtendedBolusesStartingFromTimeToTime(any(), any(), any()) } doSuspendableAnswer { call ->
            extendedRecords(call.arguments[0] as Long, call.arguments[1] as Long)
        }
        onBlocking { getExtendedBolusActiveAt(any()) } doSuspendableAnswer { call ->
            synchronized(this@FakeAaps) {
                extendedAt(call.arguments[0] as Long)?.let { record -> eb(extended.entries.first { it.value === record }.key, record) }
            }
        }
        onBlocking { getExtendedBolusesStartingFromTime(any(), any()) } doSuspendableAnswer { call -> extendedRecords(call.arguments[0] as Long, Long.MAX_VALUE) }
        onBlocking { invalidateExtendedBolus(any(), any(), any(), anyOrNull(), any()) } doSuspendableAnswer { call ->
            calls++
            beforeCall()
            throwing?.let { throw it }
            synchronized(this@FakeAaps) {
                PersistenceLayer.TransactionResult<EB>().also { result ->
                    val record = extended.getValue(call.arguments[0] as Long)
                    if (record.valid) {
                        record.valid = false
                        result.invalidated += EB(timestamp = record.timestamp, amount = record.amount, duration = record.duration)
                    }
                }
            }
        }
    }

    /** Valid records starting from [from] to [to]. The database id of a record is its pump id here. */
    private fun extendedRecords(from: Long, to: Long): List<EB> = synchronized(this) {
        extended.filter { (_, it) -> it.valid && it.timestamp in from..to }.map { (id, it) -> eb(id, it) }
    }

    private fun eb(id: Long, record: Extended) =
        EB(id = id, timestamp = record.timestamp, amount = record.amount, duration = record.duration, ids = IDs(pumpType = PumpType.YPSOPUMP, pumpSerial = record.serial, pumpId = id))

    /**
     * As PumpSyncImplementation: with [endRunning] the running temporary basal and extended bolus end now, and every
     * valid record that has only a temporary id is kept as a new record with that id as its pump id, the old one
     * invalidated.
     */
    @Synchronized override fun connectNewPump(endRunning: Boolean) {
        if (endRunning) {
            val at = now()
            stopRunning(at, at)
            extendedAt(at)?.takeIf { it.endId == null && extended.values.none { record -> record.endId == at } }?.let {
                it.amount *= (at - it.timestamp) / it.duration.toDouble()
                it.duration = at - it.timestamp
                it.endId = at
            }
            tempIdBasals.values.filter { it.valid && it.pumpId == null }.forEach {
                it.valid = false
                basals[it.temporaryId!!] = Basal(it.serial, it.timestamp, it.rate, it.duration, it.absolute, it.type, it.endId, pumpId = it.temporaryId)
            }
            tempIdBoluses.values.filter { it.valid && it.pumpId == null }.forEach {
                it.valid = false
                boluses[it.temporaryId!!] = Bolus(it.serial, it.timestamp, it.amount, it.type, pumpId = it.temporaryId)
            }
        }
        registeredFrom = null
        registeredSerial = null
        synchronized(journal) { journal += NEW_PUMP }
        afterNewPump()
    }

    override fun verifyPumpIdentification(type: PumpType, serialNumber: String): Boolean =
        registeredFrom != null && registeredSerial.let { it == null || it == serialNumber }

    /** Serials of the record calls made since the last [connectNewPump]. */
    fun serialsSinceNewPump(): List<String> = synchronized(journal) { journal.takeLastWhile { it != NEW_PUMP } }
    override suspend fun syncCarbsWithTimestamp(timestamp: Long, amount: Double, pumpId: Long?, pumpType: PumpType, pumpSerial: String): Boolean = unexpected()
    override suspend fun insertFingerBgIfNewWithTimestamp(timestamp: Long, glucose: Double, glucoseUnit: GlucoseUnit, note: String?, pumpId: Long?, pumpType: PumpType, pumpSerial: String): Boolean = unexpected()
    override suspend fun insertAnnouncement(error: String, pumpId: Long?, pumpType: PumpType, pumpSerial: String) = unexpected()
    override suspend fun invalidateTemporaryBasal(id: Long, sources: Sources, timestamp: Long): Boolean = unexpected()
    override suspend fun invalidateTemporaryBasalWithPumpId(pumpId: Long, pumpType: PumpType, pumpSerial: String): Boolean = unexpected()
    override suspend fun syncStopExtendedBolusWithPumpId(timestamp: Long, endPumpId: Long, pumpType: PumpType, pumpSerial: String): Boolean = unexpected()
    override suspend fun createOrUpdateTotalDailyDose(timestamp: Long, bolusAmount: Double, basalAmount: Double, totalAmount: Double, pumpId: Long?, pumpType: PumpType, pumpSerial: String): Boolean = unexpected()
    override suspend fun isProfileRunning(time: Long): Boolean = unexpected()

    private fun unexpected(): Nothing = error("the import does not make this call")

    companion object {

        const val NEW_PUMP = "connectNewPump"
        private const val REGISTERED_BACK_MILLIS = 60_000L
    }
}
