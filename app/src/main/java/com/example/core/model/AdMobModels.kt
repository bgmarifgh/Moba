package com.example.core.model

import com.example.data.remote.AdMobConfigDto
import kotlin.math.ceil

enum class AdMobPlacement(val id: String, val label: String) {
    HOME("home", "Home"),
    CATALOGUE("catalogue", "Catalogue"),
    HERO_DETAILS("hero_details", "Hero Details"),
    SKIN_DETAILS("skin_details", "Skin Details"),
    MY_SKINS("my_skins", "My Skins"),
    HISTORY("history", "History"),
    SETTINGS("settings", "Settings");

    companion object {
        fun fromId(raw: String): AdMobPlacement? =
            entries.firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) }
    }
}

enum class AdMobEnvironment(val raw: String, val label: String) {
    TEST("test", "Test"),
    PRODUCTION("production", "Production");

    companion object {
        fun fromRawOrNull(raw: String?): AdMobEnvironment? = when (raw?.trim()?.lowercase()) {
            "test" -> TEST
            "production" -> PRODUCTION
            else -> null
        }
    }
}

enum class AdMobConfigSource {
    REMOTE,
    CACHE,
    SAFE_FALLBACK
}

data class AdMobBannerConfig(
    val enabled: Boolean = false,
    val appId: String = "",
    val adUnitId: String = "",
    val placements: Map<AdMobPlacement, Boolean> = AdMobPlacement.entries.associateWith { false },
    val isValid: Boolean = false
) {
    val hasUsableAdUnit: Boolean
        get() = enabled && isValid &&
            AdMobConfigResolver.isValidAppId(appId) &&
            AdMobConfigResolver.isValidAdUnitId(adUnitId)

    fun isPlacementEnabled(placement: AdMobPlacement): Boolean =
        placements[placement] == true
}

data class AdMobRewardedConfig(
    val enabled: Boolean = false,
    val appId: String = "",
    val adUnitId: String = "",
    val rewardDurationMinutes: Int = AdMobConstants.DEFAULT_REWARD_DURATION_MINUTES,
    val isValid: Boolean = false
) {
    val hasUsableAdUnit: Boolean
        get() = enabled && isValid &&
            AdMobConfigResolver.isValidAppId(appId) &&
            AdMobConfigResolver.isValidAdUnitId(adUnitId)
}

enum class AdProviderType(val raw: String, val label: String) {
    ADMOB("admob", "AdMob"),
    UNITY("unity", "Unity Ads");

    companion object {
        fun fromRaw(raw: String?): AdProviderType =
            entries.firstOrNull { it.raw.equals(raw?.trim(), ignoreCase = true) } ?: ADMOB
    }
}

data class UnityAdsConfig(
    val enabled: Boolean = true,
    val environment: String = "test",
    val gameId: String = "5753281",
    val bannerAdUnitId: String = "Banner_Android",
    val interstitialAdUnitId: String = "Interstitial_Android",
    val rewardedAdUnitId: String = "Rewarded_Android",
    val testMode: Boolean = true,
    val isConfigValid: Boolean = true
) {
    val hasUsableGameId: Boolean
        get() = enabled && gameId.isNotBlank()
}

data class AdMobConfig(
    val schemaVersion: Int = AdMobConstants.SUPPORTED_SCHEMA_VERSION,
    val enabled: Boolean = false,
    val environment: AdMobEnvironment = AdMobEnvironment.TEST,
    val banner: AdMobBannerConfig = AdMobBannerConfig(),
    val rewarded: AdMobRewardedConfig = AdMobRewardedConfig(),
    val activeProvider: AdProviderType = AdProviderType.ADMOB,
    val unityConfig: UnityAdsConfig = UnityAdsConfig(),
    val isConfigValid: Boolean = false,
    val source: AdMobConfigSource = AdMobConfigSource.SAFE_FALLBACK,
    val validationNote: String? = null
) {
    fun shouldShowBanner(
        placement: AdMobPlacement,
        rewardState: AdMobRewardState,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isConfigValid || !enabled) return false
        if (!banner.hasUsableAdUnit) return false
        if (!banner.isPlacementEnabled(placement)) return false
        if (rewardState.isAdFreeActive(nowMillis)) return false
        return true
    }

    fun canOfferRewardedAd(
        rewardState: AdMobRewardState,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isConfigValid || !enabled) return false
        if (!rewarded.hasUsableAdUnit) return false
        if (rewardState.hasPendingReward) return false
        if (rewardState.isAdFreeActive(nowMillis)) return false
        return true
    }

    companion object {
        fun disabledFallback(reason: String? = null): AdMobConfig = AdMobConfig(
            schemaVersion = AdMobConstants.SUPPORTED_SCHEMA_VERSION,
            enabled = false,
            environment = AdMobEnvironment.TEST,
            banner = AdMobBannerConfig(
                enabled = false,
                appId = AdMobConstants.TEST_APP_ID,
                adUnitId = AdMobConstants.TEST_BANNER_AD_UNIT_ID,
                placements = AdMobPlacement.entries.associateWith { false },
                isValid = false
            ),
            rewarded = AdMobRewardedConfig(
                enabled = false,
                appId = AdMobConstants.TEST_APP_ID,
                adUnitId = AdMobConstants.TEST_REWARDED_AD_UNIT_ID,
                rewardDurationMinutes = AdMobConstants.DEFAULT_REWARD_DURATION_MINUTES,
                isValid = false
            ),
            isConfigValid = false,
            source = AdMobConfigSource.SAFE_FALLBACK,
            validationNote = reason
        )

        fun safeTestFallback(reason: String? = null): AdMobConfig = AdMobConfig(
            schemaVersion = AdMobConstants.SUPPORTED_SCHEMA_VERSION,
            enabled = true,
            environment = AdMobEnvironment.TEST,
            banner = AdMobBannerConfig(
                enabled = true,
                appId = AdMobConstants.TEST_APP_ID,
                adUnitId = AdMobConstants.TEST_BANNER_AD_UNIT_ID,
                placements = AdMobPlacement.entries.associateWith { true },
                isValid = true
            ),
            rewarded = AdMobRewardedConfig(
                enabled = true,
                appId = AdMobConstants.TEST_APP_ID,
                adUnitId = AdMobConstants.TEST_REWARDED_AD_UNIT_ID,
                rewardDurationMinutes = AdMobConstants.DEFAULT_REWARD_DURATION_MINUTES,
                isValid = true
            ),
            isConfigValid = true,
            source = AdMobConfigSource.SAFE_FALLBACK,
            validationNote = reason
        )
    }
}

object AdMobConstants {
    const val SUPPORTED_SCHEMA_VERSION = 1
    const val DEFAULT_REWARD_DURATION_MINUTES = 60

    // Official Google AdMob test IDs
    const val TEST_APP_ID = "ca-app-pub-3940256099942544~3347511713"
    const val TEST_BANNER_AD_UNIT_ID = "ca-app-pub-3940256099942544/9214589741"
    const val TEST_REWARDED_AD_UNIT_ID = "ca-app-pub-3940256099942544/5224354917"
}

object AdMobConfigResolver {
    private val APP_ID_REGEX = Regex("""^ca-app-pub-\d{16}~\d{10}$""")
    private val AD_UNIT_ID_REGEX = Regex("""^ca-app-pub-\d{16}/\d{10}$""")

    fun isValidAppId(raw: String?): Boolean =
        raw?.trim()?.let { APP_ID_REGEX.matches(it) } == true

    fun isValidAdUnitId(raw: String?): Boolean =
        raw?.trim()?.let { AD_UNIT_ID_REGEX.matches(it) } == true

    fun resolve(
        dto: AdMobConfigDto?,
        source: AdMobConfigSource = AdMobConfigSource.REMOTE
    ): AdMobConfig {
        if (dto == null) {
            return AdMobConfig.disabledFallback("Missing admob_config in settings response.")
        }

        if (dto.schemaVersion != AdMobConstants.SUPPORTED_SCHEMA_VERSION) {
            return AdMobConfig.disabledFallback(
                "Unsupported AdMob schema_version: ${dto.schemaVersion}."
            )
        }

        val env = AdMobEnvironment.fromRawOrNull(dto.environment)
            ?: return AdMobConfig.disabledFallback(
                "Unsupported AdMob environment: '${dto.environment}'."
            )

        val rawPlacements = dto.banner?.placements
        val placementsMap = mapOf(
            AdMobPlacement.HOME to (rawPlacements?.home == true),
            AdMobPlacement.CATALOGUE to (rawPlacements?.catalogue == true),
            AdMobPlacement.HERO_DETAILS to (rawPlacements?.heroDetails == true),
            AdMobPlacement.SKIN_DETAILS to (rawPlacements?.skinDetails == true),
            AdMobPlacement.MY_SKINS to (rawPlacements?.mySkins == true),
            AdMobPlacement.HISTORY to (rawPlacements?.history == true),
            AdMobPlacement.SETTINGS to (rawPlacements?.settings == true)
        )

        val rewardMinutes = dto.rewarded?.rewardDurationMinutes
            ?.takeIf { it > 0 }
            ?: AdMobConstants.DEFAULT_REWARD_DURATION_MINUTES

        val provider = AdProviderType.fromRaw(dto.activeProvider ?: dto.adProvider)
        val rawUnity = dto.unityConfig
        val unityAdsConfig = UnityAdsConfig(
            enabled = rawUnity?.enabled ?: true,
            environment = rawUnity?.environment ?: "test",
            gameId = rawUnity?.gameId?.trim()?.takeIf { it.isNotBlank() } ?: "5753281",
            bannerAdUnitId = rawUnity?.bannerAdUnitId?.trim()?.takeIf { it.isNotBlank() } ?: "Banner_Android",
            interstitialAdUnitId = rawUnity?.interstitialAdUnitId?.trim()?.takeIf { it.isNotBlank() } ?: "Interstitial_Android",
            rewardedAdUnitId = rawUnity?.rewardedAdUnitId?.trim()?.takeIf { it.isNotBlank() } ?: "Rewarded_Android",
            testMode = rawUnity?.testMode ?: (env == AdMobEnvironment.TEST),
            isConfigValid = true
        )

        return when (env) {
            AdMobEnvironment.TEST -> {
                // In test mode, strictly enforce official Google test IDs so production ads can never leak.
                val bannerEnabled = dto.banner?.enabled == true
                val rewardedEnabled = dto.rewarded?.enabled == true
                AdMobConfig(
                    schemaVersion = dto.schemaVersion,
                    enabled = dto.enabled,
                    environment = AdMobEnvironment.TEST,
                    banner = AdMobBannerConfig(
                        enabled = bannerEnabled,
                        appId = AdMobConstants.TEST_APP_ID,
                        adUnitId = AdMobConstants.TEST_BANNER_AD_UNIT_ID,
                        placements = placementsMap,
                        isValid = true
                    ),
                    rewarded = AdMobRewardedConfig(
                        enabled = rewardedEnabled,
                        appId = AdMobConstants.TEST_APP_ID,
                        adUnitId = AdMobConstants.TEST_REWARDED_AD_UNIT_ID,
                        rewardDurationMinutes = rewardMinutes,
                        isValid = true
                    ),
                    activeProvider = provider,
                    unityConfig = unityAdsConfig,
                    isConfigValid = true,
                    source = source,
                    validationNote = null
                )
            }

            AdMobEnvironment.PRODUCTION -> {
                // In production mode, use backend-provided IDs directly and NEVER silently substitute test IDs.
                val bannerAppId = dto.banner?.appId?.trim().orEmpty()
                val bannerUnitId = dto.banner?.adUnitId?.trim().orEmpty()
                val bannerIdsValid = isValidAppId(bannerAppId) && isValidAdUnitId(bannerUnitId)
                val bannerEnabled = (dto.banner?.enabled == true) && bannerIdsValid

                val rewardedAppId = dto.rewarded?.appId?.trim().orEmpty()
                val rewardedUnitId = dto.rewarded?.adUnitId?.trim().orEmpty()
                val rewardedIdsValid = isValidAppId(rewardedAppId) && isValidAdUnitId(rewardedUnitId)
                val rewardedEnabled = (dto.rewarded?.enabled == true) && rewardedIdsValid

                val issues = buildList {
                    if (dto.banner?.enabled == true && !bannerIdsValid) {
                        add("invalid production banner IDs")
                    }
                    if (dto.rewarded?.enabled == true && !rewardedIdsValid) {
                        add("invalid production rewarded IDs")
                    }
                }

                AdMobConfig(
                    schemaVersion = dto.schemaVersion,
                    enabled = dto.enabled,
                    environment = AdMobEnvironment.PRODUCTION,
                    banner = AdMobBannerConfig(
                        enabled = bannerEnabled,
                        appId = bannerAppId,
                        adUnitId = bannerUnitId,
                        placements = placementsMap,
                        isValid = bannerIdsValid
                    ),
                    rewarded = AdMobRewardedConfig(
                        enabled = rewardedEnabled,
                        appId = rewardedAppId,
                        adUnitId = rewardedUnitId,
                        rewardDurationMinutes = rewardMinutes,
                        isValid = rewardedIdsValid
                    ),
                    activeProvider = provider,
                    unityConfig = unityAdsConfig,
                    isConfigValid = true,
                    source = source,
                    validationNote = issues.takeIf { it.isNotEmpty() }?.joinToString("; ")
                )
            }
        }
    }
}

data class AdMobRewardState(
    val pendingRewardDurationMinutes: Int = 0,
    val adFreeExpiresAtMillis: Long = 0L,
    val lastGrantToken: String? = null
) {
    val hasPendingReward: Boolean
        get() = pendingRewardDurationMinutes > 0

    fun isAdFreeActive(nowMillis: Long = System.currentTimeMillis()): Boolean =
        adFreeExpiresAtMillis > nowMillis

    fun remainingMillis(nowMillis: Long = System.currentTimeMillis()): Long =
        (adFreeExpiresAtMillis - nowMillis).coerceAtLeast(0L)

    fun remainingMinutes(nowMillis: Long = System.currentTimeMillis()): Int {
        val rem = remainingMillis(nowMillis)
        if (rem <= 0L) return 0
        return ceil(rem / 60_000.0).toInt().coerceAtLeast(1)
    }
}

data class AdMobRewardActivationResult(
    val state: AdMobRewardState,
    val timerStarted: Boolean,
    val activatedDurationMinutes: Int = 0
)

object AdMobRewardEngine {
    /**
     * Grants a pending ad-free reward WITHOUT starting the countdown timer.
     * Deduplicates repeated reward callbacks sharing the same grantToken.
     */
    fun grantPendingReward(
        current: AdMobRewardState,
        durationMinutes: Int,
        grantToken: String?
    ): Pair<AdMobRewardState, Boolean> {
        if (!grantToken.isNullOrBlank() && grantToken == current.lastGrantToken) {
            return current to false
        }
        val safeMinutes = durationMinutes.takeIf { it > 0 }
            ?: AdMobConstants.DEFAULT_REWARD_DURATION_MINUTES
        val updated = current.copy(
            pendingRewardDurationMinutes = safeMinutes,
            lastGrantToken = grantToken ?: current.lastGrantToken
        )
        return updated to true
    }

    /**
     * Starts the ad-free countdown ONLY when the user begins their first skin injection
     * after earning a pending reward.
     */
    fun consumePendingRewardOnFirstInjection(
        current: AdMobRewardState,
        nowMillis: Long = System.currentTimeMillis()
    ): AdMobRewardActivationResult {
        if (current.pendingRewardDurationMinutes <= 0) {
            return AdMobRewardActivationResult(
                state = pruneExpired(current, nowMillis),
                timerStarted = false
            )
        }
        val durationMinutes = current.pendingRewardDurationMinutes
        val expiresAt = nowMillis + durationMinutes.toLong() * 60_000L
        return AdMobRewardActivationResult(
            state = AdMobRewardState(
                pendingRewardDurationMinutes = 0,
                adFreeExpiresAtMillis = expiresAt,
                lastGrantToken = current.lastGrantToken
            ),
            timerStarted = true,
            activatedDurationMinutes = durationMinutes
        )
    }

    fun pruneExpired(
        current: AdMobRewardState,
        nowMillis: Long = System.currentTimeMillis()
    ): AdMobRewardState {
        return if (current.adFreeExpiresAtMillis in 1L..nowMillis) {
            current.copy(adFreeExpiresAtMillis = 0L)
        } else {
            current
        }
    }

    fun formatDurationLabel(minutes: Int): String {
        val safe = minutes.coerceAtLeast(1)
        return when {
            safe == 60 -> "1 hour"
            safe % 60 == 0 -> "${safe / 60} hours"
            safe > 60 -> "${safe / 60}h ${safe % 60}m"
            else -> "$safe min"
        }
    }
}

enum class RewardedAdLoadStatus {
    IDLE,
    LOADING,
    READY,
    SHOWING,
    UNAVAILABLE,
    ERROR
}

data class RewardedAdUiState(
    val loadStatus: RewardedAdLoadStatus = RewardedAdLoadStatus.IDLE,
    val rewardState: AdMobRewardState = AdMobRewardState(),
    val configuredDurationMinutes: Int = AdMobConstants.DEFAULT_REWARD_DURATION_MINUTES,
    val isRewardedEnabled: Boolean = false,
    val statusMessage: String? = null,
    val nowMillis: Long = System.currentTimeMillis()
) {
    val isAdFreeActive: Boolean
        get() = rewardState.isAdFreeActive(nowMillis)

    val hasPendingReward: Boolean
        get() = rewardState.hasPendingReward

    val remainingMinutes: Int
        get() = rewardState.remainingMinutes(nowMillis)

    val durationLabel: String
        get() = AdMobRewardEngine.formatDurationLabel(
            if (hasPendingReward) rewardState.pendingRewardDurationMinutes else configuredDurationMinutes
        )
}
