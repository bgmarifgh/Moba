package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "installed_skins")
data class InstalledSkinEntity(
    @PrimaryKey val skinId: String,
    val heroId: String,
    val heroName: String,
    val skinName: String,
    val skinRarity: String,
    val skinArtworkUrl: String?,
    val packageId: String,
    val packageVersion: String,
    val installedAtMillis: Long,
    val status: String, // "ACTIVE", "PARTIAL", "RESTORED"
    val fileCount: Int,
    val totalInstalledBytes: Long,
    val includedFolders: String // comma-separated e.g. "UI,Audio,Art"
)

@Entity(tableName = "backup_files")
data class BackupFileEntity(
    @PrimaryKey val relativePath: String, // e.g. "UI/atlas.uasset"
    val backupFilePath: String?, // null if wasNewlyAdded == true
    val originalSizeBytes: Long,
    val originalSha256: String?,
    val wasNewlyAdded: Boolean,
    val backedUpAtMillis: Long
)

@Entity(
    tableName = "installed_skin_files",
    primaryKeys = ["skinId", "relativePath"]
)
data class InstalledSkinFileEntity(
    val skinId: String,
    val relativePath: String,
    val installedSizeBytes: Long
)

@Entity(tableName = "installation_history")
data class InstallationHistoryEntity(
    @PrimaryKey(autoGenerate = true) val localId: Long = 0L,
    val remoteId: String? = null,
    val heroId: String,
    val heroName: String,
    val skinId: String,
    val skinName: String,
    val packageId: String?,
    val packageVersion: String,
    val installedAtMillis: Long,
    val result: String, // "success", "failed", "cancelled", "restored"
    val errorDetails: String? = null,
    val syncedToSupabase: Boolean = false
)
