package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        InstalledSkinEntity::class,
        BackupFileEntity::class,
        InstalledSkinFileEntity::class,
        InstallationHistoryEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun installedSkinDao(): InstalledSkinDao
    abstract fun backupDao(): BackupDao
    abstract fun historyDao(): HistoryDao

    companion object {
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "bgminject_local.db"
            ).build()
    }
}
