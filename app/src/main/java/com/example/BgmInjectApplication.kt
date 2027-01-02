package com.example

import android.app.Application
import android.os.Build
import android.os.Process
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.example.core.analytics.AnalyticsManager
import com.example.data.ads.AdMobManager
import com.example.data.ads.AdsManager
import com.example.data.ads.UnityAdsManager
import com.example.data.local.AppDatabase
import com.example.data.local.PreferencesRepository
import com.example.data.remote.BackendConfig
import com.example.data.remote.NeonApiClient
import com.example.data.repository.CatalogueRepository
import com.example.data.repository.SkinInstallationRepository
import com.example.data.shizuku.ShizukuManager
import com.example.data.storage.BackupAndInstallEngine
import com.example.data.storage.PackageDownloader
import com.example.data.storage.StorageAccessHelper
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class AppContainer(application: Application) {
    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    val database: AppDatabase = AppDatabase.create(application)
    val preferencesRepository = PreferencesRepository(application)
    val adsManager by lazy { AdsManager(application) }
    val adMobManager: AdMobManager get() = adsManager.adMobManager
    val unityAdsManager: UnityAdsManager get() = adsManager.unityAdsManager
    val shizukuManager = ShizukuManager(application)
    val storageAccessHelper = StorageAccessHelper(application, shizukuManager)

    private val apiService = NeonApiClient(okHttpClient)
    private val packageDownloader = PackageDownloader(
        okHttpClient = okHttpClient,
        cacheDownloadsDir = File(application.cacheDir, "downloads")
    )
    private val backupAndInstallEngine = BackupAndInstallEngine(
        backupRootDir = File(application.filesDir, "backups/originals"),
        backupDao = database.backupDao(),
        installedSkinDao = database.installedSkinDao(),
        availableBytesProvider = { storageAccessHelper.availableInternalBytes() },
        tempExtractRootDir = File(application.cacheDir, "extract_tmp")
    )

    val catalogueRepository = CatalogueRepository(apiService)
    val installationRepository = SkinInstallationRepository(
        context = application,
        apiService = apiService,
        storageAccessHelper = storageAccessHelper,
        packageDownloader = packageDownloader,
        backupAndInstallEngine = backupAndInstallEngine,
        preferencesRepository = preferencesRepository,
        installedSkinDao = database.installedSkinDao(),
        backupDao = database.backupDao(),
        historyDao = database.historyDao()
    )
}

class BgmInjectApplication : Application(), ImageLoaderFactory {

    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        if (isPrivilegedOrSecondaryProcess()) {
            return
        }
        BackendConfig.logDiagnosticsOnce()
        AnalyticsManager.initialize(this)
    }

    private fun isPrivilegedOrSecondaryProcess(): Boolean {
        val uid = runCatching { Process.myUid() }.getOrDefault(-1)
        if (uid == 0 || uid == 2000) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val procName = runCatching { getProcessName() }.getOrNull()
            if (!procName.isNullOrBlank() && procName != packageName) {
                return true
            }
        }
        return false
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient(container.okHttpClient)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.18)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "image_cache"))
                    .maxSizeBytes(64L * 1024L * 1024L)
                    .build()
            }
            .crossfade(200)
            .build()
    }
}
