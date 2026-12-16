package com.example

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.core.model.GameTarget
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageMode
import com.example.data.local.AppDatabase
import com.example.data.storage.ClassifiedStorageException
import com.example.data.storage.StorageAccessHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `app identity and package name match bgminject`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("bgminject", appName)
        assertEquals("com.bgm.inject", context.packageName)
    }

    @Test
    @Config(sdk = [36])
    fun `selected storage modes never automatically switch between Shizuku and SAF or between games`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val helper = StorageAccessHelper(
            context = context,
            shizukuClient = null
        )

        val shizukuMoba = helper.resolveStorageAccess(StorageMode.SHIZUKU, GameTarget.MOBA, null)
        assertEquals(StorageMode.SHIZUKU, shizukuMoba.activeMode)
        assertTrue(shizukuMoba is StorageAccessState.Error)
        assertEquals(GameTarget.MOBA, (shizukuMoba as StorageAccessState.Error).targetGame)

        val safMobile = helper.resolveStorageAccess(StorageMode.SAF, GameTarget.MOBILE, null)
        assertEquals(StorageMode.SAF, safMobile.activeMode)
        assertTrue(safMobile is StorageAccessState.NeedsPermission)
        assertEquals(GameTarget.MOBILE, (safMobile as StorageAccessState.NeedsPermission).targetGame)

        try {
            helper.requireTargetStorageLocked(StorageMode.SAF, null, GameTarget.MOBILE)
            fail("SAF failure must not fall back to Shizuku")
        } catch (e: ClassifiedStorageException) {
            assertEquals(StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED, e.errorCode)
        }

        val destinations = helper.evaluateAllGameDestinations(StorageMode.SHIZUKU, null)
        assertEquals(2, destinations.size)
        assertTrue(destinations.containsKey(GameTarget.MOBA))
        assertTrue(destinations.containsKey(GameTarget.MOBILE))
        assertFalse(destinations.getValue(GameTarget.MOBA).isAccessible)
        assertFalse(destinations.getValue(GameTarget.MOBILE).isAccessible)
    }

    @Test
    @Config(sdk = [36])
    fun `shizuku UserService satisfies Context and zero-arg constructors, AIDL Stub, and diagnostics`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = com.example.data.shizuku.ShizukuManager(context)

        val contractResult = manager.validateUserServiceContract()
        assertEquals(null, contractResult)

        val noArgService = com.example.data.shizuku.ShizukuFileUserService()
        val ctxService = com.example.data.shizuku.ShizukuFileUserService(context)
        assertTrue(android.os.IBinder::class.java.isInstance(noArgService))
        assertTrue(com.example.shizuku.IShizukuFileService::class.java.isInstance(ctxService))
        assertEquals(
            com.example.shizuku.IShizukuFileService.DESCRIPTOR,
            noArgService.asBinder().interfaceDescriptor
        )

        val health = noArgService.healthCheck()
        assertTrue(health.getBoolean(com.example.data.shizuku.ShizukuFileUserService.KEY_HEALTH_OK, false))
        assertEquals(
            com.example.shizuku.IShizukuFileService.DESCRIPTOR,
            health.getString(com.example.data.shizuku.ShizukuFileUserService.KEY_INTERFACE_DESCRIPTOR)
        )
        assertTrue(health.getInt(com.example.data.shizuku.ShizukuFileUserService.KEY_PID, -1) >= 0)

        manager.setSelectedTargetGame(GameTarget.MOBILE)
        assertEquals(GameTarget.MOBILE.packageName, manager.currentStatus().targetPackage)
        manager.disconnect()
        assertEquals(GameTarget.MOBILE.packageName, manager.currentStatus().targetPackage)
        assertFalse(manager.currentStatus().userServiceConnected)

        assertEquals(
            com.example.core.model.ShizukuFailureCategory.CLASS_NOT_FOUND,
            manager.validateUserServiceContract("com.example.does.NotExistService")?.first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.AIDL_IBINDER_MISMATCH,
            manager.validateUserServiceContract(String::class.java.name)?.first
        )

        assertEquals(
            com.example.core.model.ShizukuFailureCategory.PERMISSION_DENIED,
            manager.classifyBindThrowable(SecurityException("denied")).first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.BINDER_UNAVAILABLE,
            manager.classifyBindThrowable(IllegalStateException("binder haven't been received")).first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.CONSTRUCTOR_EXCEPTION,
            manager.classifyBindThrowable(NoSuchMethodException("<init>")).first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.BINDER_DISCONNECTED,
            manager.classifyBindThrowable(android.os.DeadObjectException("dead")).first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.USERSERVICE_LAUNCH_FAILURE,
            manager.classifyBindThrowable(RuntimeException("spawn failed")).first
        )

        manager.release()
    }

    @Test
    @Config(sdk = [36])
    fun `database migration 1 to 2 preserves existing records scoped to com mobiin gp`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null) // in-memory SQLite
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE installed_skins (" +
                                "skinId TEXT NOT NULL PRIMARY KEY, heroId TEXT NOT NULL, heroName TEXT NOT NULL, " +
                                "skinName TEXT NOT NULL, skinRarity TEXT NOT NULL, skinArtworkUrl TEXT, " +
                                "packageId TEXT NOT NULL, packageVersion TEXT NOT NULL, installedAtMillis INTEGER NOT NULL, " +
                                "status TEXT NOT NULL, fileCount INTEGER NOT NULL, totalInstalledBytes INTEGER NOT NULL, " +
                                "includedFolders TEXT NOT NULL)"
                        )
                        db.execSQL(
                            "CREATE TABLE backup_files (" +
                                "relativePath TEXT NOT NULL PRIMARY KEY, backupFilePath TEXT, " +
                                "originalSizeBytes INTEGER NOT NULL, originalSha256 TEXT, " +
                                "wasNewlyAdded INTEGER NOT NULL, backedUpAtMillis INTEGER NOT NULL)"
                        )
                        db.execSQL(
                            "CREATE TABLE installed_skin_files (" +
                                "skinId TEXT NOT NULL, relativePath TEXT NOT NULL, installedSizeBytes INTEGER NOT NULL, " +
                                "PRIMARY KEY(skinId, relativePath))"
                        )
                        db.execSQL(
                            "CREATE TABLE installation_history (" +
                                "localId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, remoteId TEXT, " +
                                "heroId TEXT NOT NULL, heroName TEXT NOT NULL, skinId TEXT NOT NULL, " +
                                "skinName TEXT NOT NULL, packageId TEXT, packageVersion TEXT NOT NULL, " +
                                "installedAtMillis INTEGER NOT NULL, result TEXT NOT NULL, " +
                                "errorDetails TEXT, syncedToSupabase INTEGER NOT NULL)"
                        )
                        db.execSQL(
                            "INSERT INTO installed_skins VALUES (" +
                                "'skin1','hero1','Tigreal','Lightborn','Epic',NULL,'pkg1','1.0',100,'ACTIVE',1,50,'Art')"
                        )
                        db.execSQL(
                            "INSERT INTO backup_files VALUES ('Art/a.tex','/tmp/a.bak',50,'abc',0,100)"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        val db = helper.writableDatabase
        AppDatabase.MIGRATION_1_2.migrate(db)

        db.query("SELECT skinId, targetPackage FROM installed_skins").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("skin1", cursor.getString(0))
            assertEquals(GameTarget.MOBA.packageName, cursor.getString(1))
        }
        db.query("SELECT backupKey, targetPackage, relativePath FROM backup_files").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("${GameTarget.MOBA.packageName}|Art/a.tex", cursor.getString(0))
            assertEquals(GameTarget.MOBA.packageName, cursor.getString(1))
            assertEquals("Art/a.tex", cursor.getString(2))
        }
        helper.close()
    }
}
