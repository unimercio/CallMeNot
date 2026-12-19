package com.enrique.callguard.data

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "audit-migration-test"

    @After
    fun cleanUp() {
        context.deleteDatabase(name)
    }

    @Test
    fun upgradeKeepsHistoryAndBlacklistWithoutInventingMeasurements() = runBlocking {
        // Use the schema exported from main, including Room's original identity hash.
        val path = "/${AppDatabase::class.java.name}/1.json"
        val json = requireNotNull(AppDatabase::class.java.getResourceAsStream(path))
            .bufferedReader().use { it.readText() }
        val schema = JSONObject(json).getJSONObject("database")
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            val tables = schema.getJSONArray("entities")
            for (i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                db.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.version = schema.getInt("version")
            db.execSQL("INSERT INTO blacklist (number, reason, createdAt) VALUES ('123', 'manual', 7)")
            db.execSQL(
                "INSERT INTO screened_call_logs (id, number, timestamp, actionTaken, reason, verificationStatus) " +
                    "VALUES (42, '123', 9, 'REJECTED', 'In Blacklist Database', 2)"
            )
        }

        // Exercise the app's migration registration and Room's schema validation.
        withDatabase { db ->
            assertEquals(BlacklistItem("123", "manual", 7), db.blacklistDao().findByNumber("123"))
            val logs = db.callLogDao()
            val legacy = ScreenedCallLog(42, "123", 9, "REJECTED", "In Blacklist Database", 2)
            val migrated = logs.getRecentLogs(1).single()
            assertEquals(legacy, migrated)
            assertNull(migrated.decisionLatencyMs)
            assertNull(migrated.responseSent)
            logs.setUserVerdict(42, "UNSURE")
            assertEquals(legacy.copy(userVerdict = "UNSURE"), logs.getRecentLogs(1).single())
            logs.insert(newCall())
            assertEquals(43L, logs.getRecentLogs(1).single().id)
        }
    }

    @Test
    fun freshDatabaseRoundTripsAuditAndVerdict() = runBlocking {
        val call = newCall()
        withDatabase { db ->
            db.callLogDao().insert(call)
            db.callLogDao().setUserVerdict(1, "LEGITIMATE")
        }
        withDatabase { db ->
            assertEquals(call.copy(id = 1, userVerdict = "LEGITIMATE"), db.callLogDao().getRecentLogs(1).single())
        }
    }

    private suspend fun withDatabase(block: suspend (AppDatabase) -> Unit) {
        val db = AppDatabase.open(context, name)
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private fun newCall() = ScreenedCallLog(
        number = "456",
        timestamp = 10,
        actionTaken = "PASSED",
        reason = "No blocking rule matched",
        verificationStatus = 1,
        decisionLatencyMs = 23,
        isInContacts = true,
        responseSent = true
    )
}
