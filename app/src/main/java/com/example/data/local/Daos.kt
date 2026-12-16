package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.core.model.GameTarget
import kotlinx.coroutines.flow.Flow

@Dao
interface InstalledSkinDao {
    @Query("SELECT * FROM installed_skins ORDER BY installedAtMillis DESC")
    fun observeAll(): Flow<List<InstalledSkinEntity>>

    @Query("SELECT * FROM installed_skins WHERE status = 'ACTIVE' ORDER BY installedAtMillis DESC")
    fun observeActive(): Flow<List<InstalledSkinEntity>>

    @Query("SELECT * FROM installed_skins WHERE skinId = :skinId AND targetPackage = :targetPackage LIMIT 1")
    suspend fun getBySkinAndPackage(skinId: String, targetPackage: String): InstalledSkinEntity?

    @Query("SELECT * FROM installed_skins WHERE skinId = :skinId LIMIT 1")
    suspend fun getBySkinId(skinId: String): InstalledSkinEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: InstalledSkinEntity)

    @Query("DELETE FROM installed_skins WHERE skinId = :skinId AND targetPackage = :targetPackage")
    suspend fun deleteBySkinAndPackage(skinId: String, targetPackage: String)

    @Query("DELETE FROM installed_skins WHERE skinId = :skinId")
    suspend fun deleteBySkinId(skinId: String)

    @Query("DELETE FROM installed_skins")
    suspend fun deleteAll()
}

@Dao
interface BackupDao {
    @Query("SELECT * FROM backup_files")
    fun observeAllBackups(): Flow<List<BackupFileEntity>>

    @Query("SELECT * FROM backup_files")
    suspend fun getAllBackups(): List<BackupFileEntity>

    @Query("SELECT * FROM backup_files WHERE backupKey = :backupKey LIMIT 1")
    suspend fun getBackupByKey(backupKey: String): BackupFileEntity?

    suspend fun getBackupByPath(
        relativePath: String,
        targetPackage: String = GameTarget.MOBA.packageName
    ): BackupFileEntity? = getBackupByKey(BackupFileEntity.buildKey(targetPackage, relativePath))

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: BackupFileEntity): Long

    @Query("DELETE FROM backup_files WHERE backupKey = :backupKey")
    suspend fun deleteBackupByKey(backupKey: String)

    suspend fun deleteBackupByPath(
        relativePath: String,
        targetPackage: String = GameTarget.MOBA.packageName
    ) = deleteBackupByKey(BackupFileEntity.buildKey(targetPackage, relativePath))

    @Query("DELETE FROM backup_files")
    suspend fun deleteAllBackups()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSkinFiles(files: List<InstalledSkinFileEntity>)

    @Query("SELECT * FROM installed_skin_files WHERE skinId = :skinId AND targetPackage = :targetPackage")
    suspend fun getFilesForSkin(
        skinId: String,
        targetPackage: String = GameTarget.MOBA.packageName
    ): List<InstalledSkinFileEntity>

    @Query("DELETE FROM installed_skin_files WHERE skinId = :skinId AND targetPackage = :targetPackage")
    suspend fun deleteFilesForSkin(
        skinId: String,
        targetPackage: String = GameTarget.MOBA.packageName
    )

    @Query(
        "SELECT COUNT(*) FROM installed_skin_files " +
            "WHERE relativePath = :relativePath AND targetPackage = :targetPackage AND skinId != :excludingSkinId"
    )
    suspend fun countOtherSkinsUsingFile(
        relativePath: String,
        excludingSkinId: String,
        targetPackage: String = GameTarget.MOBA.packageName
    ): Int

    @Query("DELETE FROM installed_skin_files")
    suspend fun deleteAllSkinFiles()
}

@Dao
interface HistoryDao {
    @Query("SELECT * FROM installation_history ORDER BY installedAtMillis DESC")
    fun observeAll(): Flow<List<InstallationHistoryEntity>>

    @Query("SELECT * FROM installation_history WHERE syncedToSupabase = 0")
    suspend fun getUnsynced(): List<InstallationHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: InstallationHistoryEntity): Long

    @Query("UPDATE installation_history SET syncedToSupabase = 1, remoteId = :remoteId WHERE localId = :localId")
    suspend fun markSynced(localId: Long, remoteId: String?)

    @Query("DELETE FROM installation_history")
    suspend fun clearAll()
}
