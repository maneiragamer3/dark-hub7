package com.operax.browser.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "bookmarks")
data class BookmarkEntity(
    @PrimaryKey val id: String,
    val title: String,
    val url: String,
    val createdAt: Long
)

@Entity(tableName = "history")
data class HistoryEntity(
    @PrimaryKey val id: String,
    val title: String,
    val url: String,
    val visitedAt: Long
)

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val id: String,
    val filename: String,
    val url: String,
    val mimeType: String,
    val sizeBytes: Long,
    val status: String,
    val createdAt: Long
)

@Entity(tableName = "site_permissions")
data class SitePermissionEntity(
    @PrimaryKey val originAndPermission: String,
    val origin: String,
    val permission: String,
    val granted: Boolean,
    val updatedAt: Long
)

@Entity(tableName = "bridge_config")
data class BridgeConfigEntity(
    @PrimaryKey val id: String = "default",
    val hubBaseUrl: String,
    val pairingToken: String,
    val autoReconnect: Boolean
)

@Dao
interface OPeRaXDao {
    @Query("SELECT * FROM bookmarks ORDER BY createdAt DESC")
    fun observeBookmarks(): Flow<List<BookmarkEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(item: BookmarkEntity)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun deleteBookmark(id: String)

    @Query("SELECT * FROM history ORDER BY visitedAt DESC LIMIT 200")
    fun observeHistory(): Flow<List<HistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHistory(item: HistoryEntity)

    @Query("DELETE FROM history")
    suspend fun clearHistory()

    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun observeDownloads(): Flow<List<DownloadEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDownload(item: DownloadEntity)

    @Query("SELECT * FROM site_permissions ORDER BY updatedAt DESC")
    fun observeSitePermissions(): Flow<List<SitePermissionEntity>>

    @Query("SELECT * FROM site_permissions")
    suspend fun getAllSitePermissions(): List<SitePermissionEntity>

    @Query("SELECT * FROM site_permissions WHERE origin = :origin AND permission = :permission LIMIT 1")
    suspend fun getSitePermission(origin: String, permission: String): SitePermissionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSitePermission(entity: SitePermissionEntity)

    @Query("DELETE FROM site_permissions WHERE originAndPermission = :key")
    suspend fun deleteSitePermission(key: String)

    @Query("DELETE FROM site_permissions")
    suspend fun clearSitePermissions()

    @Query("SELECT * FROM bridge_config WHERE id = 'default' LIMIT 1")
    suspend fun getBridgeConfig(): BridgeConfigEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveBridgeConfig(config: BridgeConfigEntity)
}

@Database(
    entities = [
        BookmarkEntity::class,
        HistoryEntity::class,
        DownloadEntity::class,
        SitePermissionEntity::class,
        BridgeConfigEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class OPeRaXDatabase : RoomDatabase() {
    abstract fun dao(): OPeRaXDao

    companion object {
        @Volatile
        private var INSTANCE: OPeRaXDatabase? = null

        fun getInstance(context: Context): OPeRaXDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    OPeRaXDatabase::class.java,
                    "operax_browser.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
