// import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  // alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.bgm.inject"
    minSdk = 24
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    fun sanitizeConfigValue(raw: String?): String {
      var cleaned = raw?.trim().orEmpty()
      if (
          cleaned.length >= 2 &&
              ((cleaned.startsWith("\"") && cleaned.endsWith("\"")) ||
                  (cleaned.startsWith("'") && cleaned.endsWith("'")))
      ) {
        cleaned = cleaned.substring(1, cleaned.length - 1).trim()
      }
      return cleaned
    }

    fun parseEnvContent(text: String?): Map<String, String> {
      if (text.isNullOrBlank()) return emptyMap()
      val map = linkedMapOf<String, String>()
      text.lineSequence().forEach { rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEach
        val normalized = if (line.startsWith("export ")) line.removePrefix("export ").trim() else line
        val eqIndex = normalized.indexOf('=')
        if (eqIndex <= 0) return@forEach
        val key = normalized.substring(0, eqIndex).trim()
        val value = sanitizeConfigValue(normalized.substring(eqIndex + 1))
        if (key.isNotEmpty()) {
          map[key] = value
        }
      }
      return map
    }

    fun isPlaceholderSupabase(key: String, value: String): Boolean {
      if (value.isBlank()) return true
      return when (key) {
        "SUPABASE_URL" -> value.contains("your-project-ref", ignoreCase = true)
        "SUPABASE_ANON_KEY" -> value.contains("your-supabase-anon-key", ignoreCase = true)
        else -> false
      }
    }

    fun escapeBuildConfigLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "")

    val dotEnvMap =
        parseEnvContent(
            providers.fileContents(rootProject.layout.projectDirectory.file(".env")).asText.orNull
        )
    val exampleEnvMap =
        parseEnvContent(
            providers
                .fileContents(rootProject.layout.projectDirectory.file(".env.example"))
                .asText
                .orNull
        )

    fun resolveSupabaseConfig(key: String): Pair<String, String> {
      val envVal = sanitizeConfigValue(providers.environmentVariable(key).orNull)
      val dotEnvVal = sanitizeConfigValue(dotEnvMap[key])
      val exampleVal = sanitizeConfigValue(exampleEnvMap[key])
      return when {
        envVal.isNotBlank() && !isPlaceholderSupabase(key, envVal) -> envVal to "env"
        dotEnvVal.isNotBlank() && !isPlaceholderSupabase(key, dotEnvVal) -> dotEnvVal to ".env"
        envVal.isNotBlank() -> envVal to "env-placeholder"
        dotEnvVal.isNotBlank() -> dotEnvVal to ".env-placeholder"
        exampleVal.isNotBlank() -> exampleVal to ".env.example"
        else -> "" to "missing"
      }
    }

    val (resolvedSupabaseUrl, urlSource) = resolveSupabaseConfig("SUPABASE_URL")
    val (resolvedSupabaseAnonKey, anonSource) = resolveSupabaseConfig("SUPABASE_ANON_KEY")

    logger.lifecycle(
        "[bgminject] Supabase BuildConfig: " +
            "SUPABASE_URL(present=${resolvedSupabaseUrl.isNotBlank()}, validHttps=${resolvedSupabaseUrl.startsWith("https://")}, placeholder=${isPlaceholderSupabase("SUPABASE_URL", resolvedSupabaseUrl)}, source=$urlSource) | " +
            "SUPABASE_ANON_KEY(present=${resolvedSupabaseAnonKey.isNotBlank()}, length=${resolvedSupabaseAnonKey.length}, placeholder=${isPlaceholderSupabase("SUPABASE_ANON_KEY", resolvedSupabaseAnonKey)}, source=$anonSource)"
    )

    buildConfigField(
        "String",
        "SUPABASE_URL",
        "\"${escapeBuildConfigLiteral(resolvedSupabaseUrl)}\"",
    )
    buildConfigField(
        "String",
        "SUPABASE_ANON_KEY",
        "\"${escapeBuildConfigLiteral(resolvedSupabaseAnonKey)}\"",
    )
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
    aidl = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
  ignoreList.add("SUPABASE_URL")
  ignoreList.add("SUPABASE_ANON_KEY")
}

// googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.coil.compose)
  implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  implementation(libs.retrofit)
  implementation(libs.shizuku.api)
  implementation(libs.shizuku.provider)
  // implementation(libs.libadb.android)
  // implementation(libs.conscrypt.android)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  "ksp"(libs.moshi.kotlin.codegen)
}
