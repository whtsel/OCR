#!/usr/bin/env bash
# Build the transport app without the optional Music helper.
# The player uses LibVLC, so Gradle must resolve and package its Java and native libraries.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
gradle=${GRADLE:-gradle}
apk="${1:-$root/build/BlackBox-Stream-Android-Transport.apk}"
built="$root/app/build/outputs/apk/debug/app-debug.apk"

if ! command -v "$gradle" >/dev/null 2>&1; then
    echo 'Gradle is required to resolve and package the LibVLC transport dependency.' >&2
    exit 2
fi

(
    cd "$root"
    "$gradle" :app:assembleDebug -PbbxMusicHelper=false --no-daemon --console=plain
)
if [[ ! -f "$built" ]]; then
    echo "Gradle did not produce the standalone transport APK: $built" >&2
    exit 1
fi
mkdir -p "$(dirname "$apk")"
cp "$built" "$apk"
python3 "$root/tools/pack_apk.py" --check "$apk"
printf '\nInstallable APK: %s\n' "$apk"
