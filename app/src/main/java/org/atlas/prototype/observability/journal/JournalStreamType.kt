package org.atlas.prototype.observability.journal

import androidx.room.TypeConverter

enum class JournalStreamType {
    ACTION,
    EXECUTION
}

class JournalConverters {
    @TypeConverter
    fun toStoredValue(value: JournalStreamType): String = value.name

    @TypeConverter
    fun fromStoredValue(value: String): JournalStreamType = JournalStreamType.valueOf(value)
}
