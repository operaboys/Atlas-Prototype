package org.atlas.prototype.infrastructure.persistence

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class PersistenceBoundaryTestApplication : Application()

@RunWith(RobolectricTestRunner::class)
@Config(application = PersistenceBoundaryTestApplication::class, sdk = [35])
class ExecutionDatabaseBoundaryTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val g2DatabaseName = "g2-database-boundary-disposable.db"
    private val experiment5DatabaseName = "experiment5-database-boundary-disposable.db"

    @Before
    fun cleanBefore() {
        context.deleteDatabase(g2DatabaseName)
        context.deleteDatabase(experiment5DatabaseName)
    }

    @After
    fun cleanAfter() {
        context.deleteDatabase(g2DatabaseName)
        context.deleteDatabase(experiment5DatabaseName)
    }

    @Test
    fun g2DatabaseRemainsV1AndContainsOnlyItsOriginalEntity() {
        val database = Room.databaseBuilder(
            context,
            AtlasExecutionDatabase::class.java,
            g2DatabaseName
        ).allowMainThreadQueries().build()

        try {
            val sqlite = database.openHelper.writableDatabase
            assertEquals(1, sqlite.version)
            val tables = tableNames(database)

            assertTrue(tables.contains("directory_executions"))
            assertFalse(tables.contains("experiment5_executions"))
            assertFalse(tables.contains("execution_outbox"))
        } finally {
            database.close()
        }
    }

    @Test
    fun experiment5ProjectionAndOutboxUseTheirOwnFreshV1Database() {
        val database = Room.databaseBuilder(
            context,
            Experiment5ExecutionDatabase::class.java,
            experiment5DatabaseName
        ).allowMainThreadQueries().build()

        try {
            val sqlite = database.openHelper.writableDatabase
            assertEquals(1, sqlite.version)
            val tables = tableNames(database)

            assertTrue(tables.contains("experiment5_executions"))
            assertTrue(tables.contains("execution_outbox"))
            assertFalse(tables.contains("directory_executions"))
        } finally {
            database.close()
        }
    }

    @Test
    fun g2AndExperiment5FilesAreDistinctDisposableStores() {
        val g2 = Room.databaseBuilder(
            context,
            AtlasExecutionDatabase::class.java,
            g2DatabaseName
        ).allowMainThreadQueries().build()
        val experiment5 = Room.databaseBuilder(
            context,
            Experiment5ExecutionDatabase::class.java,
            experiment5DatabaseName
        ).allowMainThreadQueries().build()

        try {
            g2.openHelper.writableDatabase
            experiment5.openHelper.writableDatabase

            assertTrue(context.getDatabasePath(g2DatabaseName).isFile)
            assertTrue(context.getDatabasePath(experiment5DatabaseName).isFile)
            assertTrue(
                context.getDatabasePath(g2DatabaseName).canonicalPath !=
                    context.getDatabasePath(experiment5DatabaseName).canonicalPath
            )
        } finally {
            g2.close()
            experiment5.close()
        }
    }

    private fun tableNames(database: androidx.room.RoomDatabase): Set<String> =
        database.openHelper.readableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = 'table'"
        ).use { cursor ->
            buildSet {
                val nameIndex = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) add(cursor.getString(nameIndex))
            }
        }
}
