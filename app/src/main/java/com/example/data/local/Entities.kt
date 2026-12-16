package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.core.model.GameTarget

@Entity(
    tableName = "installed_skins",
    primaryKeys = ["skinId", "targetPackage"]
)
data class InstalledSkinEntity(
    val skinId: String,
    val targetPackage: String = GameTarget.MOBA.packageName,
    val targetAssetsPath: String = GameTarget.MOBA.fixedAssetsPath.orEmpty(),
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
    val includedFolders: String // comma-separated e.g. "Art,AstClnPacl"
)

@Entity(tableName = "backup_files")
data class BackupFileEntity(
    @PrimaryKey val backupKey: String, // "${targetPackage}|${relativePath}"
    val targetPackage: String = GameTarget.MOBA.packageName,
    val relativePath: String, // e.g. "Art/hero.uasset"
    val backupFilePath: String?, // null if wasNewlyAdded == true
    val originalSizeBytes: Long,
    val originalSha256: String?,
    val wasNewlyAdded: Boolean,
    val backedUpAtMillis: Long
) {
    companion object {
        fun buildKey(targetPackage: String, relativePath: String): String =
            "$targetPackage|$relativePath"
    }
}

@Entity(
    tableName = "installed_skin_files",
    primaryKeys = ["skinId", "targetPackage", "relativePath"]
)
data class InstalledSkinFileEntity(
    val skinId: String,
    val targetPackage: String = GameTarget.MOBA.packageName,
    val relativePath: String,
    val installedSizeBytes: Long
)

@Entity(tableName = "installation_history")
data class InstallationHistoryEntity(
    @PrimaryKey(autoGenerate = true) val localId: Long = 0L,
    val remoteId: String? = null,
    val targetPackage: String = GameTarget.MOBA.packageName,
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
