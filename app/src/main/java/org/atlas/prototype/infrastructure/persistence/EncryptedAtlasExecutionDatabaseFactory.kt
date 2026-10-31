package org.atlas.prototype.infrastructure.persistence

import android.content.Context
import androidx.room.Room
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
        require(!databaseName.contains('/') && !databaseName.contains('\\\\')) {
            "Database name must be a simple app-private filename."
        }

        System.loadLibrary(SQLCIPHER_NATIVE_LIBRARY)
        val passphrase = passphraseProvider.getOrCreatePassphrase()
        val openHelperFactory = SupportOpenHelperFactory(passphrase)

        return try {
            Room.databaseBuilder(
                context.applicationContext,
                AtlasExecutionDatabase::class.java,
                databaseName
            )
                .openHelperFactory(openHelperFactory)
                .addMigrations(AtlasExecutionDatabase.MIGRATION_1_2)
                .build()
        } catch (error: Throwable) {
            passphrase.fill(0)
            throw error
        }
    }

    private const val SQLCIPHER_NATIVE_LIBRARY = "sqlcipher"
}
