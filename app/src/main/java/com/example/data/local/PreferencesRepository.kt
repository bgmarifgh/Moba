package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.model.AdMobConfig
import com.example.core.model.AdMobConfigResolver
import com.example.core.model.AdMobConfigSource
import com.example.core.model.AdMobRewardState
import com.example.core.model.GameTarget
import com.example.core.model.StorageMode
import com.example.core.model.ThemePreference
import com.example.data.remote.AdMobConfigDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "bgminject_prefs")

class PreferencesRepository(private val context: Context) {

    private val adMobJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private object Keys {
        val STORAGE_MODE = stringPreferencesKey("storage_mode")
        val SAF_TREE_URI = stringPreferencesKey("saf_tree_uri")
        val SELECTED_GAME_TARGET = stringPreferencesKey("selected_game_target")
        val THEME_PREFERENCE = stringPreferencesKey("theme_preference")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val AUTO_BACKUP = booleanPreferencesKey("auto_backup")
        val WIFI_ONLY_DOWNLOADS = booleanPreferencesKey("wifi_only_downloads")
        val ADMOB_CACHED_CONFIG_JSON = stringPreferencesKey("admob_cached_config_json")
        val ADMOB_PENDING_REWARD_MINUTES = intPreferencesKey("admob_pending_reward_minutes")
        val ADMOB_AD_FREE_EXPIRES_AT_MS = longPreferencesKey("admob_ad_free_expires_at_ms")
        val ADMOB_LAST_GRANT_TOKEN = stringPreferencesKey("admob_last_grant_token")
    }

    val storageModeFlow: Flow<StorageMode> = context.dataStore.data.map { prefs ->
        val parsed = StorageMode.fromRaw(prefs[Keys.STORAGE_MODE])
        parsed ?: if (!prefs[Keys.SAF_TREE_URI].isNullOrBlank()) StorageMode.SAF else StorageMode.SHIZUKU
    }

    val safTreeUriFlow: Flow<String?> = context.dataStore.data.map { it[Keys.SAF_TREE_URI] }

    val selectedGameTargetFlow: Flow<GameTarget> = context.dataStore.data.map { prefs ->
        GameTarget.fromRaw(prefs[Keys.SELECTED_GAME_TARGET])
    }

    val themePreferenceFlow: Flow<ThemePreference> = context.dataStore.data.map {
        ThemePreference.fromRaw(it[Keys.THEME_PREFERENCE])
    }

    val autoBackupFlow: Flow<Boolean> = context.dataStore.data.map {
        it[Keys.AUTO_BACKUP] ?: true
    }

    val wifiOnlyDownloadsFlow: Flow<Boolean> = context.dataStore.data.map {
        it[Keys.WIFI_ONLY_DOWNLOADS] ?: false
    }

    val adMobRewardStateFlow: Flow<AdMobRewardState> = context.dataStore.data.map { prefs ->
        AdMobRewardState(
            pendingRewardDurationMinutes = (prefs[Keys.ADMOB_PENDING_REWARD_MINUTES] ?: 0).coerceAtLeast(0),
            adFreeExpiresAtMillis = (prefs[Keys.ADMOB_AD_FREE_EXPIRES_AT_MS] ?: 0L).coerceAtLeast(0L),
            lastGrantToken = prefs[Keys.ADMOB_LAST_GRANT_TOKEN]
        )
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

    suspend fun setSelectedGameTarget(target: GameTarget) {
        context.dataStore.edit { it[Keys.SELECTED_GAME_TARGET] = target.raw }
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

    suspend fun setThemePreference(preference: ThemePreference) {
        context.dataStore.edit { it[Keys.THEME_PREFERENCE] = preference.raw }
    }

    suspend fun setAutoBackup(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_BACKUP] = enabled }
    }

    suspend fun setWifiOnlyDownloads(enabled: Boolean) {
        context.dataStore.edit { it[Keys.WIFI_ONLY_DOWNLOADS] = enabled }
    }

    suspend fun saveCachedAdMobConfigJson(rawJson: String) {
        context.dataStore.edit { it[Keys.ADMOB_CACHED_CONFIG_JSON] = rawJson }
    }

    suspend fun loadCachedAdMobConfig(): AdMobConfig? {
        val raw = context.dataStore.data.first()[Keys.ADMOB_CACHED_CONFIG_JSON]?.takeIf { it.isNotBlank() }
            ?: return null
        val dto = runCatching {
            adMobJson.decodeFromString(AdMobConfigDto.serializer(), raw)
        }.getOrNull() ?: return null
        val resolved = AdMobConfigResolver.resolve(dto, source = AdMobConfigSource.CACHE)
        return resolved.takeIf { it.isConfigValid }
    }

    suspend fun saveAdMobRewardState(state: AdMobRewardState) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ADMOB_PENDING_REWARD_MINUTES] = state.pendingRewardDurationMinutes.coerceAtLeast(0)
            prefs[Keys.ADMOB_AD_FREE_EXPIRES_AT_MS] = state.adFreeExpiresAtMillis.coerceAtLeast(0L)
            if (state.lastGrantToken.isNullOrBlank()) {
                prefs.remove(Keys.ADMOB_LAST_GRANT_TOKEN)
            } else {
                prefs[Keys.ADMOB_LAST_GRANT_TOKEN] = state.lastGrantToken
            }
        }
    }

    suspend fun loadAdMobRewardState(): AdMobRewardState =
        adMobRewardStateFlow.first()
}
