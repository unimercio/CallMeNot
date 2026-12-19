package com.enrique.callguard.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

// ==========================================
// ROOM ENTITIES
// ==========================================

@Entity(tableName = "blacklist")
data class BlacklistItem(
    @PrimaryKey val number: String,
    val reason: String = "Blocked Spam",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "screened_call_logs")
data class ScreenedCallLog(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val number: String,
    val timestamp: Long = System.currentTimeMillis(),
    val actionTaken: String,
    val reason: String,
    val verificationStatus: Int,
    // Callback entry to response dispatch. Existing v1 rows have no timing observation.
    val decisionLatencyMs: Long? = null,
    val isInContacts: Boolean? = null,
    val bypassReason: String? = null,
    val userVerdict: String? = null, // "SPAM", "LEGITIMATE", "UNSURE"
    // True if dispatch returned, false if it threw, null for legacy rows.
    val responseSent: Boolean? = null
)

// ==========================================
// ROOM DAOS
// ==========================================

@Dao
interface BlacklistDao {
    @Query("SELECT * FROM blacklist ORDER BY createdAt DESC")
    fun getAllFlow(): Flow<List<BlacklistItem>>

    @Query("SELECT * FROM blacklist ORDER BY createdAt DESC")
    suspend fun getAll(): List<BlacklistItem>

    @Query("SELECT * FROM blacklist WHERE number = :number LIMIT 1")
    suspend fun findByNumber(number: String): BlacklistItem?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: BlacklistItem)

    @Delete
    suspend fun delete(item: BlacklistItem)

    @Query("DELETE FROM blacklist WHERE number = :number")
    suspend fun deleteByNumber(number: String)
}

@Dao
interface CallLogDao {
    @Query("SELECT * FROM screened_call_logs ORDER BY timestamp DESC")
    fun getAllLogsFlow(): Flow<List<ScreenedCallLog>>

    @Query("SELECT * FROM screened_call_logs ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentLogs(limit: Int): List<ScreenedCallLog>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: ScreenedCallLog)

    @Query("UPDATE screened_call_logs SET userVerdict = :verdict WHERE id = :id")
    suspend fun setUserVerdict(id: Long, verdict: String?)

    @Query("DELETE FROM screened_call_logs")
    suspend fun clearAll()
}

// ==========================================
// ROOM DATABASE CLASS
// ==========================================

@Database(entities = [BlacklistItem::class, ScreenedCallLog::class], version = 2, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun blacklistDao(): BlacklistDao
    abstract fun callLogDao(): CallLogDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE screened_call_logs ADD COLUMN decisionLatencyMs INTEGER")
                db.execSQL("ALTER TABLE screened_call_logs ADD COLUMN isInContacts INTEGER")
                db.execSQL("ALTER TABLE screened_call_logs ADD COLUMN bypassReason TEXT")
                db.execSQL("ALTER TABLE screened_call_logs ADD COLUMN userVerdict TEXT")
                db.execSQL("ALTER TABLE screened_call_logs ADD COLUMN responseSent INTEGER")
            }
        }

        internal fun open(context: Context, name: String): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2)
                .build()

        fun getDatabase(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: open(context, "call_guard_database").also { INSTANCE = it }
            }
    }
}
