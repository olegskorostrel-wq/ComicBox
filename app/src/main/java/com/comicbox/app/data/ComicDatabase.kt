package com.comicbox.app.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "comics")
data class Comic(
    @PrimaryKey val id: String,
    val title: String,
    val fileName: String,
    val isPdf: Boolean,
    val originalCount: Int,
    val pageMap: List<Int>,
    val lastPos: Int = 0,
    val addedAt: Long = System.currentTimeMillis(),
    val lastOpenedAt: Long = 0,
    val customCover: Boolean = false,
    val coverVersion: Long = 0
)

class PageMapConverter {
    @TypeConverter fun encode(value: List<Int>): String = value.joinToString(",")
    @TypeConverter fun decode(value: String): List<Int> =
        if (value.isEmpty()) emptyList() else value.split(',').map(String::toInt)
}

@Dao
interface ComicDao {
    @Query("SELECT * FROM comics ORDER BY lastOpenedAt DESC, addedAt DESC")
    fun observeAll(): Flow<List<Comic>>
    @Query("SELECT * FROM comics WHERE id = :id") suspend fun getById(id: String): Comic?
    @Upsert suspend fun upsert(comic: Comic)
    @Query("UPDATE comics SET lastPos = :position, lastOpenedAt = :opened WHERE id = :id")
    suspend fun updateProgress(id: String, position: Int, opened: Long)
    @Query("UPDATE comics SET lastOpenedAt = :opened WHERE id = :id")
    suspend fun updateOpened(id: String, opened: Long)
    @Query("UPDATE comics SET customCover = :custom, coverVersion = :version WHERE id = :id")
    suspend fun updateCover(id: String, custom: Boolean, version: Long)
    @Query("UPDATE comics SET pageMap = :pageMap, lastPos = :position, coverVersion = :version WHERE id = :id")
    suspend fun updatePages(id: String, pageMap: List<Int>, position: Int, version: Long): Int
    @Query("UPDATE comics SET originalCount = :total, pageMap = :pages WHERE id = :id AND originalCount = :previous")
    suspend fun appendPages(id: String, previous: Int, total: Int, pages: List<Int>): Int
    @Query("DELETE FROM comics WHERE id = :id") suspend fun delete(id: String)
    @Query("UPDATE comics SET title = :title WHERE id = :id")
    suspend fun rename(id: String, title: String): Int
}

@Database(entities = [Comic::class], version = 1, exportSchema = false)
@TypeConverters(PageMapConverter::class)
abstract class ComicDatabase : RoomDatabase() {
    abstract fun comics(): ComicDao
}
