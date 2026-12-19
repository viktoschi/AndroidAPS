package app.aaps.pump.ypsopump.tempbasal

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import app.aaps.pump.ypsopump.history.YpsoHistoryDatabase

/**
 * A temporary basal the driver recorded in AAPS under [temporaryId] before sending it. [confirmed]: a status read on
 * the same link showed the pump running it. One that is not confirmed was never settled by its command.
 */
@Entity(tableName = "ypso_temp_basal_attempts", primaryKeys = ["serial", "temporaryId"], indices = [Index(value = ["serial", "sentAt"])])
internal data class TempBasalAttemptEntity(
    val serial: String,
    val temporaryId: Long,
    val percent: Int,
    val minutes: Int,
    val sentAt: Long,
    val confirmed: Boolean
)

internal object AttemptSql {

    const val BY_ID = "SELECT * FROM ypso_temp_basal_attempts WHERE serial = :serial AND temporaryId = :temporaryId"
    const val AT = "SELECT * FROM ypso_temp_basal_attempts WHERE serial = :serial AND sentAt = :sentAt LIMIT 1"
    const val CONFIRM = "UPDATE ypso_temp_basal_attempts SET confirmed = 1 WHERE serial = :serial AND temporaryId = :temporaryId"
    const val DELETE = "DELETE FROM ypso_temp_basal_attempts WHERE serial = :serial AND temporaryId = :temporaryId"
    const val UNSETTLED = "SELECT * FROM ypso_temp_basal_attempts WHERE serial = :serial AND confirmed = 0"
    const val BINDABLE =
        "SELECT * FROM ypso_temp_basal_attempts WHERE serial = :serial AND confirmed = 1 AND percent = :percent AND sentAt BETWEEN :from AND :to " +
            "ORDER BY sentAt LIMIT 1"
    const val PRUNE_BEFORE = "DELETE FROM ypso_temp_basal_attempts WHERE serial = :serial AND sentAt < :before"
    const val OLDEST_BEYOND = "SELECT sentAt FROM ypso_temp_basal_attempts WHERE serial = :serial ORDER BY sentAt DESC LIMIT 1 OFFSET :keep"
    const val FORGET = "DELETE FROM ypso_temp_basal_attempts WHERE serial = :serial"
}

@Dao
internal interface TempBasalAttemptDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(attempt: TempBasalAttemptEntity)

    @Query(AttemptSql.BY_ID)
    fun byId(serial: String, temporaryId: Long): TempBasalAttemptEntity?

    @Query(AttemptSql.AT)
    fun at(serial: String, sentAt: Long): TempBasalAttemptEntity?

    @Query(AttemptSql.CONFIRM)
    fun confirm(serial: String, temporaryId: Long): Int

    @Query(AttemptSql.DELETE)
    fun delete(serial: String, temporaryId: Long): Int

    @Query(AttemptSql.UNSETTLED)
    fun unsettled(serial: String): List<TempBasalAttemptEntity>

    @Query(AttemptSql.BINDABLE)
    fun bindable(serial: String, percent: Int, from: Long, to: Long): TempBasalAttemptEntity?

    @Query(AttemptSql.PRUNE_BEFORE)
    fun pruneBefore(serial: String, before: Long): Int

    @Query(AttemptSql.OLDEST_BEYOND)
    fun oldestBeyond(serial: String, keep: Int): Long?

    @Query(AttemptSql.FORGET)
    fun forget(serial: String): Int

    @Query("SELECT COUNT(*) FROM ypso_temp_basal_attempts WHERE serial = :serial")
    fun count(serial: String): Int
}

/** One temporary basal this driver sent and recorded, as [TempBasalAttempts] keeps it. */
data class TempBasalAttempt(val serial: String, val temporaryId: Long, val percent: Int, val minutes: Int, val sentAt: Long, val confirmed: Boolean)

/**
 * The temporary basals this driver recorded in AAPS under a temporary id, until the pump's history row gives each its
 * pump id. Each call is one statement. Kept per pump: those older than [KEEP_MILLIS] and beyond the newest [KEEP] go.
 */
class TempBasalAttempts internal constructor(database: YpsoHistoryDatabase) {

    private val dao = database.tempBasalAttemptDao()

    /** Stored before the record and the write: a process that dies after them finds it [unsettled]. */
    fun sending(serial: String, temporaryId: Long, percent: Int, minutes: Int, sentAt: Long) {
        dao.insert(TempBasalAttemptEntity(serial, temporaryId, percent, minutes, sentAt, confirmed = false))
        dao.pruneBefore(serial, sentAt - KEEP_MILLIS)
        dao.oldestBeyond(serial, KEEP)?.let { dao.pruneBefore(serial, it + 1) }
    }

    fun confirmed(serial: String, temporaryId: Long) {
        dao.confirm(serial, temporaryId)
    }

    /** Withdrawn, or bound to its row: AAPS's record no longer needs the temporary id. */
    fun done(serial: String, temporaryId: Long) {
        dao.delete(serial, temporaryId)
    }

    fun unsettled(serial: String): List<TempBasalAttempt> = dao.unsettled(serial).map { it.toAttempt() }

    /** The attempt whose record starts at [sentAt], the start AAPS holds for it. */
    fun at(serial: String, sentAt: Long): TempBasalAttempt? = dao.at(serial, sentAt)?.toAttempt()

    /** The oldest confirmed attempt of [percent] sent within [BIND_WINDOW_MILLIS] of a history row placed at [rowTime]. */
    fun bindable(serial: String, percent: Int, rowTime: Long): TempBasalAttempt? =
        dao.bindable(serial, percent, rowTime - BIND_WINDOW_MILLIS, rowTime + BIND_WINDOW_MILLIS)?.toAttempt()

    fun forget(serial: String) {
        dao.forget(serial)
    }

    internal fun count(serial: String): Int = dao.count(serial)

    private fun TempBasalAttemptEntity.toAttempt() = TempBasalAttempt(serial, temporaryId, percent, minutes, sentAt, confirmed)

    companion object {

        /**
         * Chosen: how far a history row's time may lie from the time its command was sent and still be its row. It
         * covers the pump's whole-second stamps, the clock reading the row is placed by, and the operation timeout
         * between the record and the write. A temporary basal of the same percent started on the pump's menu within it
         * would be taken for the driver's.
         */
        const val BIND_WINDOW_MILLIS = 2 * 60_000L

        /** Chosen: an attempt whose row has not come in two days will not come; the record keeps its temporary id. */
        const val KEEP_MILLIS = 2 * 24 * 3_600_000L

        /** Chosen: more than a day of the loop's commands at one every five minutes. */
        const val KEEP = 400
    }
}
