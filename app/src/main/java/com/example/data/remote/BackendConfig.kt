package com.example.data.remote

import android.util.Log
import com.example.BuildConfig
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

object BackendConfig {
    private const val TAG = "BackendConfig"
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
        val baseUrl: String,
        val urlPresent: Boolean,
        val urlValidHttps: Boolean,
        val urlIsPlaceholder: Boolean,
        val isConfigured: Boolean
    ) {
        fun safeLogSummary(): String =
            "isConfigured=$isConfigured | " +
                "BACKEND_API_BASE_URL(present=$urlPresent, validHttps=$urlValidHttps, placeholder=$urlIsPlaceholder)"
    }

    internal fun evaluateValues(rawBaseUrl: String?): ConfigDiagnostics {
        val normalizedUrl = normalizeValue(rawBaseUrl).trimEnd('/')
        val urlPresent = normalizedUrl.isNotBlank()
        val urlPlaceholder = !urlPresent ||
            normalizedUrl.contains("your-backend-host", ignoreCase = true) ||
            normalizedUrl.contains("example.com", ignoreCase = true) ||
            normalizedUrl.contains("your-project-ref", ignoreCase = true)

        val uri = if (urlPresent) runCatching { URI(normalizedUrl) }.getOrNull() else null
        val isHttpsScheme = uri?.scheme.equals("https", ignoreCase = true)
        val hasValidHost = !uri?.host.isNullOrBlank()
        val isSupabaseHost = uri?.host?.endsWith(".supabase.co", ignoreCase = true) == true
        val urlValidHttps = urlPresent &&
            !urlPlaceholder &&
            isHttpsScheme &&
            hasValidHost &&
            !isSupabaseHost

        return ConfigDiagnostics(
            baseUrl = if (urlValidHttps) normalizedUrl else "",
            urlPresent = urlPresent,
            urlValidHttps = urlValidHttps,
            urlIsPlaceholder = urlPlaceholder,
            isConfigured = urlValidHttps
        )
    }

    val baseUrl: String
        get() = evaluateValues(BuildConfig.BACKEND_API_BASE_URL).baseUrl

    val isConfigured: Boolean
        get() = evaluateValues(BuildConfig.BACKEND_API_BASE_URL).isConfigured

    fun safeDiagnosticSummary(): String =
        evaluateValues(BuildConfig.BACKEND_API_BASE_URL).safeLogSummary()

    fun logDiagnosticsOnce() {
        if (loggedOnce.compareAndSet(false, true)) {
            val diag = evaluateValues(BuildConfig.BACKEND_API_BASE_URL)
            runCatching {
                if (diag.isConfigured) {
                    Log.i(TAG, "Backend BuildConfig check: ${diag.safeLogSummary()}")
                } else {
                    Log.w(TAG, "Backend BuildConfig check FAILED: ${diag.safeLogSummary()}")
                }
            }
        }
    }

    /**
     * Resolves a backend-delivered image/asset URL safely.
     * - Allows absolute https:// (or http:// only when not targeting Supabase Storage)
     * - Prefixes relative /api/... paths with the configured Express base URL
     * - Blocks javascript:, data:, file:, and legacy *.supabase.co Storage URLs
     */
    fun resolveAssetUrl(
        rawUrl: String?,
        apiBaseUrl: String = baseUrl
    ): String? {
        val cleaned = rawUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase()
        if (lower.startsWith("javascript:") || lower.startsWith("data:") || lower.startsWith("file:")) {
            return null
        }
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            val uri = runCatching { URI(cleaned) }.getOrNull() ?: return null
            val host = uri.host?.lowercase().orEmpty()
            if (host.endsWith(".supabase.co") || host.contains("supabase.in")) {
                return null
            }
            return cleaned
        }
        if (apiBaseUrl.isBlank()) return null
        val normalizedBase = apiBaseUrl.trimEnd('/')
        return when {
            cleaned.startsWith("/api/") -> "$normalizedBase$cleaned"
            cleaned.startsWith("/") -> null
            else -> null
        }
    }

    /**
     * Builds a fallback Express /api/assets/by-path URL for known public buckets when only a
     * relative storage path is provided (e.g., promotional banners).
     */
    fun assetByPathUrl(
        bucket: String,
        relativePath: String?,
        apiBaseUrl: String = baseUrl
    ): String? {
        val cleanPath = relativePath?.trim()?.trimStart('/').orEmpty()
        if (cleanPath.isEmpty() || cleanPath.contains("..") || cleanPath.contains('\\')) return null
        if (apiBaseUrl.isBlank()) return null
        val normalizedBase = apiBaseUrl.trimEnd('/')
        val encodedBucket = URLEncoder.encode(bucket.trim(), Charsets.UTF_8.name())
        val encodedPath = URLEncoder.encode(cleanPath, Charsets.UTF_8.name())
        return "$normalizedBase/api/assets/by-path?bucket=$encodedBucket&path=$encodedPath"
    }

    /**
     * Validates an external action URL (e.g., APK update download link) allowing HTTPS only.
     * Rejects HTTP, javascript:, data:, file:, intent:, blank values, missing hosts, and legacy Supabase hosts.
     */
    fun sanitizeStrictHttpsUrl(rawUrl: String?): String? {
        val cleaned = rawUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        val uri = runCatching { URI(cleaned) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase().orEmpty()
        if (host.isBlank() || host.endsWith(".supabase.co") || host.contains("supabase.in")) {
            return null
        }
        return cleaned
    }

    fun isStrictHttpsUrl(rawUrl: String?): Boolean =
        sanitizeStrictHttpsUrl(rawUrl) != null

    /**
     * Resolves an image URL allowing only HTTPS absolute URLs or relative `/api/...` paths
     * anchored to an HTTPS backend base URL. Rejects HTTP, unsafe schemes, and legacy Supabase hosts.
     */
    fun resolveHttpsAssetUrl(
        rawUrl: String?,
        apiBaseUrl: String = baseUrl
    ): String? {
        val cleaned = rawUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("/api/")) {
            val safeBase = sanitizeStrictHttpsUrl(apiBaseUrl) ?: return null
            return "${safeBase.trimEnd('/')}$cleaned"
        }
        return sanitizeStrictHttpsUrl(cleaned)
    }
}
