package com.example.core.model

import android.os.SystemClock
import com.example.data.remote.AdMobConfigDto
import com.example.data.remote.UnityAdsConfigDto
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
    val rewardDurationMinutes: Int = AdMobConstants.EXEMPTION_DURATION_MINUTES,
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
    val gameId: String = AdMobConstants.DEFAULT_UNITY_GAME_ID,
    val bannerAdUnitId: String = AdMobConstants.DEFAULT_UNITY_BANNER_PLACEMENT_ID,
    val interstitialAdUnitId: String = AdMobConstants.DEFAULT_UNITY_INTERSTITIAL_PLACEMENT_ID,
    val rewardedAdUnitId: String = AdMobConstants.DEFAULT_UNITY_REWARDED_PLACEMENT_ID,
    val bannerEnabled: Boolean = true,
    val interstitialEnabled: Boolean = false,
    val rewardedEnabled: Boolean = true,
    val testMode: Boolean = true,
    val isConfigValid: Boolean = true
) {
    val hasUsableGameId: Boolean
        get() = enabled && isConfigValid && gameId.isNotBlank() && gameId.all { it.isDigit() }

    val hasUsableBannerPlacement: Boolean
        get() = hasUsableGameId && bannerEnabled && bannerAdUnitId.isNotBlank()

    val hasUsableRewardedPlacement: Boolean
        get() = hasUsableGameId && rewardedEnabled && rewardedAdUnitId.isNotBlank() &&
            !rewardedAdUnitId.equals(bannerAdUnitId, ignoreCase = true)
}

data class AdMobConfig(
    val schemaVersion: Int = AdMobConstants.SUPPORTED_SCHEMA_VERSION,
    val enabled: Boolean = false,
    val environment: AdMobEnvironment = AdMobEnvironment.TEST,
    val banner: AdMobBannerConfig = AdMobBannerConfig(),
    val rewarded: AdMobRewardedConfig = AdMobRewardedConfig(),
    val activeProvider: AdProviderType = AdProviderType.ADMOB,
    val unityConfig: UnityAdsConfig = UnityAdsConfig(),
    val configVersion: Int = 1,
    val updatedAt: String? = null,
    val isConfigValid: Boolean = false,
    val source: AdMobConfigSource = AdMobConfigSource.SAFE_FALLBACK,
    val validationNote: String? = null
) {
    fun isRewardedAvailableForActiveProvider(): Boolean {
        if (!isConfigValid || !enabled) return false
        return when (activeProvider) {
            AdProviderType.ADMOB -> rewarded.hasUsableAdUnit
            AdProviderType.UNITY -> unityConfig.hasUsableRewardedPlacement
        }
    }

    fun isBannerFormatAvailableForActiveProvider(): Boolean {
        if (!isConfigValid || !enabled) return false
        return when (activeProvider) {
            AdProviderType.ADMOB -> banner.hasUsableAdUnit
            AdProviderType.UNITY -> unityConfig.hasUsableBannerPlacement
        }
    }

    fun shouldShowBanner(
        placement: AdMobPlacement,
        rewardState: AdMobRewardState,
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedMillis: Long? = null
    ): Boolean {
        if (!isBannerFormatAvailableForActiveProvider()) return false
        if (!banner.isPlacementEnabled(placement)) return false
        if (rewardState.isAdFreeActive(nowMillis, nowElapsedMillis)) return false
        return true
    }

    fun canOfferRewardedAd(
        rewardState: AdMobRewardState,
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedMillis: Long? = null
    ): Boolean {
        if (!isRewardedAvailableForActiveProvider()) return false
        if (rewardState.isAdFreeActive(nowMillis, nowElapsedMillis)) return false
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
                rewardDurationMinutes = AdMobConstants.EXEMPTION_DURATION_MINUTES,
                isValid = false
            ),
            activeProvider = AdProviderType.ADMOB,
            unityConfig = UnityAdsConfig(enabled = false, isConfigValid = false),
            isConfigValid = false,
            source = AdMobConfigSource.SAFE_FALLBACK,
            validationNote = reason
        )

        fun safeTestFallback(
            provider: AdProviderType = AdProviderType.ADMOB,
            reason: String? = null
        ): AdMobConfig = AdMobConfig(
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
                rewardDurationMinutes = AdMobConstants.EXEMPTION_DURATION_MINUTES,
                isValid = true
            ),
            activeProvider = provider,
            unityConfig = UnityAdsConfig(
                enabled = true,
                environment = "test",
                gameId = AdMobConstants.DEFAULT_UNITY_GAME_ID,
                bannerAdUnitId = AdMobConstants.DEFAULT_UNITY_BANNER_PLACEMENT_ID,
                interstitialAdUnitId = AdMobConstants.DEFAULT_UNITY_INTERSTITIAL_PLACEMENT_ID,
                rewardedAdUnitId = AdMobConstants.DEFAULT_UNITY_REWARDED_PLACEMENT_ID,
                bannerEnabled = true,
                interstitialEnabled = false,
                rewardedEnabled = true,
                testMode = true,
                isConfigValid = true
            ),
            isConfigValid = true,
            source = AdMobConfigSource.SAFE_FALLBACK,
            validationNote = reason
        )
    }
}

object AdMobConstants {
    const val SUPPORTED_SCHEMA_VERSION = 1
    const val EXEMPTION_DURATION_MINUTES = 60
    const val EXEMPTION_DURATION_MILLIS = EXEMPTION_DURATION_MINUTES.toLong() * 60_000L
    const val DEFAULT_REWARD_DURATION_MINUTES = EXEMPTION_DURATION_MINUTES

    // Official Google AdMob test IDs (NEVER mix banner & rewarded unit IDs)
    const val TEST_APP_ID = "ca-app-pub-3940256099942544~3347511713"
    const val TEST_BANNER_AD_UNIT_ID = "ca-app-pub-3940256099942544/9214589741"
    const val TEST_REWARDED_AD_UNIT_ID = "ca-app-pub-3940256099942544/5224354917"

    // Default Unity Ads configuration
    const val DEFAULT_UNITY_GAME_ID = "5753281"
    const val DEFAULT_UNITY_BANNER_PLACEMENT_ID = "Banner_Android"
    const val DEFAULT_UNITY_INTERSTITIAL_PLACEMENT_ID = "Interstitial_Android"
    const val DEFAULT_UNITY_REWARDED_PLACEMENT_ID = "Rewarded_Android"

    const val MANDATORY_REWARD_MESSAGE =
        "Watch a short advertisement to support BGMInject and unlock your injection. Enjoy 1 hour without ads afterward."
}

object AdMobConfigResolver {
    private val APP_ID_REGEX = Regex("""^ca-app-pub-\d{16}~\d{10}$""")
    private val AD_UNIT_ID_REGEX = Regex("""^ca-app-pub-\d{16}/\d{10}$""")

    fun isValidAppId(raw: String?): Boolean =
        raw?.trim()?.let { APP_ID_REGEX.matches(it) } == true

    fun isValidAdUnitId(raw: String?): Boolean =
        raw?.trim()?.let { AD_UNIT_ID_REGEX.matches(it) } == true

    fun isValidUnityGameId(raw: String?): Boolean =
        raw?.trim()?.let { it.isNotBlank() && it.all(Char::isDigit) } == true

    fun resolve(
        dto: AdMobConfigDto?,
        source: AdMobConfigSource = AdMobConfigSource.REMOTE,
        activeProviderOverride: String? = null,
        unityConfigOverride: UnityAdsConfigDto? = null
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

        // Exact 60-minute ad-free exemption enforced regardless of remote typos or inflated values.
        val rewardMinutes = AdMobConstants.EXEMPTION_DURATION_MINUTES

        val resolvedProviderRaw = activeProviderOverride
            ?.takeIf { it.isNotBlank() }
            ?: dto.activeProvider
            ?: dto.adProvider
        val provider = AdProviderType.fromRaw(resolvedProviderRaw)

        val rawUnity = unityConfigOverride ?: dto.unityConfig
        val unityGameId = rawUnity?.gameId?.trim()?.takeIf { it.isNotBlank() }
            ?: AdMobConstants.DEFAULT_UNITY_GAME_ID
        val unityBannerId = rawUnity?.bannerAdUnitId?.trim()?.takeIf { it.isNotBlank() }
            ?: AdMobConstants.DEFAULT_UNITY_BANNER_PLACEMENT_ID
        val unityInterstitialId = rawUnity?.interstitialAdUnitId?.trim()?.takeIf { it.isNotBlank() }
            ?: AdMobConstants.DEFAULT_UNITY_INTERSTITIAL_PLACEMENT_ID
        val unityRewardedId = rawUnity?.rewardedAdUnitId?.trim()?.takeIf { it.isNotBlank() }
            ?: AdMobConstants.DEFAULT_UNITY_REWARDED_PLACEMENT_ID
        val unityEnv = rawUnity?.environment?.trim()?.lowercase()?.takeIf { it == "production" || it == "test" }
            ?: env.raw
        val unityTestMode = rawUnity?.testMode ?: (unityEnv == "test" || env == AdMobEnvironment.TEST)
        val unityValid = isValidUnityGameId(unityGameId) &&
            !unityRewardedId.equals(unityBannerId, ignoreCase = true)

        val unityAdsConfig = UnityAdsConfig(
            enabled = rawUnity?.enabled ?: true,
            environment = unityEnv,
            gameId = unityGameId,
            bannerAdUnitId = unityBannerId,
            interstitialAdUnitId = unityInterstitialId,
            rewardedAdUnitId = unityRewardedId,
            bannerEnabled = rawUnity?.bannerEnabled ?: true,
            interstitialEnabled = rawUnity?.interstitialEnabled ?: false,
            rewardedEnabled = rawUnity?.rewardedEnabled ?: true,
            testMode = unityTestMode,
            isConfigValid = unityValid
        )

        return when (env) {
            AdMobEnvironment.TEST -> {
                // In test mode, strictly enforce official Google test IDs so production ads can never leak
                // and banner/rewarded unit IDs can never be swapped.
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
                    configVersion = dto.configVersion ?: 1,
                    updatedAt = dto.updatedAt,
                    isConfigValid = true,
                    source = source,
                    validationNote = if (!unityValid) "invalid unity configuration" else null
                )
            }

            AdMobEnvironment.PRODUCTION -> {
                // In production mode, use backend-provided IDs directly and NEVER silently substitute test IDs.
                val bannerAppId = dto.banner?.appId?.trim().orEmpty()
                val bannerUnitId = dto.banner?.adUnitId?.trim().orEmpty()
                val rewardedAppId = dto.rewarded?.appId?.trim().orEmpty()
                val rewardedUnitId = dto.rewarded?.adUnitId?.trim().orEmpty()

                val unitsSwappedOrDuplicated = bannerUnitId.isNotBlank() &&
                    rewardedUnitId.isNotBlank() &&
                    bannerUnitId.equals(rewardedUnitId, ignoreCase = true)

                val bannerIdsValid = isValidAppId(bannerAppId) &&
                    isValidAdUnitId(bannerUnitId) &&
                    !unitsSwappedOrDuplicated
                val bannerEnabled = (dto.banner?.enabled == true) && bannerIdsValid

                val rewardedIdsValid = isValidAppId(rewardedAppId) &&
                    isValidAdUnitId(rewardedUnitId) &&
                    !unitsSwappedOrDuplicated
                val rewardedEnabled = (dto.rewarded?.enabled == true) && rewardedIdsValid

                val issues = buildList {
                    if (unitsSwappedOrDuplicated) {
                        add("banner and rewarded ad unit IDs must be distinct")
                    }
                    if (dto.banner?.enabled == true && !bannerIdsValid) {
                        add("invalid production banner IDs")
                    }
                    if (dto.rewarded?.enabled == true && !rewardedIdsValid) {
                        add("invalid production rewarded IDs")
                    }
                    if (!unityValid) {
                        add("invalid unity configuration")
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
                    configVersion = dto.configVersion ?: 1,
                    updatedAt = dto.updatedAt,
                    isConfigValid = true,
                    source = source,
                    validationNote = issues.takeIf { it.isNotEmpty() }?.joinToString("; ")
                )
            }
        }
    }
}

/**
 * Tamper-resistant 1-hour ad-free exemption state.
 * Anchors expiration to BOTH monotonic elapsedRealtime (immune to user clock changes)
 * and wall-clock time (survives device reboots, refuses to extend on backwards clock jumps).
 */
data class AdMobRewardState(
    val pendingRewardDurationMinutes: Int = 0,
    val adFreeExpiresAtMillis: Long = 0L,
    val adFreeGrantedAtMillis: Long = 0L,
    val adFreeExpiresAtElapsedMillis: Long = 0L,
    val lastSeenWallMillis: Long = 0L,
    val lastSeenElapsedMillis: Long = 0L,
    val lastGrantToken: String? = null,
    val redeemedTokens: Set<String> = emptySet(),
    val lastRewardProvider: String? = null
) {
    val hasPendingReward: Boolean
        get() = pendingRewardDurationMinutes > 0

    fun isAdFreeActive(
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedMillis: Long? = null
    ): Boolean = remainingMillis(nowMillis, nowElapsedMillis) > 0L

    fun remainingMillis(
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedMillis: Long? = null
    ): Long {
        if (adFreeExpiresAtMillis <= 0L && adFreeExpiresAtElapsedMillis <= 0L) return 0L
        return AdMobRewardEngine.computeRemainingMillis(
            state = this,
            nowWallMillis = nowMillis,
            nowElapsedMillis = nowElapsedMillis ?: safeElapsedRealtime()
        )
    }

    fun remainingMinutes(
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedMillis: Long? = null
    ): Int {
        val rem = remainingMillis(nowMillis, nowElapsedMillis)
        if (rem <= 0L) return 0
        return ceil(rem / 60_000.0).toInt().coerceAtLeast(1)
    }
}

fun safeElapsedRealtime(): Long =
    runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)

data class AdMobRewardActivationResult(
    val state: AdMobRewardState,
    val timerStarted: Boolean,
    val activatedDurationMinutes: Int = 0
)

object AdMobRewardEngine {
    const val MAX_REDEEMED_TOKENS = 50

    /**
     * Computes remaining ad-free milliseconds with clock-tampering protection:
     * - Same boot session (elapsed >= lastSeenElapsed and expiresAtElapsed > 0):
     *   uses monotonic elapsedRealtime strictly, so moving device date/time back or forward
     *   NEVER extends the 60-minute exemption.
     * - After reboot (elapsed < lastSeenElapsed or missing monotonic anchor):
     *   uses wall clock compared against max(nowWall, lastSeenWall) so rolling the clock back
     *   NEVER extends the timer. Always capped at 60 minutes.
     */
    fun computeRemainingMillis(
        state: AdMobRewardState,
        nowWallMillis: Long,
        nowElapsedMillis: Long
    ): Long {
        val hasMonotonicAnchor = state.adFreeExpiresAtElapsedMillis > 0L &&
            state.lastSeenElapsedMillis > 0L &&
            nowElapsedMillis >= state.lastSeenElapsedMillis

        val rawRemaining = if (hasMonotonicAnchor) {
            state.adFreeExpiresAtElapsedMillis - nowElapsedMillis
        } else if (state.adFreeExpiresAtMillis > 0L) {
            val safeWallNow = maxOf(nowWallMillis, state.lastSeenWallMillis)
            state.adFreeExpiresAtMillis - safeWallNow
        } else {
            0L
        }

        return rawRemaining.coerceIn(0L, AdMobConstants.EXEMPTION_DURATION_MILLIS)
    }

    /**
     * Grants an EXACT 60-minute ad-free exemption immediately upon verified rewarded completion.
     * - Rejects duplicate transaction tokens (cannot grant twice for the same reward).
     * - Refuses to reset or extend an already-active exemption.
     */
    fun grantVerifiedReward(
        current: AdMobRewardState,
        grantToken: String?,
        provider: String?,
        nowWallMillis: Long = System.currentTimeMillis(),
        nowElapsedMillis: Long = safeElapsedRealtime()
    ): Pair<AdMobRewardState, Boolean> {
        val cleanToken = grantToken?.trim()?.takeIf { it.isNotBlank() }
        if (cleanToken != null && (cleanToken == current.lastGrantToken || cleanToken in current.redeemedTokens)) {
            return current to false
        }

        val pruned = reconcileAndPrune(current, nowWallMillis, nowElapsedMillis)
        val updatedTokens = buildList {
            addAll(pruned.redeemedTokens)
            if (cleanToken != null && cleanToken !in pruned.redeemedTokens) add(cleanToken)
        }.takeLast(MAX_REDEEMED_TOKENS).toSet()

        // If already active, record token dedup but do NOT extend/reset existing timer.
        if (computeRemainingMillis(pruned, nowWallMillis, nowElapsedMillis) > 0L) {
            return pruned.copy(
                lastGrantToken = cleanToken ?: pruned.lastGrantToken,
                redeemedTokens = updatedTokens
            ) to false
        }

        val durationMs = AdMobConstants.EXEMPTION_DURATION_MILLIS
        val updated = AdMobRewardState(
            pendingRewardDurationMinutes = 0,
            adFreeExpiresAtMillis = nowWallMillis + durationMs,
            adFreeGrantedAtMillis = nowWallMillis,
            adFreeExpiresAtElapsedMillis = nowElapsedMillis + durationMs,
            lastSeenWallMillis = nowWallMillis,
            lastSeenElapsedMillis = nowElapsedMillis,
            lastGrantToken = cleanToken ?: pruned.lastGrantToken,
            redeemedTokens = updatedTokens,
            lastRewardProvider = provider
        )
        return updated to true
    }

    /**
     * Reconciles monotonic & wall clock anchors across app restarts/reboots and prunes expired state.
     * Never extends an active timer.
     */
    fun reconcileAndPrune(
        current: AdMobRewardState,
        nowWallMillis: Long = System.currentTimeMillis(),
        nowElapsedMillis: Long = safeElapsedRealtime()
    ): AdMobRewardState {
        if (current.adFreeExpiresAtMillis <= 0L && current.adFreeExpiresAtElapsedMillis <= 0L) {
            return current
        }

        val remaining = computeRemainingMillis(current, nowWallMillis, nowElapsedMillis)
        if (remaining <= 0L) {
            return current.copy(
                pendingRewardDurationMinutes = 0,
                adFreeExpiresAtMillis = 0L,
                adFreeGrantedAtMillis = 0L,
                adFreeExpiresAtElapsedMillis = 0L,
                lastSeenWallMillis = maxOf(current.lastSeenWallMillis, nowWallMillis),
                lastSeenElapsedMillis = nowElapsedMillis
            )
        }

        val rebooted = current.adFreeExpiresAtElapsedMillis <= 0L ||
            current.lastSeenElapsedMillis <= 0L ||
            nowElapsedMillis < current.lastSeenElapsedMillis

        val safeWallNow = maxOf(current.lastSeenWallMillis, nowWallMillis)
        val rebasedElapsedExpiry = if (rebooted) {
            nowElapsedMillis + remaining
        } else {
            current.adFreeExpiresAtElapsedMillis
        }

        return current.copy(
            adFreeExpiresAtElapsedMillis = rebasedElapsedExpiry,
            lastSeenWallMillis = safeWallNow,
            lastSeenElapsedMillis = nowElapsedMillis
        )
    }

    fun pruneExpired(
        current: AdMobRewardState,
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedMillis: Long? = null
    ): AdMobRewardState = reconcileAndPrune(
        current = current,
        nowWallMillis = nowMillis,
        nowElapsedMillis = nowElapsedMillis ?: safeElapsedRealtime()
    )

    fun formatDurationLabel(minutes: Int): String {
        val safe = minutes.coerceAtLeast(1)
        return when {
            safe == 60 -> "1 hour"
            safe % 60 == 0 -> "${safe / 60} hours"
            safe > 60 -> "${safe / 60}h ${safe % 60}m"
            else -> "$safe min"
        }
    }

    fun formatRemainingCountdown(remainingMillis: Long): String {
        val clamped = remainingMillis.coerceAtLeast(0L)
        if (clamped == 0L) return "0m 00s"
        val totalSeconds = ceil(clamped / 1000.0).toLong()
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return if (minutes >= 60L) {
            val hours = minutes / 60L
            val remMin = minutes % 60L
            "${hours}h ${remMin.toString().padStart(2, '0')}m"
        } else {
            "${minutes}m ${seconds.toString().padStart(2, '0')}s"
        }
    }
}

enum class RewardedAdLoadStatus {
    IDLE,
    INITIALIZING,
    LOADING,
    READY,
    SHOWING,
    UNAVAILABLE,
    ERROR
}

sealed interface InjectionAdFlowState {
    data object Idle : InjectionAdFlowState
    data object Loading : InjectionAdFlowState
    data object Showing : InjectionAdFlowState
    data object Verified : InjectionAdFlowState
    data class Failed(val message: String, val canRetry: Boolean = true) : InjectionAdFlowState
}

data class RewardedAdUiState(
    val loadStatus: RewardedAdLoadStatus = RewardedAdLoadStatus.IDLE,
    val rewardState: AdMobRewardState = AdMobRewardState(),
    val configuredDurationMinutes: Int = AdMobConstants.EXEMPTION_DURATION_MINUTES,
    val isRewardedEnabled: Boolean = false,
    val activeProvider: AdProviderType = AdProviderType.ADMOB,
    val statusMessage: String? = null,
    val injectionAdFlowState: InjectionAdFlowState = InjectionAdFlowState.Idle,
    val nowMillis: Long = System.currentTimeMillis(),
    val nowElapsedMillis: Long = safeElapsedRealtime()
) {
    val remainingMillis: Long
        get() = rewardState.remainingMillis(nowMillis, nowElapsedMillis)

    val isAdFreeActive: Boolean
        get() = remainingMillis > 0L

    val remainingMinutes: Int
        get() = rewardState.remainingMinutes(nowMillis, nowElapsedMillis)

    val countdownLabel: String
        get() = AdMobRewardEngine.formatRemainingCountdown(remainingMillis)

    val durationLabel: String
        get() = AdMobRewardEngine.formatDurationLabel(AdMobConstants.EXEMPTION_DURATION_MINUTES)
}
