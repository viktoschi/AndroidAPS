package app.aaps.pump.ypsopump.history

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.Upsert
import app.aaps.pump.ypsopump.bolus.BolusAttemptDao
import app.aaps.pump.ypsopump.bolus.BolusAttemptEntity
import app.aaps.pump.ypsopump.tempbasal.TempBasalAttemptDao
import app.aaps.pump.ypsopump.tempbasal.TempBasalAttemptEntity

/**
 * The driver's own memory of the pump's event history: every row seen, what was done with it, and where to read next;
 * and the temporary basals and boluses it sent that wait for their row.
 */
@Database(
    entities = [LedgerRowEntity::class, LedgerPumpEntity::class, TempBasalAttemptEntity::class, BolusAttemptEntity::class],
    exportSchema = true,
    version = YpsoHistoryDatabase.VERSION,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4)]
)
abstract class YpsoHistoryDatabase : RoomDatabase() {

    internal abstract fun ledgerDao(): LedgerDao

    internal abstract fun tempBasalAttemptDao(): TempBasalAttemptDao

    internal abstract fun bolusAttemptDao(): BolusAttemptDao

    companion object {

        const val VERSION = 4

        fun build(context: Context): YpsoHistoryDatabase =
            Room.databaseBuilder(context.applicationContext, YpsoHistoryDatabase::class.java, "ypsopump_history.db").build()
    }
}

/**
 * One history row of one pump, under its identity: serial, generation and sequence.
 *
 * [offsetMillis] is the phone time minus the pump wall clock in force for this row and the rows below it, so that a
 * later scan can go on placing below it. [pending] is [importable] and [revision] not yet handled, kept as a column so
 * that the rows waiting for an import are found by index. [importedType] is the type the row had when it was last
 * imported, so that a rewrite into another meaning is seen.
 */
@Entity(
    tableName = "ypso_history_rows",
    primaryKeys = ["serial", "generation", "sequence"],
    indices = [Index(value = ["serial", "pending", "generation", "sequence"])]
)
internal data class LedgerRowEntity(
    val serial: String,
    val generation: Int,
    val sequence: Long,
    val pumpSeconds: Long,
    val type: Int,
    val value1: Int,
    val value2: Int,
    val value3: Int,
    val placedAt: Long?,
    val offsetMillis: Long?,
    val importable: Boolean,
    val revision: Int,
    val handledRevision: Int?,
    val handling: RowHandling?,
    val pending: Boolean,
    val firstSeenAt: Long,
    val importedType: Int? = null
)

/** Per pump: the generation, the cursor and, while a backlog is read, where the next scan resumes. */
@Entity(tableName = "ypso_history_pumps")
internal data class LedgerPumpEntity(
    @PrimaryKey val serial: String,
    val generation: Int,
    val cursor: Long,
    @ColumnInfo(name = "resume_cursor") val resumeCursor: Long?,
    @ColumnInfo(name = "resume_head") val resumeHead: Long?,
    @ColumnInfo(name = "resume_row") val resumeRow: Long?,
    @ColumnInfo(name = "resume_index") val resumeIndex: Int?
)

internal data class LedgerRowRef(val generation: Int, val sequence: Long)

/** Every statement the ledger runs; each searches by key. */
internal object LedgerSql {

    const val PUMP = "SELECT * FROM ypso_history_pumps WHERE serial = :serial"
    const val ROW = "SELECT * FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence = :sequence"
    const val ROWS_BETWEEN =
        "SELECT * FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence BETWEEN :lowest AND :highest"
    const val ROWS_ABOVE =
        "SELECT * FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence > :above ORDER BY sequence LIMIT :limit"
    const val LOWEST_PLACING_FROM =
        "SELECT * FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence >= :lowest " +
            "AND type != ${HistoryPlacing.DAILY_TOTAL} ORDER BY sequence LIMIT 1"
    const val MARK_HANDLED =
        "UPDATE ypso_history_rows SET handledRevision = :revision, handling = :handling, pending = 0, " +
            "importedType = CASE WHEN :handling = 'IMPORTED' THEN type ELSE importedType END " +
            "WHERE serial = :serial AND generation = :generation AND sequence = :sequence AND revision = :revision AND importable = 1"
    const val PENDING = "SELECT * FROM ypso_history_rows WHERE serial = :serial AND pending = 1 ORDER BY generation, sequence LIMIT :limit"
    const val FIRST_PRUNABLE_BELOW_CURSOR =
        "SELECT generation, sequence FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence < :cursor " +
            "ORDER BY sequence DESC LIMIT 1 OFFSET :keep"
    const val FIRST_PRUNABLE_OLDER =
        "SELECT generation, sequence FROM ypso_history_rows WHERE serial = :serial AND generation < :generation " +
            "ORDER BY generation DESC, sequence DESC LIMIT 1 OFFSET :keep"
    const val PRUNE_GENERATION_FROM =
        "DELETE FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence <= :sequence AND pending = 0"
    const val PRUNE_GENERATIONS_BELOW = "DELETE FROM ypso_history_rows WHERE serial = :serial AND generation < :generation AND pending = 0"
    const val NEXT_OF_TYPE =
        "SELECT * FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence > :above AND type = :type ORDER BY sequence LIMIT 1"
    const val NEWEST_OF_TYPES =
        "SELECT * FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND type IN (:types) ORDER BY sequence DESC LIMIT 1"
    const val NEWEST = "SELECT * FROM ypso_history_rows WHERE serial = :serial AND generation = :generation ORDER BY sequence DESC LIMIT 1"
    /** Standard bolus rows without a time, and bolus-aborted rows: the import takes neither. */
    const val UNCOUNTED_BOLUS_ABOVE =
        "SELECT COUNT(*) FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence > :above " +
            "AND ((type IN (2, 19) AND placedAt IS NULL) OR type IN (29, 30, 31))"
    const val NEWEST_SEEN_BEFORE =
        "SELECT * FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND firstSeenAt < :time ORDER BY sequence DESC LIMIT 1"
    /** Square and combination bolus rows, running or finished, and bolus-aborted rows. */
    const val SLOW_ABOVE =
        "SELECT COUNT(*) FROM ypso_history_rows WHERE serial = :serial AND generation = :generation AND sequence > :above AND type IN (1, 3, 17, 18, 29, 30, 31)"
    /** Of [SLOW_ABOVE], those whose current revision is neither imported nor a finished row that gave 0 U. */
    const val UNSETTLED_SLOW_ABOVE = SLOW_ABOVE +
        " AND NOT COALESCE(handledRevision = revision AND (handling = 'IMPORTED' OR (type IN (3, 18) AND value1 = 0)), 0)"
    const val FORGET_ROWS = "DELETE FROM ypso_history_rows WHERE serial = :serial"
    const val FORGET_PUMP = "DELETE FROM ypso_history_pumps WHERE serial = :serial"
}

@Dao
internal interface LedgerDao {

    @Query(LedgerSql.PUMP)
    fun pump(serial: String): LedgerPumpEntity?

    @Upsert
    fun savePump(pump: LedgerPumpEntity)

    @Query(LedgerSql.ROW)
    fun row(serial: String, generation: Int, sequence: Long): LedgerRowEntity?

    @Query(LedgerSql.ROWS_BETWEEN)
    fun rowsBetween(serial: String, generation: Int, lowest: Long, highest: Long): List<LedgerRowEntity>

    @Query(LedgerSql.ROWS_ABOVE)
    fun rowsAbove(serial: String, generation: Int, above: Long, limit: Int): List<LedgerRowEntity>

    /** The lowest row from [lowest] up that bounds the times of the rows below it: any but a daily total. */
    @Query(LedgerSql.LOWEST_PLACING_FROM)
    fun lowestPlacingFrom(serial: String, generation: Int, lowest: Long): LedgerRowEntity?

    @Insert
    fun insert(rows: List<LedgerRowEntity>)

    @Update
    fun update(rows: List<LedgerRowEntity>)

    @Query(LedgerSql.MARK_HANDLED)
    fun markHandled(serial: String, generation: Int, sequence: Long, revision: Int, handling: RowHandling): Int

    @Query(LedgerSql.PENDING)
    fun pending(serial: String, limit: Int): List<LedgerRowEntity>

    @Query(LedgerSql.FIRST_PRUNABLE_BELOW_CURSOR)
    fun firstPrunableBelowCursor(serial: String, generation: Int, cursor: Long, keep: Int): LedgerRowRef?

    @Query(LedgerSql.FIRST_PRUNABLE_OLDER)
    fun firstPrunableOlder(serial: String, generation: Int, keep: Int): LedgerRowRef?

    @Query(LedgerSql.PRUNE_GENERATION_FROM)
    fun pruneGenerationFrom(serial: String, generation: Int, sequence: Long): Int

    @Query(LedgerSql.PRUNE_GENERATIONS_BELOW)
    fun pruneGenerationsBelow(serial: String, generation: Int): Int

    @Query(LedgerSql.NEXT_OF_TYPE)
    fun nextOfType(serial: String, generation: Int, above: Long, type: Int): LedgerRowEntity?

    @Query(LedgerSql.NEWEST_OF_TYPES)
    fun newestOfTypes(serial: String, generation: Int, types: List<Int>): LedgerRowEntity?

    @Query(LedgerSql.NEWEST)
    fun newest(serial: String, generation: Int): LedgerRowEntity?

    @Query(LedgerSql.UNCOUNTED_BOLUS_ABOVE)
    fun uncountedBolusAbove(serial: String, generation: Int, above: Long): Int

    @Query(LedgerSql.NEWEST_SEEN_BEFORE)
    fun newestSeenBefore(serial: String, generation: Int, time: Long): LedgerRowEntity?

    @Query(LedgerSql.SLOW_ABOVE)
    fun slowAbove(serial: String, generation: Int, above: Long): Int

    @Query(LedgerSql.UNSETTLED_SLOW_ABOVE)
    fun unsettledSlowAbove(serial: String, generation: Int, above: Long): Int

    @Query(LedgerSql.FORGET_ROWS)
    fun forgetRows(serial: String): Int

    @Query(LedgerSql.FORGET_PUMP)
    fun forgetPump(serial: String): Int

    /** Reads every row of [serial]: for tests only. */
    @Query("SELECT COUNT(*) FROM ypso_history_rows WHERE serial = :serial")
    fun count(serial: String): Int
}
