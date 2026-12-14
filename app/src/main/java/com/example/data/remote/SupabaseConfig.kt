package com.example.data.remote

import android.util.Log
import com.example.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean

object SupabaseConfig {
    private const val TAG = "SupabaseConfig"
    private val loggedOnce = AtomicBoolean(false)

    internal fun normalizeValue(raw: String?): String {
        var cleaned = raw?.trim().orEmpty()
        if (cleaned.length >= 2 &&
            ((cleaned.startsWith("\"") && cleaned.endsWith("\"")) ||
                (cleaned.startsWith("'") && cleaned.endsWith("'")))
        ) {
            cleaned = cleaned.substring(1, cleaned.length - 1).trim()
        }
        return cleaned
    }

    data class ConfigDiagnostics(
        val url: String,
        val anonKey: String,
        val urlPresent: Boolean,
        val urlValid: Boolean,
        val urlIsPlaceholder: Boolean,
        val anonKeyPresent: Boolean,
        val anonKeyLength: Int,
        val anonKeyValid: Boolean,
        val anonKeyIsPlaceholder: Boolean,
        val isConfigured: Boolean
    ) {
        fun safeLogSummary(): String =
            "isConfigured=$isConfigured | " +
                "SUPABASE_URL(present=$urlPresent, validHttps=$urlValid, placeholder=$urlIsPlaceholder) | " +
                "SUPABASE_ANON_KEY(present=$anonKeyPresent, length=$anonKeyLength, valid=$anonKeyValid, placeholder=$anonKeyIsPlaceholder)"
    }

    internal fun evaluateValues(rawUrl: String?, rawAnonKey: String?): ConfigDiagnostics {
        val normalizedUrl = normalizeValue(rawUrl).trimEnd('/')
        val normalizedAnonKey = normalizeValue(rawAnonKey)
        val urlPresent = normalizedUrl.isNotBlank()
        val urlPlaceholder = !urlPresent || normalizedUrl.contains("your-project-ref", ignoreCase = true)
        val urlValid = urlPresent &&
            !urlPlaceholder &&
            normalizedUrl.startsWith("https://") &&
            normalizedUrl.removePrefix("https://").isNotBlank()

        val keyPresent = normalizedAnonKey.isNotBlank()
        val keyPlaceholder = !keyPresent || normalizedAnonKey.contains("your-supabase-anon-key", ignoreCase = true)
        val keyValid = keyPresent && !keyPlaceholder

        return ConfigDiagnostics(
            url = normalizedUrl,
            anonKey = normalizedAnonKey,
            urlPresent = urlPresent,
            urlValid = urlValid,
            urlIsPlaceholder = urlPlaceholder,
            anonKeyPresent = keyPresent,
            anonKeyLength = normalizedAnonKey.length,
            anonKeyValid = keyValid,
            anonKeyIsPlaceholder = keyPlaceholder,
            isConfigured = urlValid && keyValid
        )
    }

    val url: String
        get() = evaluateValues(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).url

    val anonKey: String
        get() = evaluateValues(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).anonKey

    val hasValidUrl: Boolean
        get() = evaluateValues(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).urlValid

    val hasValidAnonKey: Boolean
        get() = evaluateValues(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).anonKeyValid

    val isConfigured: Boolean
        get() = evaluateValues(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).isConfigured

    fun safeDiagnosticSummary(): String =
        evaluateValues(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).safeLogSummary()

    fun logDiagnosticsOnce() {
        if (loggedOnce.compareAndSet(false, true)) {
            val diag = evaluateValues(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
            runCatching {
                if (diag.isConfigured) {
                    Log.i(TAG, "Supabase BuildConfig check: ${diag.safeLogSummary()}")
                } else {
                    Log.w(TAG, "Supabase BuildConfig check FAILED: ${diag.safeLogSummary()}")
                }
            }
        }
    }

    fun publicAssetUrl(bucket: String, path: String?): String? {
        if (path.isNullOrBlank()) return null
        if (path.startsWith("https://") || path.startsWith("http://")) return path
        val diag = evaluateValues(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
        if (!diag.isConfigured) return null
        val cleanPath = path.trimStart('/')
        return "${diag.url}/storage/v1/object/public/$bucket/$cleanPath"
    }
}
