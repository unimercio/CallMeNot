package com.enrique.callguard.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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

    private fun seed(schemaName: String, insert: (SQLiteDatabase) -> Unit) {
        val path = "/${AppDatabase::class.java.name}/$schemaName.json"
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
            insert(db)
        }
    }

    @Test
    fun upgradeKeepsHistoryAndBlacklistWithoutInventingMeasurements() = runBlocking {
        seed("1") { db ->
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
    fun earlyV2WithRequiredFieldsUpgrades() = runBlocking {
        // Exported from the production-ID draft at 27f76f1.
        verifyV2("2-required")
    }

    @Test
    fun nullableV2Upgrades() = runBlocking {
        verifyV2("2")
    }

    private suspend fun verifyV2(schemaName: String) {
        seed(schemaName) { db ->
            db.execSQL(
                """INSERT INTO screened_call_logs
                    (id, number, timestamp, actionTaken, reason, verificationStatus, decisionLatencyMs,
                     isInContacts, bypassReason, userVerdict, responseSent)
                   VALUES (42, '123', 9, 'PASSED', 'fallback', 0, 17, 0, 'SCREENING_DISABLED', 'UNSURE', 1)"""
            )
            if (schemaName == "2") {
                db.execSQL(
                    """INSERT INTO screened_call_logs (id, number, timestamp, actionTaken, reason, verificationStatus)
                       VALUES (21, '789', 8, 'SILENCED', 'legacy', 0)"""
                )
            }
        }
        val expected = ScreenedCallLog(42, "123", 9, "PASSED", "fallback", 0, 17, false,
            "SCREENING_DISABLED", "UNSURE", true)
        withDatabase { db ->
            assertEquals(BlacklistItem("123", "manual", 7), db.blacklistDao().findByNumber("123"))
            val logs = db.callLogDao()
            assertEquals(expected, logs.getRecentLogs(1).single())
            if (schemaName == "2") {
                assertEquals(ScreenedCallLog(21, "789", 8, "SILENCED", "legacy", 0), logs.getRecentLogs(2).last())
            }
            logs.insert(newCall().copy(decisionLatencyMs = null, responseSent = null))
        }
        withDatabase { db ->
            val rows = db.callLogDao().getRecentLogs(2)
            assertEquals(newCall().copy(id = 43, decisionLatencyMs = null, responseSent = null), rows.first())
            assertEquals(expected, rows.last())
            assertEquals(3, db.openHelper.readableDatabase.version)
        }
    }

    @Test
    fun serviceSeesSettingsChangedByAnotherRepositoryAndDropsPendingWrites() = runBlocking {
        val service = CallGuardRepository(context)
        val activity = CallGuardRepository(context)
        val logs = AppDatabase.getDatabase(context).callLogDao()
        try {
            activity.setScreeningEnabled(false)
            assertEquals(false, service.screeningEnabledNow())
            service.addCallLog(newCall())
            assertEquals(emptyList<ScreenedCallLog>(), logs.getRecentLogs(1))
            activity.setScreeningEnabled(true)
            assertEquals(true, service.screeningEnabledNow())
            service.addCallLog(newCall())
            assertEquals("456", logs.getRecentLogs(1).single().number)
        } finally {
            activity.setScreeningEnabled(true)
            logs.clearAll()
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
