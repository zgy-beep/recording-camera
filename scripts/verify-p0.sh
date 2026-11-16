#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
ADB="${ADB:-adb}"

usage() {
    echo "Usage: scripts/verify-p0.sh {jvm|device|soak <seconds>}" >&2
    exit 2
}

gradle() {
    "$ROOT_DIR/gradlew" "$@" --console=plain
}

require_device() {
    if ! command -v "$ADB" >/dev/null 2>&1; then
        echo "adb not found; set ADB to the platform-tools adb executable" >&2
        exit 1
    fi
    local state
    state="$("$ADB" get-state 2>&1)" || {
        echo "No authorized device is available; JVM checks do not replace device verification." >&2
        echo "$state" >&2
        exit 1
    }
    if [[ "$state" != "device" ]]; then
        echo "adb device state is '$state', expected 'device'" >&2
        exit 1
    fi
}

case "${1:-}" in
    jvm)
        [[ $# -eq 1 ]] || usage
        gradle \
            :camera-core:assembleDebug \
            :camera-core:testDebugUnitTest \
            :camera-core:lintDebug \
            :camera-core:assembleRelease
        ;;
    device)
        [[ $# -eq 1 ]] || usage
        require_device
        gradle :camera-core:connectedDebugAndroidTest
        ;;
    soak)
        [[ $# -eq 2 && "$2" =~ ^[1-9][0-9]*$ ]] || usage
        require_device
        gradle \
            :camera-core:connectedDebugAndroidTest \
            "-Pandroid.testInstrumentationRunnerArguments.soakSeconds=$2"
        ;;
    *)
        usage
        ;;
esac

echo "Reports are in camera-core/build/reports; Android test results are in camera-core/build/outputs/androidTest-results."
