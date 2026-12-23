# bgminject

Native Kotlin & Jetpack Compose Android application (`com.bgm.inject`) for downloading, verifying, backing up, injecting, and restoring cosmetic game asset packages (`UI/`, `Audio/`, `Art/`) for `com.mobiin.gp` (`Android 10+`, `minSdk 24`, `targetSdk 36`).

---

## Overview & Key Features

- **Native Kotlin & Jetpack Compose Material 3 UI**: Obsidian / Charcoal / Graphite dark glass aesthetic with Crimson accents and adaptive phone (`NavigationBar` glass pill) & tablet (`NavigationRail`) layouts.
- **5 Main Sections**:
  - **Home**: Hero search, role filter pills, promotional banners, featured/recent/popular skins, and live storage backend status.
  - **Heroes**: Complete role-filterable hero catalogue (`Fighter`, `Mage`, `Tank`, `Assassin`, `Marksman`, `Support`).
  - **My Skins**: Installed cosmetic overlays, active folders (`UI`, `Audio`, `Art`), and one-tap restore-to-original controls.
  - **History**: Local Room audit trail synchronized with Supabase (`installation_history`).
  - **Settings**: Multi-backend storage selector, 3 dedicated backend diagnostic cards, auto-backup toggle, Wi-Fi-only download preference, cache cleanup, and surface theme selector.
- **Supabase Catalogue & Signed ZIP Downloads**:
  - Public published hero/skin catalogue loaded from Supabase REST (`heroes`, `hero_roles`, `skins`, `skin_packages`, `app_settings`).
  - Private ZIP downloads authorized via the `get-skin-download-url` Edge Function returning time-limited signed URLs.
  - Resumable HTTP downloads (`Range` requests), SHA-256 verification before extraction, and `ZipPackageValidator` enforcement (at least one non-empty supported category among `UI/`, `Audio/`, `Art/`; strict blocking of path traversal, absolute paths, invalid entries, and ZIP bombs).

---

## Multi-Backend Storage Architecture

All storage backends target:

```text
/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets/
```

bgminject presents **three strictly independent** storage-access options in **Settings -> Storage Method (Independent)** (no Auto mode; failing backends never automatically switch to another method):

| Mode | Behavior | Availability |
| --- | --- | --- |
| **Shizuku** | Uses Shizuku AIDL + `UserService` with `ParcelFileDescriptor` pipe streaming (no large `byte[]` over Binder), path/symlink confinement, and running-game detection. | Android 10+ |
| **Local ADB** | Built directly into `bgminject` using Android Wireless Debugging TLS pairing + mDNS discovery + explicit ADB shell session verification + binary `adb sync:` streaming (`libadb-android` + `Conscrypt`). Requires no PC and no external LADB/ADB app. | **Android 11+ (API 30+)** only (hidden on Android 10 and older) |
| **SAF** | Uses Android's `ACTION_OPEN_DOCUMENT_TREE` (`DocumentsContract`) or direct legacy filesystem access where allowed by Android OS. | Android 10+ |

### Why Local ADB Exists (Android 11+ Scoped Storage)

Starting with **Android 11 (API 30)**, Scoped Storage blocks normal app access and most SAF folder-picker selections inside `/storage/emulated/0/Android/data/com.mobiin.gp/`. **Local ADB** lets `bgminject` connect over localhost TLS to Android's own ADB daemon (`shell` UID 2000) directly on the phone so it can establish a confined ADB shell session and stream cosmetic `UI/`, `Audio/`, and `Art/` assets without needing a computer or third-party app. On **Android 10 and older**, Wireless Debugging is not supported by the OS, so `Local ADB` is hidden and users can choose **Shizuku** or **SAF**.

---

## Step-by-Step: Pairing & Connecting Local ADB

> **Security Note:** bgminject does **not** expose any general-purpose or interactive shell terminal in the app UI. All ADB shell and sync operations are confined to permitted checks (`id -u`, `dumpsys`/`pidof`/`ps`, `mkdir -p`, `df -k`) and `/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets/`.

1. Open Android **Settings -> About phone** and tap **Build number** 7 times to enable **Developer options** (if not already enabled).
2. Connect to Wi-Fi (Android requires Wi-Fi for Wireless Debugging).
3. Open **Developer options -> Wireless debugging** and toggle it **On**.
4. Open **bgminject -> Settings**, select **Local ADB**, and tap **Scan Ports** (or use split-screen / floating window with Android Settings).
5. **First-time Pairing**:
   - In Android **Wireless debugging**, tap **Pair device with pairing code**.
   - Keep the popup open, enter the **Host**, **Pairing Port**, and **6-digit Pairing Code** in bgminject, and tap **Pair Device**.
6. **Connect**:
   - After pairing succeeds, enter the main **IP & Connection Port** shown at the top of Android's **Wireless debugging** screen (note: this port differs from the pairing port and changes when Wireless Debugging toggles).
   - Tap **Connect** and confirm TLS + ADB shell connection plus all **8 storage verification checks** pass.

---

## Mandatory 8-Step Storage Verification & Failure Safety

Before marking any backend **Ready**, `bgminject` runs an end-to-end 8-step probe (`StorageProbeRunner`):

1. **Backend Connection** (Shizuku UserService / Local ADB TLS + ADB shell session / SAF URI permission)
2. **Directory Exists** (`.../files/dragon2017/assets/`)
3. **Directory Listing**
4. **Read Access**
5. **Write Test** (creates unique `.bgminject_diag_<hex>` temp file)
6. **Read-Back Verify** (reads back exact written payload bytes)
7. **Delete Verify** (deletes temp probe file & verifies removal; guaranteed `finally` cleanup)
8. **Storage Space** (queries available space on target storage volume)

### Backup & Failure Protection

- **Auto-Backup Before Overwrite**: Original files are backed up first to app-private storage (`files/backups/originals`) with SHA-256 checksums and tracked in Room (`backup_files`). Re-installing or swapping skins does not overwrite existing original backups.
- **Game-Running Guard**: Verifies `com.mobiin.gp` is closed before modifying assets (`Shizuku` & `Local ADB`).
- **Mid-Install Halt & Preservation**: If connection drops or an error occurs mid-extraction, remaining writes halt immediately, automatic rollback runs if storage is reachable, cached verified ZIPs remain preserved when valid, and structured diagnostics explain what failed, whether game files were modified, and exact recovery steps.

---

## Local Build & Testing

### Prerequisites

- JDK 21 (Temurin recommended; matches GitHub Actions CI)
- Android SDK Platform 36 (`compileSdk = 36`, `minSdk = 24`, `targetSdk = 36`)
- `.env` in repository root copied from `.env.example`:

```properties
SUPABASE_URL=https://your-project-ref.supabase.co
SUPABASE_ANON_KEY=your-supabase-anon-key
```

### Commands

```bash
# Run JVM unit tests (includes Wireless ADB, sync protocol, 8-step diagnostics, and 17 failure taxonomy cases)
./gradlew :app:testDebugUnitTest

# Run Android Lint checks
./gradlew :app:lintDebug

# Build Debug APK
./gradlew :app:assembleDebug

# Build Release APK (requires KEYSTORE_PATH, STORE_PASSWORD, KEY_PASSWORD env vars)
./gradlew :app:assembleRelease
```

---

## GitHub Actions CI & Release Pipelines

Two workflows are included under `.github/workflows/`:

1. **`android-build.yml`** (`push`/`pull_request` on `main`/`master`, plus manual dispatch):
   - Runs `:app:testDebugUnitTest`, `:app:lintDebug`, and `:app:assembleDebug`.
   - Uploads `app-debug.apk` and test/lint HTML reports as build artifacts.
2. **`android-release.yml`** (`v*` tag push or manual `workflow_dispatch`):
   - Builds signed Release APK (`bgminject-release-signed.apk`) when signing secrets are set, or explicitly builds and labels an unsigned Release APK (`bgminject-release-unsigned.apk`) when signing secrets are omitted and `allow_unsigned` is enabled.
   - Automatically creates a GitHub Release with the APK attached when a `v*` tag is pushed.
3. **`amazon-release.yml`** (manual `workflow_dispatch`):
   - Dedicated signed release pipeline for Amazon Appstore requiring `ANDROID_KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD`, and `KEY_ALIAS`, running automated APK verification, and uploading `bgminject-amazon-release.apk`. See the [Amazon Appstore Release Guide](docs/AMAZON_APPSTORE_RELEASE.md) for setup, signing instructions, compatibility notes, and checklists.

### Required GitHub Repository Secrets

| Secret | Required For | Notes |
| --- | --- | --- |
| `SUPABASE_URL` | Runtime catalogue & Edge Function calls | Project URL (`https://<ref>.supabase.co`). If omitted in CI, build falls back to `.env.example` placeholders. |
| `SUPABASE_ANON_KEY` | Runtime Supabase auth/anon queries | Public **anon** key only (never commit or embed `service_role`). |
| `ANDROID_KEYSTORE_BASE64` | Signed Release APKs | Base64-encoded `.jks` keystore (`base64 -w0 my-upload-key.jks`). Must use key alias `upload` matching `app/build.gradle.kts`. |
| `STORE_PASSWORD` | Signed Release APKs | Keystore password. |
| `KEY_PASSWORD` | Signed Release APKs | Password for the `upload` key alias. |

---

## Disclaimer

`bgminject` only replaces local cosmetic asset files (`UI/`, `Audio/`, `Art/`) authorized by the user on their own device, maintains original backups for one-tap restoration, and is not affiliated with or endorsed by the developers/publishers of `com.mobiin.gp`.
