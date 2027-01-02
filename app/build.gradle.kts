// import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  // alias(libs.plugins.google.services)
}

val rawVersionCodeInput: String? =
    providers.gradleProperty("APP_VERSION_CODE")
        .orElse(providers.environmentVariable("APP_VERSION_CODE"))
        .orNull
val rawVersionNameInput: String? =
    providers.gradleProperty("APP_VERSION_NAME")
        .orElse(providers.environmentVariable("APP_VERSION_NAME"))
        .orNull

fun parseValidatedVersionCode(raw: String): Int {
  val trimmed = raw.trim()
  if (!Regex("^[1-9][0-9]*$").matches(trimmed)) {
    throw GradleException(
        "Invalid APP_VERSION_CODE '$raw'. versionCode must be a positive integer (e.g. 2, 3, 10) with no decimals, signs, or leading zeros."
    )
  }
  return trimmed.toIntOrNull()
      ?: throw GradleException(
          "Invalid APP_VERSION_CODE '$raw'. versionCode must fit in Android's 32-bit signed integer range (1..2147483647)."
      )
}

fun parseValidatedVersionName(raw: String): String {
  val trimmed = raw.trim()
  if (trimmed.isEmpty()) {
    throw GradleException("Invalid APP_VERSION_NAME. versionName must not be empty.")
  }
  if (trimmed.contains('\r') || trimmed.contains('\n') || !Regex("^[0-9A-Za-z][0-9A-Za-z._+-]*$").matches(trimmed)) {
    throw GradleException(
        "Invalid APP_VERSION_NAME '$raw'. Use letters, digits, dots, underscores, hyphens, or plus signs (e.g. 1.3 or 1.3.0)."
    )
  }
  return trimmed
}

val resolvedVersionCode: Int? = rawVersionCodeInput?.let { parseValidatedVersionCode(it) }
val resolvedVersionName: String? = rawVersionNameInput?.let { parseValidatedVersionName(it) }

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.bgm.inject"
    minSdk = 24
    targetSdk = 36
    // Debug/local IDE builds use 1 / "1.0". Release tasks enforce explicit APP_VERSION_CODE &
    // APP_VERSION_NAME via verifyReleaseVersionConfig and never silently fall back to these values.
    versionCode = resolvedVersionCode ?: 1
    versionName = resolvedVersionName ?: "1.0"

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

    fun isPlaceholderBackendUrl(value: String): Boolean {
      if (value.isBlank()) return true
      return value.contains("your-backend-host", ignoreCase = true) ||
          value.contains("example.com", ignoreCase = true) ||
          value.contains("your-project-ref", ignoreCase = true)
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

    fun resolveBackendApiBaseUrl(): Pair<String, String> {
      val key = "BACKEND_API_BASE_URL"
      val envVal = sanitizeConfigValue(providers.environmentVariable(key).orNull)
      val dotEnvVal = sanitizeConfigValue(dotEnvMap[key])
      val exampleVal = sanitizeConfigValue(exampleEnvMap[key])
      return when {
        envVal.isNotBlank() && !isPlaceholderBackendUrl(envVal) -> envVal to "env"
        dotEnvVal.isNotBlank() && !isPlaceholderBackendUrl(dotEnvVal) -> dotEnvVal to ".env"
        envVal.isNotBlank() -> envVal to "env-placeholder"
        dotEnvVal.isNotBlank() -> dotEnvVal to ".env-placeholder"
        exampleVal.isNotBlank() -> exampleVal to ".env.example"
        else -> "" to "missing"
      }
    }

    val (resolvedBackendUrl, backendUrlSource) = resolveBackendApiBaseUrl()

    logger.lifecycle(
        "[bgminject] Backend BuildConfig: " +
            "BACKEND_API_BASE_URL(present=${resolvedBackendUrl.isNotBlank()}, validHttps=${resolvedBackendUrl.startsWith("https://")}, placeholder=${isPlaceholderBackendUrl(resolvedBackendUrl)}, source=$backendUrlSource)"
    )

    buildConfigField(
        "String",
        "BACKEND_API_BASE_URL",
        "\"${escapeBuildConfigLiteral(resolvedBackendUrl)}\"",
    )
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = providers.environmentVariable("KEYSTORE_PATH").orNull?.trim().orEmpty()
      val storePass = providers.environmentVariable("STORE_PASSWORD").orNull
      val alias = providers.environmentVariable("KEY_ALIAS").orNull?.trim()
      val keyPass = providers.environmentVariable("KEY_PASSWORD").orNull
      if (keystorePath.isNotEmpty()) {
        storeFile = rootProject.file(keystorePath)
      }
      storePassword = storePass
      keyAlias = alias
      keyPassword = keyPass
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

// Fail release builds immediately if production signing credentials are missing, empty, or point to debug signing.
// Debug builds (assembleDebug, testDebugUnitTest, lintDebug) stay completely independent.
val verifyReleaseSigningConfig = tasks.register("verifyReleaseSigningConfig") {
  group = "verification"
  description = "Validates that production release signing credentials are configured and non-debug."

  val keystorePathProvider = providers.environmentVariable("KEYSTORE_PATH")
  val storePasswordProvider = providers.environmentVariable("STORE_PASSWORD")
  val keyAliasProvider = providers.environmentVariable("KEY_ALIAS")
  val keyPasswordProvider = providers.environmentVariable("KEY_PASSWORD")
  val debugKeystoreFile = rootProject.file("debug.keystore")

  doLast {
    val keystorePath = keystorePathProvider.orNull?.trim().orEmpty()
    val storePass = storePasswordProvider.orNull.orEmpty()
    val alias = keyAliasProvider.orNull?.trim().orEmpty()
    val keyPass = keyPasswordProvider.orNull.orEmpty()

    val missing = mutableListOf<String>()
    if (keystorePath.isEmpty()) missing.add("KEYSTORE_PATH")
    if (storePass.isEmpty()) missing.add("STORE_PASSWORD")
    if (alias.isEmpty()) missing.add("KEY_ALIAS")
    if (keyPass.isEmpty()) missing.add("KEY_PASSWORD")

    if (missing.isNotEmpty()) {
      throw GradleException(
        "Release signing credentials are missing: ${missing.joinToString(", ")}. " +
          "Set KEYSTORE_PATH, STORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD " +
          "(or run .github/workflows/amazon-release.yml with repository secrets). " +
          "Release builds never fall back to debug signing or unsigned APKs."
      )
    }

    val ksFile = rootProject.file(keystorePath)
    if (!ksFile.exists() || !ksFile.isFile || ksFile.length() == 0L) {
      throw GradleException(
        "Release keystore file not found or empty at KEYSTORE_PATH ('$keystorePath')."
      )
    }

    if (debugKeystoreFile.exists() && ksFile.canonicalFile == debugKeystoreFile.canonicalFile) {
      throw GradleException(
        "Release builds cannot use debug.keystore. Provide your production release keystore."
      )
    }

    if (alias.equals("androiddebugkey", ignoreCase = true)) {
      throw GradleException(
        "Release builds cannot use the debug key alias 'androiddebugkey'."
      )
    }
  }
}

// Fail release builds immediately if manual version inputs (APP_VERSION_CODE, APP_VERSION_NAME)
// are missing or invalid. Debug builds stay independent for local/CI debug compilation.
val verifyReleaseVersionConfig = tasks.register("verifyReleaseVersionConfig") {
  group = "verification"
  description = "Validates that APP_VERSION_CODE and APP_VERSION_NAME are explicitly provided for release builds."

  val codeProvider = providers.gradleProperty("APP_VERSION_CODE")
      .orElse(providers.environmentVariable("APP_VERSION_CODE"))
  val nameProvider = providers.gradleProperty("APP_VERSION_NAME")
      .orElse(providers.environmentVariable("APP_VERSION_NAME"))

  doLast {
    val rawCode = codeProvider.orNull
    val rawName = nameProvider.orNull
    val missing = mutableListOf<String>()
    if (rawCode.isNullOrBlank()) missing.add("APP_VERSION_CODE")
    if (rawName.isNullOrBlank()) missing.add("APP_VERSION_NAME")

    if (missing.isNotEmpty()) {
      throw GradleException(
          "Release version input(s) missing: ${missing.joinToString(", ")}. " +
              "Pass -PAPP_VERSION_CODE=<positive integer> -PAPP_VERSION_NAME=<version name> " +
              "(or run the GitHub Actions release workflow with manual version inputs). " +
              "Release builds never silently fall back to hardcoded versions."
      )
    }

    val verifiedCode = parseValidatedVersionCode(rawCode!!)
    val verifiedName = parseValidatedVersionName(rawName!!)
    logger.lifecycle("[bgminject] Release version verified: versionCode=$verifiedCode, versionName=$verifiedName")
  }
}

tasks.configureEach {
  if (
    name == "validateSigningRelease" ||
      name == "packageRelease" ||
      name == "bundleRelease" ||
      name == "assembleRelease"
  ) {
    dependsOn(verifyReleaseSigningConfig)
  }
  if (
    name == "preReleaseBuild" ||
      name == "generateReleaseBuildConfig" ||
      name == "processReleaseMainManifest" ||
      name == "packageRelease" ||
      name == "bundleRelease" ||
      name == "assembleRelease"
  ) {
    dependsOn(verifyReleaseVersionConfig)
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
  ignoreList.add("BACKEND_API_BASE_URL")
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
  implementation(libs.play.services.ads)
  implementation(libs.posthog.android)
  implementation(libs.unity.ads)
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
