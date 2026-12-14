package com.example.data.remote

import com.example.BuildConfig

object SupabaseConfig {
    val url: String
        get() = BuildConfig.SUPABASE_URL.trim().trimEnd('/')

    val anonKey: String
        get() = BuildConfig.SUPABASE_ANON_KEY.trim()

    val isConfigured: Boolean
        get() = url.startsWith("https://") &&
            !url.contains("your-project-ref", ignoreCase = true) &&
            anonKey.isNotBlank() &&
            !anonKey.contains("your-supabase-anon-key", ignoreCase = true)

    fun publicAssetUrl(bucket: String, path: String?): String? {
        if (path.isNullOrBlank()) return null
        if (path.startsWith("https://") || path.startsWith("http://")) return path
        if (!isConfigured) return null
        val cleanPath = path.trimStart('/')
        return "$url/storage/v1/object/public/$bucket/$cleanPath"
    }
}
