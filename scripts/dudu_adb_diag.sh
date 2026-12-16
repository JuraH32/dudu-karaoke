#!/usr/bin/env bash
set -euo pipefail

# Helper script to run from your Mac once connected to DUDU7 over ADB (e.g. adb connect 172.20.10.2:5555).
# Usage:
#   ./scripts/dudu_adb_diag.sh install     # Install APK & grant RECORD_AUDIO
#   ./scripts/dudu_adb_diag.sh dump        # Capture HAL/AudioFlinger/ALSA/AK7739 diagnostics (run WHILE app streams!)
#   ./scripts/dudu_adb_diag.sh pull        # Pull exported JSON/summary sweep results from /sdcard/Download

ADB="${ADB:-/opt/homebrew/bin/adb}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="$ROOT/build/out/dudu-karaoke-lab.apk"
OUT_DIR="$ROOT/car-captures/$(date +%Y%m%d_%H%M%S)"
CMD="${1:-dump}"

case "$CMD" in
  install)
    echo "Installing $APK to DUDU7..."
    "$ADB" install -r "$APK"
    "$ADB" shell pm grant com.dudu.karaokelab android.permission.RECORD_AUDIO || true
    echo "Installed! Launch 'Karaoke Lab' on your DUDU7."
    ;;
  dump)
    mkdir -p "$OUT_DIR"
    echo "Capturing DUDU7 audio HAL & DSP diagnostics into $OUT_DIR ..."
    "$ADB" shell getprop > "$OUT_DIR/getprop_all.txt"
    grep -iE 'lsec|fyt|syu|dsp|audio|aaudio|af\.|tdm|i2s|mic|build\.type|fingerprint' "$OUT_DIR/getprop_all.txt" > "$OUT_DIR/props_audio.txt" || true
    "$ADB" shell pm list features | grep -iE 'audio|usb' > "$OUT_DIR/features.txt" || true
    "$ADB" shell dumpsys media.audio_flinger > "$OUT_DIR/audio_flinger.txt" || true
    "$ADB" shell dumpsys media.audio_policy > "$OUT_DIR/audio_policy.txt" || true
    "$ADB" shell dumpsys media.aaudio > "$OUT_DIR/aaudio.txt" || true
    "$ADB" shell dumpsys audio > "$OUT_DIR/audio_service.txt" || true
    "$ADB" shell cat /vendor/etc/audio_policy_configuration.xml > "$OUT_DIR/audio_policy_configuration.xml" 2>/dev/null || true
    "$ADB" shell cat /vendor/etc/audio_effects.xml > "$OUT_DIR/audio_effects.xml" 2>/dev/null || true
    "$ADB" shell 'cat /proc/asound/cards; echo "---"; cat /proc/asound/pcm; echo "---"; ls -l /dev/snd/' > "$OUT_DIR/alsa.txt" 2>/dev/null || true
    "$ADB" shell 'for f in /proc/asound/card*/pcm*/sub0/hw_params; do echo "=== $f ==="; cat "$f" 2>/dev/null; done' > "$OUT_DIR/hw_params.txt" 2>/dev/null || true
    "$ADB" shell 'logcat -d -t 1000 | grep -iE "KaraokeLab|DUDU_RESULT|C7739|dspmic|AudioFlinger|AAudio|FAST"' > "$OUT_DIR/logcat_audio.txt" 2>/dev/null || true
    echo "Done! Saved diagnostics in: $OUT_DIR"
    ls -lh "$OUT_DIR"
    ;;
  pull)
    mkdir -p "$OUT_DIR"
    echo "Pulling Karaoke Lab results into $OUT_DIR ..."
    "$ADB" shell 'ls /sdcard/Download/dudu_karaoke_* /sdcard/Android/data/com.dudu.karaokelab/files/results/* 2>/dev/null' | tr -d '\r' | while read -r f; do
      [ -n "$f" ] && "$ADB" pull "$f" "$OUT_DIR/"
    done
    ls -lh "$OUT_DIR"
    ;;
  *)
    echo "Usage: $0 [install|dump|pull]"
    exit 1
    ;;
esac
