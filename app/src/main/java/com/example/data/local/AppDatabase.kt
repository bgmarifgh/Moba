package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        InstalledSkinEntity::class,
        BackupFileEntity::class,
        InstalledSkinFileEntity::class,
        InstallationHistoryEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun installedSkinDao(): InstalledSkinDao
    abstract fun backupDao(): BackupDao
    abstract fun historyDao(): HistoryDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `installed_skins_new` (
                        `skinId` TEXT NOT NULL,
                        `targetPackage` TEXT NOT NULL,
                        `targetAssetsPath` TEXT NOT NULL,
                        `heroId` TEXT NOT NULL,
                        `heroName` TEXT NOT NULL,
                        `skinName` TEXT NOT NULL,
                        `skinRarity` TEXT NOT NULL,
                        `skinArtworkUrl` TEXT,
                        `packageId` TEXT NOT NULL,
                        `packageVersion` TEXT NOT NULL,
                        `installedAtMillis` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `fileCount` INTEGER NOT NULL,
                        `totalInstalledBytes` INTEGER NOT NULL,
                        `includedFolders` TEXT NOT NULL,
                        PRIMARY KEY(`skinId`, `targetPackage`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `installed_skins_new` (
                        `skinId`, `targetPackage`, `targetAssetsPath`, `heroId`, `heroName`,
                        `skinName`, `skinRarity`, `skinArtworkUrl`, `packageId`, `packageVersion`,
                        `installedAtMillis`, `status`, `fileCount`, `totalInstalledBytes`, `includedFolders`
                    )
                    SELECT
                        `skinId`,
                        'com.mobiin.gp',
                        '/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets',
                        `heroId`, `heroName`, `skinName`, `skinRarity`, `skinArtworkUrl`,
                        `packageId`, `packageVersion`, `installedAtMillis`, `status`,
                        `fileCount`, `totalInstalledBytes`, `includedFolders`
                    FROM `installed_skins`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `installed_skins`")
                db.execSQL("ALTER TABLE `installed_skins_new` RENAME TO `installed_skins`")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `backup_files_new` (
                        `backupKey` TEXT NOT NULL,
                        `targetPackage` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `backupFilePath` TEXT,
                        `originalSizeBytes` INTEGER NOT NULL,
                        `originalSha256` TEXT,
                        `wasNewlyAdded` INTEGER NOT NULL,
                        `backedUpAtMillis` INTEGER NOT NULL,
                        PRIMARY KEY(`backupKey`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `backup_files_new` (
                        `backupKey`, `targetPackage`, `relativePath`, `backupFilePath`,
                        `originalSizeBytes`, `originalSha256`, `wasNewlyAdded`, `backedUpAtMillis`
                    )
                    SELECT
                        'com.mobiin.gp|' || `relativePath`,
                        'com.mobiin.gp',
                        `relativePath`, `backupFilePath`,
                        `originalSizeBytes`, `originalSha256`, `wasNewlyAdded`, `backedUpAtMillis`
                    FROM `backup_files`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `backup_files`")
                db.execSQL("ALTER TABLE `backup_files_new` RENAME TO `backup_files`")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `installed_skin_files_new` (
                        `skinId` TEXT NOT NULL,
                        `targetPackage` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `installedSizeBytes` INTEGER NOT NULL,
                        PRIMARY KEY(`skinId`, `targetPackage`, `relativePath`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `installed_skin_files_new` (
                        `skinId`, `targetPackage`, `relativePath`, `installedSizeBytes`
                    )
                    SELECT
                        `skinId`, 'com.mobiin.gp', `relativePath`, `installedSizeBytes`
                    FROM `installed_skin_files`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `installed_skin_files`")
                db.execSQL("ALTER TABLE `installed_skin_files_new` RENAME TO `installed_skin_files`")

                db.execSQL(
                    "ALTER TABLE `installation_history` ADD COLUMN `targetPackage` TEXT NOT NULL DEFAULT 'com.mobiin.gp'"
                )
            }
        }

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "bgminject_local.db"
            )
                .addMigrations(MIGRATION_1_2)
                .build()
    }
}
