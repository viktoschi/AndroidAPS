package app.aaps.pump.ypsopump.bolus

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import app.aaps.pump.ypsopump.history.RowKey
import app.aaps.pump.ypsopump.history.YpsoHistoryDatabase

/**
 * A standard bolus the driver recorded in AAPS under [temporaryId], the phone time it was sent at. The baseline is the
 * newest row the ledger held then: the bolus's row can only be newer. [writtenAt]: the write left the phone, null before
 * that. [sequence]: a bolus status read on the same link showed the bolus running under it.
 */
@Entity(tableName = "ypso_bolus_attempts", primaryKeys = ["serial", "temporaryId"])
internal data class BolusAttemptEntity(
    val serial: String,
    val temporaryId: Long,
    val centiUnits: Int,
    val baselineGeneration: Int,
    val baselineSequence: Long,
    val writtenAt: Long?,
    val sequence: Long?
)

internal object BolusAttemptSql {

    private const val NEWER_THAN_BASELINE =
        "(baselineGeneration < :generation OR (baselineGeneration = :generation AND baselineSequence < :rowSequence))"

    const val BY_ID = "SELECT * FROM ypso_bolus_attempts WHERE serial = :serial AND temporaryId = :temporaryId"
    const val WRITTEN = "UPDATE ypso_bolus_attempts SET writtenAt = :at WHERE serial = :serial AND temporaryId = :temporaryId"
    const val UNWRITTEN_WRITTEN = "UPDATE ypso_bolus_attempts SET writtenAt = :at WHERE serial = :serial AND writtenAt IS NULL"
    const val SEEN = "UPDATE ypso_bolus_attempts SET sequence = :sequence WHERE serial = :serial AND temporaryId = :temporaryId"
    const val DELETE = "DELETE FROM ypso_bolus_attempts WHERE serial = :serial AND temporaryId = :temporaryId"
    const val ALL = "SELECT * FROM ypso_bolus_attempts WHERE serial = :serial ORDER BY temporaryId"
    const val WITH_SEQUENCE = "SELECT * FROM ypso_bolus_attempts WHERE serial = :serial AND sequence = :rowSequence AND $NEWER_THAN_BASELINE LIMIT 1"
    const val BINDABLE =
        "SELECT * FROM ypso_bolus_attempts WHERE serial = :serial AND sequence IS NULL AND $NEWER_THAN_BASELINE " +
            "AND temporaryId BETWEEN :from AND :to AND centiUnits >= :atLeast ORDER BY temporaryId LIMIT 1"
    const val PRUNE_BEFORE = "DELETE FROM ypso_bolus_attempts WHERE serial = :serial AND temporaryId < :before"
    const val FORGET = "DELETE FROM ypso_bolus_attempts WHERE serial = :serial"
}

@Dao
internal interface BolusAttemptDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(attempt: BolusAttemptEntity): Long

    @Query(BolusAttemptSql.BY_ID)
    fun byId(serial: String, temporaryId: Long): BolusAttemptEntity?

    @Query(BolusAttemptSql.WRITTEN)
    fun written(serial: String, temporaryId: Long, at: Long): Int

    @Query(BolusAttemptSql.UNWRITTEN_WRITTEN)
    fun unwrittenWritten(serial: String, at: Long): Int

    @Query(BolusAttemptSql.SEEN)
    fun seen(serial: String, temporaryId: Long, sequence: Long): Int

    @Query(BolusAttemptSql.DELETE)
    fun delete(serial: String, temporaryId: Long): Int

    @Query(BolusAttemptSql.ALL)
    fun all(serial: String): List<BolusAttemptEntity>

    @Query(BolusAttemptSql.WITH_SEQUENCE)
    fun withSequence(serial: String, generation: Int, rowSequence: Long): BolusAttemptEntity?

    @Query(BolusAttemptSql.BINDABLE)
    fun bindable(serial: String, generation: Int, rowSequence: Long, from: Long, to: Long, atLeast: Int): BolusAttemptEntity?

    @Query(BolusAttemptSql.PRUNE_BEFORE)
    fun pruneBefore(serial: String, before: Long): Int

    @Query(BolusAttemptSql.FORGET)
    fun forget(serial: String): Int
}

/** One standard bolus this driver sent and recorded, as [BolusAttempts] keeps it. */
data class BolusAttempt(
    val serial: String,
    val temporaryId: Long,
    val centiUnits: Int,
    val baseline: RowKey,
    val writtenAt: Long?,
    val sequence: Long?
)

/**
 * The standard boluses this driver recorded in AAPS under a temporary id, until a history row binds each or shows that
 * the pump gave none. Each call is one statement. Kept per pump for [KEEP_MILLIS]; those older go, and their records
 * keep what they hold.
 */
class BolusAttempts internal constructor(database: YpsoHistoryDatabase) {

    private val dao = database.bolusAttemptDao()

    /**
     * Stored before the record and the write: a process that dies after them finds it here. False when an attempt of
     * [temporaryId] is already stored, which is left as it is.
     */
    fun sending(serial: String, temporaryId: Long, centiUnits: Int, baseline: RowKey): Boolean {
        if (dao.insert(BolusAttemptEntity(serial, temporaryId, centiUnits, baseline.generation, baseline.sequence, writtenAt = null, sequence = null)) == -1L) return false
        dao.pruneBefore(serial, temporaryId - KEEP_MILLIS)
        return true
    }

    fun written(serial: String, temporaryId: Long, at: Long) {
        dao.written(serial, temporaryId, at)
    }

    /** Each attempt not yet [written] counts as written at [at]. */
    fun unwrittenWritten(serial: String, at: Long) {
        dao.unwrittenWritten(serial, at)
    }

    fun seen(serial: String, temporaryId: Long, sequence: Long) {
        dao.seen(serial, temporaryId, sequence)
    }

    /** Bound to its row, or set to what the pump gave: AAPS's record no longer needs the temporary id. */
    fun done(serial: String, temporaryId: Long) {
        dao.delete(serial, temporaryId)
    }

    fun byId(serial: String, temporaryId: Long): BolusAttempt? = dao.byId(serial, temporaryId)?.toAttempt()

    /** Oldest first. */
    fun all(serial: String): List<BolusAttempt> = dao.all(serial).map { it.toAttempt() }

    /**
     * The attempt a standard bolus row of [key] placed at [rowTime] is the row of: the one seen under its sequence, else
     * the oldest not seen under any, of at least [atLeastCentiUnits], sent at most [ROW_BEFORE_MILLIS] after the row's
     * time and at most [ROW_AFTER_MILLIS] before it. Either way the row is newer than the attempt's baseline.
     */
    fun bindable(key: RowKey, rowTime: Long, atLeastCentiUnits: Int): BolusAttempt? =
        (dao.withSequence(key.serial, key.generation, key.sequence)
            ?: dao.bindable(key.serial, key.generation, key.sequence, rowTime - ROW_AFTER_MILLIS, rowTime + ROW_BEFORE_MILLIS, atLeastCentiUnits))
            ?.toAttempt()

    fun forget(serial: String) {
        dao.forget(serial)
    }

    private fun BolusAttemptEntity.toAttempt() =
        BolusAttempt(serial, temporaryId, centiUnits, RowKey(serial, baselineGeneration, baselineSequence), writtenAt, sequence)

    companion object {

        /** Chosen, as for temporary basals: how long after its bolus was sent a row may be placed and still be its row. */
        const val ROW_AFTER_MILLIS = 2 * 60_000L

        /** Chosen with margin: whole-second stamps and the clock read's span place a row at most a few seconds early. */
        const val ROW_BEFORE_MILLIS = 10_000L

        /** Chosen: an attempt whose row has not come in two days will not come; the record keeps what it holds. */
        const val KEEP_MILLIS = 2 * 24 * 3_600_000L
    }
}
