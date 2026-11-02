package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/**
 * Creates an SQLCipher-backed Room database without changing the application's
 * currently active plaintext database. Callers must use a distinct database
 * filename until the verified plaintext-to-encrypted migration is implemented.
 */
object EncryptedAtlasExecutionDatabaseFactory {
    fun create(
        context: Context,
        databaseName: String,
        passphraseProvider: DatabasePassphraseProvider
    ): AtlasExecutionDatabase {
        require(databaseName.isNotBlank()) { "Database name must not be blank." }
        require(!databaseName.contains('/') && !databaseName.contains('\\')) {
            "Database name must be a simple app-private filename."
        }

        System.loadLibrary(SQLCIPHER_NATIVE_LIBRARY)
        val passphrase = passphraseProvider.getOrCreatePassphrase()
        val sqlCipherFactory = SupportOpenHelperFactory(passphrase)
        val clearingFactory = SupportSQLiteOpenHelper.Factory { configuration ->
            // Room may defer factory invocation until the first database open,
            // after databaseBuilder().build() has returned. Cover this failure
            // here rather than relying only on the outer builder try/catch.
            val delegate = try {
                sqlCipherFactory.create(configuration)
            } catch (error: Throwable) {
                passphrase.fill(0)
                throw error
            }
            object : SupportSQLiteOpenHelper {
                override val databaseName: String?
                    get() = delegate.databaseName

                override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
                    delegate.setWriteAheadLoggingEnabled(enabled)
                }

                override val writableDatabase: SupportSQLiteDatabase
                    get() = delegate.writableDatabase

                override val readableDatabase: SupportSQLiteDatabase
                    get() = delegate.readableDatabase

                override fun close() {
                    try {
                        delegate.close()
                    } finally {
                        // SQLCipher's helper retains this same array for possible reopen.
                        // Room closes this helper when its database is closed.
                        passphrase.fill(0)
                    }
                }
            }
        }

        return try {
            Room.databaseBuilder(
                context.applicationContext,
                AtlasExecutionDatabase::class.java,
                databaseName
            )
                .openHelperFactory(clearingFactory)
                .addMigrations(AtlasExecutionDatabase.MIGRATION_1_2)
                .build()
        } catch (error: Throwable) {
            // Covers builder/helper construction failures before ownership is transferred.
            passphrase.fill(0)
            throw error
        }
    }

    private const val SQLCIPHER_NATIVE_LIBRARY = "sqlcipher"
}
