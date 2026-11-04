package org.atlas.prototype.infrastructure.persistence.migration

import net.zetetic.database.sqlcipher.SQLiteDatabase

/**
 * Restores database-header metadata that sqlcipher_export does not copy.
 *
 * Must be called on the newly exported encrypted target, after DETACH and
 * before the target is accepted or promoted. This component does not open,
 * discover, or modify Atlas's active database.
 */
internal object SqlCipherExportMetadataRestorer {
    fun restore(
        database: SQLiteDatabase,
        autoVacuum: Int,
        userVersion: Int,
        applicationId: Int
    ) {
        require(autoVacuum in 0..2) { "Unsupported auto_vacuum value" }

        // auto_vacuum changes on a populated database take effect after VACUUM.
        database.execSQL("PRAGMA auto_vacuum = $autoVacuum")
        database.execSQL("VACUUM")
        database.execSQL("PRAGMA application_id = $applicationId")
        database.execSQL("PRAGMA user_version = $userVersion")

        check(readPragmaInt(database, "auto_vacuum") == autoVacuum) {
            "Exported database auto_vacuum metadata was not restored"
        }
        check(readPragmaInt(database, "application_id") == applicationId) {
            "Exported database application_id metadata was not restored"
        }
        check(readPragmaInt(database, "user_version") == userVersion) {
            "Exported database user_version metadata was not restored"
        }
    }

    private fun readPragmaInt(database: SQLiteDatabase, name: String): Int =
        database.rawQuery("PRAGMA $name", emptyArray<String>()).use { cursor ->
            check(cursor.moveToFirst()) { "PRAGMA $name returned no row" }
            cursor.getInt(0)
        }
}
