package org.atlas.prototype.infrastructure.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

@Dao
interface DirectoryExecutionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertIfAbsent(entity: DirectoryExecutionEntity): Long

    @Query("SELECT * FROM directory_executions WHERE executionId = :id LIMIT 1")
    fun get(id: String): DirectoryExecutionEntity?

    @Query("""
        SELECT * FROM directory_executions
        WHERE status IN ('PREPARED', 'DISPATCHED', 'UNKNOWN')
        ORDER BY rowid ASC
    """)
    fun getUnfinished(): List<DirectoryExecutionEntity>

    @Update
    fun update(entity: DirectoryExecutionEntity): Int
}
