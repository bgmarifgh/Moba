#!/usr/bin/env bash
set -euo pipefail

# Automated verification script for bgminject Amazon Appstore release APKs.
# Does not print signing passwords or private key material.

APK_PATH=""
REPORT_PATH="amazon-verification-report.md"
EXPECTED_PACKAGE="com.bgm.inject"
EXPECTED_VERSION_CODE=""
EXPECTED_VERSION_NAME=""
BUILDCONFIG_PATH=""
COMMIT_SHA="${GITHUB_SHA:-}"

usage() {
  cat <<'EOF'
Usage: scripts/verify-amazon-release.sh <path-to-apk> [options]

Options:
  --report <path>                 Output Markdown report path (default: amazon-verification-report.md)
  --expected-package <id>         Expected Android package ID (default: com.bgm.inject)
  --expected-version-code <code>  Expected exact Android versionCode (positive integer)
  --expected-version-name <name>  Expected exact Android versionName (e.g. 1.3)
  --buildconfig <path>            Optional path to generated release BuildConfig.java
  --commit-sha <sha>              Commit SHA to include in the report
  -h, --help                      Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --report)
      REPORT_PATH="${2:-}"
      shift 2
      ;;
    --expected-package)
      EXPECTED_PACKAGE="${2:-}"
      shift 2
      ;;
    --expected-version-code)
      EXPECTED_VERSION_CODE="${2:-}"
      shift 2
      ;;
    --expected-version-name)
      EXPECTED_VERSION_NAME="${2:-}"
      shift 2
      ;;
    --buildconfig)
      BUILDCONFIG_PATH="${2:-}"
      shift 2
      ;;
    --commit-sha)
      COMMIT_SHA="${2:-}"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "ERROR: Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
    *)
      if [[ -z "$APK_PATH" ]]; then
        APK_PATH="$1"
      else
        echo "ERROR: Unexpected extra argument: $1" >&2
        usage >&2
        exit 2
      fi
      shift
      ;;
  esac
done

if [[ -z "$APK_PATH" ]]; then
  echo "ERROR: APK path is required." >&2
  usage >&2
  exit 2
fi

if [[ -z "$COMMIT_SHA" ]]; then
  if command -v git >/dev/null 2>&1 && git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    COMMIT_SHA="$(git rev-parse HEAD 2>/dev/null || echo "unavailable")"
  else
    COMMIT_SHA="unavailable"
  fi
fi

BUILD_TIMESTAMP="$(date -u +"%Y-%m-%dT%H:%M:%SZ")"

find_sdk_root() {
  for candidate in "${ANDROID_SDK_ROOT:-}" "${ANDROID_HOME:-}" "/opt/android/sdk" "/usr/local/lib/android/sdk"; do
    if [[ -n "$candidate" && -d "$candidate" ]]; then
      echo "$candidate"
      return 0
    fi
  done
  return 1
}

find_build_tool() {
  local tool="$1"
  if command -v "$tool" >/dev/null 2>&1; then
    command -v "$tool"
    return 0
  fi
  local sdk_root
  if sdk_root="$(find_sdk_root)"; then
    if [[ -d "$sdk_root/build-tools" ]]; then
      local latest_dir
      latest_dir="$(find "$sdk_root/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1 || true)"
      if [[ -n "$latest_dir" && -x "$latest_dir/$tool" ]]; then
        echo "$latest_dir/$tool"
        return 0
      fi
    fi
  fi
  return 1
}

find_apkanalyzer() {
  if command -v apkanalyzer >/dev/null 2>&1; then
    command -v apkanalyzer
    return 0
  fi
  local sdk_root
  if sdk_root="$(find_sdk_root)"; then
    for rel in "cmdline-tools/latest/bin/apkanalyzer" "tools/bin/apkanalyzer"; do
      if [[ -x "$sdk_root/$rel" ]]; then
        echo "$sdk_root/$rel"
        return 0
      fi
    done
  fi
  return 1
}

AAPT_BIN="$(find_build_tool aapt || true)"
AAPT2_BIN="$(find_build_tool aapt2 || true)"
APKSIGNER_BIN="$(find_build_tool apksigner || true)"
ZIPALIGN_BIN="$(find_build_tool zipalign || true)"
APKANALYZER_BIN="$(find_apkanalyzer || true)"

PASS_COUNT=0
FAIL_COUNT=0
CHECK_ROWS=""

record_check() {
  local name="$1"
  local status="$2"
  local detail="$3"
  detail="${detail//$'\n'/ }"
  detail="${detail//|/\\|}"
  CHECK_ROWS+="| ${name} | ${status} | ${detail} |"$'\n'
  if [[ "$status" == "PASS" ]]; then
    PASS_COUNT=$((PASS_COUNT + 1))
    echo "[PASS] ${name}: ${detail}"
  elif [[ "$status" == "FAIL" ]]; then
    FAIL_COUNT=$((FAIL_COUNT + 1))
    echo "[FAIL] ${name}: ${detail}" >&2
  else
    echo "[INFO] ${name}: ${detail}"
  fi
}

APK_FILENAME="$(basename "$APK_PATH")"
APK_SIZE_BYTES="0"
APK_SIZE_HUMAN="0 B"
PACKAGE_ID="unavailable"
VERSION_CODE="unavailable"
VERSION_NAME="unavailable"
MIN_SDK="unavailable"
TARGET_SDK="unavailable"
CERT_SHA256="unavailable"
CERT_DN="unavailable"
SIGNATURE_RESULT="FAIL"
ALIGNMENT_RESULT="FAIL"
DEBUGGABLE_FLAG="unknown"

# 1. File existence and non-empty size
if [[ -f "$APK_PATH" && -s "$APK_PATH" ]]; then
  APK_SIZE_BYTES="$(wc -c < "$APK_PATH" | tr -d ' ')"
  APK_SIZE_HUMAN="$(awk -v b="$APK_SIZE_BYTES" 'BEGIN {
    if (b >= 1048576) printf "%.2f MB", b / 1048576;
    else if (b >= 1024) printf "%.1f KB", b / 1024;
    else printf "%d B", b;
  }')"
  record_check "APK exists & non-empty" "PASS" "${APK_FILENAME} (${APK_SIZE_HUMAN}, ${APK_SIZE_BYTES} bytes)"
else
  record_check "APK exists & non-empty" "FAIL" "File missing or empty: ${APK_PATH}"
fi

# 2. Metadata inspection via aapt/aapt2 and/or apkanalyzer
BADGING=""
if [[ -f "$APK_PATH" && -s "$APK_PATH" ]]; then
  INSPECTOR_BIN=""
  if [[ -n "$AAPT_BIN" ]]; then
    INSPECTOR_BIN="$AAPT_BIN"
  elif [[ -n "$AAPT2_BIN" ]]; then
    INSPECTOR_BIN="$AAPT2_BIN"
  fi

  if [[ -n "$INSPECTOR_BIN" ]]; then
    if BADGING="$("$INSPECTOR_BIN" dump badging "$APK_PATH" 2>&1)"; then
      record_check "APK inspection ($(basename "$INSPECTOR_BIN"))" "PASS" "Manifest badging extracted successfully"
      PACKAGE_ID="$(printf '%s\n' "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -n 1 || true)"
      VERSION_CODE="$(printf '%s\n' "$BADGING" | sed -n "s/^package:.*versionCode='\([^']*\)'.*/\1/p" | head -n 1 || true)"
      VERSION_NAME="$(printf '%s\n' "$BADGING" | sed -n "s/^package:.*versionName='\([^']*\)'.*/\1/p" | head -n 1 || true)"
      MIN_SDK="$(printf '%s\n' "$BADGING" | sed -n "s/^sdkVersion:'\([^']*\)'.*/\1/p" | head -n 1 || true)"
      TARGET_SDK="$(printf '%s\n' "$BADGING" | sed -n "s/^targetSdkVersion:'\([^']*\)'.*/\1/p" | head -n 1 || true)"
      if printf '%s\n' "$BADGING" | grep -q '^application-debuggable'; then
        DEBUGGABLE_FLAG="true"
      else
        DEBUGGABLE_FLAG="false"
      fi
    else
      record_check "APK inspection ($(basename "$INSPECTOR_BIN"))" "FAIL" "Failed to dump badging"
    fi
  elif [[ -n "$APKANALYZER_BIN" ]]; then
    if PACKAGE_ID="$("$APKANALYZER_BIN" manifest application-id "$APK_PATH" 2>/dev/null)"; then
      VERSION_CODE="$("$APKANALYZER_BIN" manifest version-code "$APK_PATH" 2>/dev/null || echo "")"
      VERSION_NAME="$("$APKANALYZER_BIN" manifest version-name "$APK_PATH" 2>/dev/null || echo "")"
      MIN_SDK="$("$APKANALYZER_BIN" manifest min-sdk "$APK_PATH" 2>/dev/null || echo "")"
      TARGET_SDK="$("$APKANALYZER_BIN" manifest target-sdk "$APK_PATH" 2>/dev/null || echo "")"
      DEBUGGABLE_FLAG="$("$APKANALYZER_BIN" manifest debuggable "$APK_PATH" 2>/dev/null || echo "unknown")"
      record_check "APK inspection (apkanalyzer)" "PASS" "Manifest metadata extracted via apkanalyzer"
    else
      record_check "APK inspection (apkanalyzer)" "FAIL" "Failed to inspect APK via apkanalyzer"
    fi
  else
    record_check "APK inspection tool available" "FAIL" "Neither aapt, aapt2, nor apkanalyzer found"
  fi
fi

# Cross-check with apkanalyzer if available alongside aapt
if [[ -n "$APKANALYZER_BIN" && -f "$APK_PATH" && -s "$APK_PATH" && -n "$BADGING" ]]; then
  if ANALYZER_DEBUGGABLE="$("$APKANALYZER_BIN" manifest debuggable "$APK_PATH" 2>/dev/null)"; then
    if [[ "$ANALYZER_DEBUGGABLE" == "true" ]]; then
      DEBUGGABLE_FLAG="true"
    fi
    record_check "apkanalyzer cross-check" "PASS" "Readable via apkanalyzer (debuggable=${ANALYZER_DEBUGGABLE})"
  else
    record_check "apkanalyzer cross-check" "INFO" "apkanalyzer unavailable for secondary check"
  fi
fi

# 3. Validate package ID, version, SDK values
if [[ "$PACKAGE_ID" == "$EXPECTED_PACKAGE" ]]; then
  record_check "Package ID" "PASS" "$PACKAGE_ID"
else
  record_check "Package ID" "FAIL" "Expected '${EXPECTED_PACKAGE}', got '${PACKAGE_ID:-empty}'"
fi

if [[ "$VERSION_CODE" =~ ^[0-9]+$ && -n "$VERSION_NAME" && "$VERSION_NAME" != "unavailable" ]]; then
  record_check "Version metadata" "PASS" "versionCode=${VERSION_CODE}, versionName=${VERSION_NAME}"
else
  record_check "Version metadata" "FAIL" "Unreadable version metadata (versionCode='${VERSION_CODE}', versionName='${VERSION_NAME}')"
fi

if [[ -n "$EXPECTED_VERSION_CODE" ]]; then
  if [[ "$VERSION_CODE" == "$EXPECTED_VERSION_CODE" ]]; then
    record_check "Expected versionCode" "PASS" "APK versionCode=${VERSION_CODE} matches manual input"
  else
    record_check "Expected versionCode" "FAIL" "Expected versionCode='${EXPECTED_VERSION_CODE}', got '${VERSION_CODE}'"
  fi
fi

if [[ -n "$EXPECTED_VERSION_NAME" ]]; then
  if [[ "$VERSION_NAME" == "$EXPECTED_VERSION_NAME" ]]; then
    record_check "Expected versionName" "PASS" "APK versionName=${VERSION_NAME} matches manual input"
  else
    record_check "Expected versionName" "FAIL" "Expected versionName='${EXPECTED_VERSION_NAME}', got '${VERSION_NAME}'"
  fi
fi

if [[ "$MIN_SDK" =~ ^[0-9]+$ && "$TARGET_SDK" =~ ^[0-9]+$ ]]; then
  record_check "SDK metadata" "PASS" "minSdk=${MIN_SDK}, targetSdk=${TARGET_SDK}"
else
  record_check "SDK metadata" "FAIL" "Unreadable SDK values (minSdk='${MIN_SDK}', targetSdk='${TARGET_SDK}')"
fi

# 4. Verify non-debuggable release configuration
if [[ "$DEBUGGABLE_FLAG" == "false" ]]; then
  record_check "Release debuggable flag" "PASS" "android:debuggable is false"
else
  record_check "Release debuggable flag" "FAIL" "Expected non-debuggable APK, got debuggable=${DEBUGGABLE_FLAG}"
fi

# 5. Signature verification & non-debug certificate check
if [[ -z "$APKSIGNER_BIN" ]]; then
  record_check "Signature verification" "FAIL" "apksigner not found in Android SDK build-tools"
elif [[ -f "$APK_PATH" && -s "$APK_PATH" ]]; then
  VERIFY_OUTPUT=""
  if VERIFY_OUTPUT="$("$APKSIGNER_BIN" verify --verbose --print-certs "$APK_PATH" 2>&1)"; then
    CERT_SHA256="$(printf '%s\n' "$VERIFY_OUTPUT" | sed -nE 's/.*certificate SHA-256 digest: ([0-9a-fA-F:]+).*/\1/p' | head -n 1 | tr '[:upper:]' '[:lower:]' | tr -d ':' || true)"
    CERT_DN="$(printf '%s\n' "$VERIFY_OUTPUT" | sed -nE 's/.*certificate DN: (.*)/\1/p' | head -n 1 || true)"

    if [[ -n "$CERT_SHA256" ]]; then
      SIGNATURE_RESULT="PASS"
      record_check "APK signature valid" "PASS" "Verified with apksigner (SHA-256: ${CERT_SHA256})"
    else
      SIGNATURE_RESULT="FAIL"
      record_check "APK signature valid" "FAIL" "apksigner succeeded but certificate SHA-256 digest could not be parsed"
    fi

    # Reject missing cert metadata or standard Android debug certificate DN
    if [[ -z "$CERT_SHA256" || -z "$CERT_DN" ]]; then
      SIGNATURE_RESULT="FAIL"
      record_check "Non-debug signing certificate" "FAIL" "Could not extract signing certificate DN or SHA-256 fingerprint"
    elif printf '%s\n' "$CERT_DN" | grep -qiE 'CN=Android Debug'; then
      SIGNATURE_RESULT="FAIL"
      record_check "Non-debug signing certificate" "FAIL" "Signed with Android Debug certificate (${CERT_DN})"
    else
      # Also compare against repository debug.keystore fingerprint if present
      DEBUG_SHA256=""
      if [[ -f "debug.keystore" ]] && command -v keytool >/dev/null 2>&1; then
        DEBUG_SHA256="$(keytool -list -v -keystore "debug.keystore" -storepass android -alias androiddebugkey 2>/dev/null \
          | sed -n 's/.*SHA256: \([0-9A-Fa-f:]*\).*/\1/p' | head -n 1 | tr '[:upper:]' '[:lower:]' | tr -d ':' || true)"
      fi
      if [[ -n "$DEBUG_SHA256" && "$CERT_SHA256" == "$DEBUG_SHA256" ]]; then
        SIGNATURE_RESULT="FAIL"
        record_check "Non-debug signing certificate" "FAIL" "Certificate fingerprint matches debug.keystore"
      else
        record_check "Non-debug signing certificate" "PASS" "Release certificate DN (${CERT_DN}) does not match debug certificate"
      fi
    fi
  else
    SIGNATURE_RESULT="FAIL"
    record_check "APK signature valid" "FAIL" "apksigner verify failed"
  fi
fi

# 6. Zipalign check
if [[ -z "$ZIPALIGN_BIN" ]]; then
  record_check "APK alignment (zipalign)" "FAIL" "zipalign not found in Android SDK build-tools"
elif [[ -f "$APK_PATH" && -s "$APK_PATH" ]]; then
  if "$ZIPALIGN_BIN" -c -v 4 "$APK_PATH" >/dev/null 2>&1; then
    ALIGNMENT_RESULT="PASS"
    record_check "APK alignment (zipalign -c -v 4)" "PASS" "Verification successful"
  else
    ALIGNMENT_RESULT="FAIL"
    record_check "APK alignment (zipalign -c -v 4)" "FAIL" "APK failed 4-byte alignment verification"
  fi
fi

# 7. Check BuildConfig & APK strings for accidental dev/debug endpoints
DEV_ENDPOINT_ISSUES=()

if [[ -z "$BUILDCONFIG_PATH" && -f "app/build/generated/source/buildConfig/release/com/example/BuildConfig.java" ]]; then
  BUILDCONFIG_PATH="app/build/generated/source/buildConfig/release/com/example/BuildConfig.java"
fi

if [[ -n "$BUILDCONFIG_PATH" && -f "$BUILDCONFIG_PATH" ]]; then
  BACKEND_URL="$(sed -n 's/.*String BACKEND_API_BASE_URL = "\([^"]*\)".*/\1/p' "$BUILDCONFIG_PATH" | head -n 1 || true)"
  if [[ -z "$BACKEND_URL" ]]; then
    DEV_ENDPOINT_ISSUES+=("BACKEND_API_BASE_URL is empty")
  elif [[ ! "$BACKEND_URL" =~ ^https:// ]]; then
    DEV_ENDPOINT_ISSUES+=("BACKEND_API_BASE_URL is not HTTPS (${BACKEND_URL})")
  elif printf '%s' "$BACKEND_URL" | grep -qiE 'your-backend-host|your-project-ref|example\.com|localhost|127\.0\.0\.1|10\.0\.2\.2|\.supabase\.co|supabase\.in'; then
    DEV_ENDPOINT_ISSUES+=("BACKEND_API_BASE_URL points to placeholder/dev/legacy host (${BACKEND_URL})")
  fi
  if [[ "${#DEV_ENDPOINT_ISSUES[@]}" -eq 0 ]]; then
    record_check "Release backend endpoint" "PASS" "BuildConfig.BACKEND_API_BASE_URL is valid HTTPS (${BACKEND_URL})"
  else
    record_check "Release backend endpoint" "FAIL" "${DEV_ENDPOINT_ISSUES[*]}"
  fi
else
  record_check "Release backend endpoint" "INFO" "Release BuildConfig.java not provided/found; skipping BuildConfig URL check"
fi

# Inspect DEX contents inside APK for accidental localhost/dev base URLs
if [[ -f "$APK_PATH" && -s "$APK_PATH" ]] && command -v python3 >/dev/null 2>&1; then
  DEX_SCAN_RESULT="$(python3 - "$APK_PATH" <<'PY'
import re, sys, zipfile
patterns = [
    # Flag localhost URLs with an explicit port or path (skipping OkHttp's bare internal "http://localhost/" dummy constant)
    re.compile(rb"http://localhost(?::\d+|/[^\x00\s\"']+)"),
    re.compile(rb"http://127\.0\.0\.1(?::\d+|/[^\x00\s\"']*)?"),
    re.compile(rb"http://10\.0\.2\.2(?::\d+|/[^\x00\s\"']*)?"),
    re.compile(rb"https?://your-backend-host"),
    re.compile(rb"https?://your-project-ref"),
]
hits = set()
with zipfile.ZipFile(sys.argv[1], "r") as zf:
    for name in zf.namelist():
        if name.endswith(".dex"):
            data = zf.read(name)
            for pat in patterns:
                for m in pat.findall(data):
                    hits.add(m.decode("ascii", "ignore"))
if hits:
    print(", ".join(sorted(hits)))
    sys.exit(1)
PY
)" || DEX_SCAN_EXIT=$?
  DEX_SCAN_EXIT="${DEX_SCAN_EXIT:-0}"
  if [[ "$DEX_SCAN_EXIT" -eq 0 ]]; then
    record_check "DEX dev-endpoint scan" "PASS" "No accidental localhost/emulator/placeholder URLs found in DEX"
  else
    record_check "DEX dev-endpoint scan" "FAIL" "Found disallowed dev URL(s): ${DEX_SCAN_RESULT}"
  fi
fi

OVERALL_STATUS="PASS"
if [[ "$FAIL_COUNT" -gt 0 ]]; then
  OVERALL_STATUS="FAIL"
fi

mkdir -p "$(dirname "$REPORT_PATH")"
cat > "$REPORT_PATH" <<EOF
# Amazon Appstore Release APK Verification Report

- **Overall Status:** ${OVERALL_STATUS} (${PASS_COUNT} passed, ${FAIL_COUNT} failed)
- **APK Filename:** \`${APK_FILENAME}\`
- **APK File Size:** ${APK_SIZE_HUMAN} (${APK_SIZE_BYTES} bytes)
- **Package ID:** \`${PACKAGE_ID}\`
- **Version Code:** \`${VERSION_CODE}\`
- **Version Name:** \`${VERSION_NAME}\`
- **Min SDK:** \`${MIN_SDK}\`
- **Target SDK:** \`${TARGET_SDK}\`
- **Signing Certificate SHA-256:** \`${CERT_SHA256}\`
- **Signature Verification:** ${SIGNATURE_RESULT}
- **Alignment Verification (\`zipalign -c -v 4\`):** ${ALIGNMENT_RESULT}
- **Build Timestamp (UTC):** \`${BUILD_TIMESTAMP}\`
- **Commit SHA:** \`${COMMIT_SHA}\`

## Check Summary

| Check | Status | Details |
| --- | --- | --- |
${CHECK_ROWS}
> **Note:** Signing passwords, keystores, and private keys are never printed or written into this report. Passing technical APK checks does **not** certify Amazon Appstore approval or Fire OS device compatibility; complete the manual review and device-testing checklists in \`docs/AMAZON_APPSTORE_RELEASE.md\`.
EOF

echo ""
echo "Verification report written to: ${REPORT_PATH}"
echo "Overall status: ${OVERALL_STATUS} (${PASS_COUNT} passed, ${FAIL_COUNT} failed)"

if [[ "$FAIL_COUNT" -gt 0 ]]; then
  exit 1
fi
