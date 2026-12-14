package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.model.StorageMode
import com.example.core.model.ThemePreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "bgminject_prefs")

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val STORAGE_MODE = stringPreferencesKey("storage_mode")
        val SAF_TREE_URI = stringPreferencesKey("saf_tree_uri")
        val WIRELESS_ADB_HOST = stringPreferencesKey("wireless_adb_host")
        val WIRELESS_ADB_PORT = intPreferencesKey("wireless_adb_port")
        val THEME_PREFERENCE = stringPreferencesKey("theme_preference")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val AUTO_BACKUP = booleanPreferencesKey("auto_backup")
        val WIFI_ONLY_DOWNLOADS = booleanPreferencesKey("wifi_only_downloads")
    }

    val storageModeFlow: Flow<StorageMode> = context.dataStore.data.map { prefs ->
        val parsed = StorageMode.fromRaw(prefs[Keys.STORAGE_MODE])
        val base = parsed ?: if (!prefs[Keys.SAF_TREE_URI].isNullOrBlank()) StorageMode.SAF else StorageMode.SHIZUKU
        if (base == StorageMode.LOCAL_ADB && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            if (!prefs[Keys.SAF_TREE_URI].isNullOrBlank()) StorageMode.SAF else StorageMode.SHIZUKU
        } else {
            base
        }
    }

    val safTreeUriFlow: Flow<String?> = context.dataStore.data.map { it[Keys.SAF_TREE_URI] }

    val wirelessAdbHostFlow: Flow<String?> = context.dataStore.data.map { it[Keys.WIRELESS_ADB_HOST] }

    val wirelessAdbPortFlow: Flow<Int?> = context.dataStore.data.map { it[Keys.WIRELESS_ADB_PORT] }

    val themePreferenceFlow: Flow<ThemePreference> = context.dataStore.data.map {
        ThemePreference.fromRaw(it[Keys.THEME_PREFERENCE])
    }

    val autoBackupFlow: Flow<Boolean> = context.dataStore.data.map {
        it[Keys.AUTO_BACKUP] ?: true
    }

    val wifiOnlyDownloadsFlow: Flow<Boolean> = context.dataStore.data.map {
        it[Keys.WIFI_ONLY_DOWNLOADS] ?: false
    }

    suspend fun getOrCreateDeviceId(): String {
        val current = context.dataStore.data.first()[Keys.DEVICE_ID]
        if (!current.isNullOrBlank()) return current
        val created = UUID.randomUUID().toString()
        context.dataStore.edit { it[Keys.DEVICE_ID] = created }
        return created
    }

    suspend fun setStorageMode(mode: StorageMode) {
        context.dataStore.edit { it[Keys.STORAGE_MODE] = mode.raw }
    }

    suspend fun setSafTreeUri(uriString: String?) {
        context.dataStore.edit { prefs ->
            if (uriString == null) {
                prefs.remove(Keys.SAF_TREE_URI)
            } else {
                prefs[Keys.SAF_TREE_URI] = uriString
            }
        }
    }

    suspend fun setWirelessAdbEndpoint(host: String, port: Int) {
        context.dataStore.edit { prefs ->
            if (host.isBlank()) prefs.remove(Keys.WIRELESS_ADB_HOST) else prefs[Keys.WIRELESS_ADB_HOST] = host.trim()
            if (port in 1..65535) prefs[Keys.WIRELESS_ADB_PORT] = port else prefs.remove(Keys.WIRELESS_ADB_PORT)
        }
    }

    suspend fun setThemePreference(preference: ThemePreference) {
        context.dataStore.edit { it[Keys.THEME_PREFERENCE] = preference.raw }
    }

    suspend fun setAutoBackup(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_BACKUP] = enabled }
    }

    suspend fun setWifiOnlyDownloads(enabled: Boolean) {
        context.dataStore.edit { it[Keys.WIFI_ONLY_DOWNLOADS] = enabled }
    }
}
