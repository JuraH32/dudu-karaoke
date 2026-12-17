#!/usr/bin/env bash
set -euo pipefail

# Helper script to run from your Mac once connected to DUDU7 over ADB (e.g. adb connect 172.20.10.2:5555).
# Usage:
#   ./scripts/dudu_adb_diag.sh install      # Install APK + grant RECORD_AUDIO & POST_NOTIFICATIONS + whitelist idle
#   ./scripts/dudu_adb_diag.sh harvest      # Full R2 capture: USB triage + HAL .so/XMLs + _nosec check + AudioFlinger + hw_params
#   ./scripts/dudu_adb_diag.sh dump         # Quick live AudioFlinger + ALSA hw_params snapshot (run WHILE streaming!)
#   ./scripts/dudu_adb_diag.sh levers on    # Enable unrooted performance & reflection levers (fixed perf mode, whitelist)
#   ./scripts/dudu_adb_diag.sh levers off   # Restore default settings
#   ./scripts/dudu_adb_diag.sh usb-enable   # Enable Android USB audio routing (then unplug & replug USB mic!)
#   ./scripts/dudu_adb_diag.sh pull         # Pull exported JSON/summary sweep results from /sdcard/Download

ADB="${ADB:-/opt/homebrew/bin/adb}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="$ROOT/build/out/dudu-karaoke-lab.apk"
OUT_DIR="$ROOT/car-captures/$(date +%Y%m%d_%H%M%S)"
CMD="${1:-harvest}"

case "$CMD" in
  install)
    echo "Installing $APK to DUDU7..."
    "$ADB" install -r "$APK"
    "$ADB" shell pm grant com.dudu.karaokelab android.permission.RECORD_AUDIO || true
    "$ADB" shell pm grant com.dudu.karaokelab android.permission.POST_NOTIFICATIONS 2>/dev/null || true
    "$ADB" shell cmd appops set com.dudu.karaokelab RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true
    "$ADB" shell dumpsys deviceidle whitelist +com.dudu.karaokelab 2>/dev/null || true
    echo "Installed! Launch 'Karaoke Lab' on your DUDU7."
    ;;

  harvest)
    mkdir -p "$OUT_DIR/hal" "$OUT_DIR/vendor_etc"
    echo "=== Capturing full DUDU7 audio, USB triage, _nosec & HAL harvest into $OUT_DIR ==="

    # 1. Security / _nosec / build identity
    "$ADB" shell 'echo "=== SECURITY ===";
      for k in ro.build.type ro.debuggable ro.secure ro.adb.secure ro.boot.verifiedbootstate ro.boot.flash.locked persist.lsec.navi_direct sys.lsec.dspfs sys.lsec.ext_dsp sys.lsec.tdm persist.dspmic.gain; do
        echo "$k = $(getprop $k)";
      done;
      echo "getenforce = $(getenforce 2>/dev/null)";
      echo "id = $(id)";
      ls -l /dev/i2c-4 /dev/snd/ 2>/dev/null' > "$OUT_DIR/security_and_lsec.txt" || true

    # 2. 6-step USB Mic Visibility Triage (WaveEditor vs OboeTester)
    "$ADB" shell 'echo "=== USB AUDIO ROUTING SETTING ===";
      echo "usb_audio_automatic_routing_disabled = $(settings get secure usb_audio_automatic_routing_disabled)";
      echo "mic_privacy = $(cmd sensor_privacy is-sensor-privacy-enabled 0 microphone 2>/dev/null)";
      echo "=== /proc/asound/cards ==="; cat /proc/asound/cards 2>/dev/null;
      echo "=== USB cards stream0 ===";
      for c in /proc/asound/card*; do echo "--- $c"; cat $c/usbbus $c/stream0 2>/dev/null; done;
      echo "=== sysfs USB topology ===";
      for d in /sys/bus/usb/devices/*; do [ -f $d/idVendor ] && echo "$d $(cat $d/idVendor):$(cat $d/idProduct) $(cat $d/speed 2>/dev/null)M $(cat $d/product 2>/dev/null)"; done;
      echo "=== snd-usb-audio bound interfaces ===";
      ls -l /sys/bus/usb/devices/*:*/driver 2>/dev/null | grep -i snd || true' > "$OUT_DIR/usb_triage.txt" || true

    "$ADB" shell dumpsys usb > "$OUT_DIR/dumpsys_usb.txt" || true
    "$ADB" shell getprop > "$OUT_DIR/getprop_all.txt" || true
    grep -iE 'lsec|fyt|syu|dsp|audio|aaudio|af\.|tdm|i2s|mic|usb' "$OUT_DIR/getprop_all.txt" > "$OUT_DIR/props_audio.txt" || true
    "$ADB" shell pm list features | grep -iE 'audio|usb' > "$OUT_DIR/features.txt" || true

    # 3. Live AudioFlinger / Policy / AAudio / ALSA hw_params (best captured WHILE streaming!)
    "$ADB" shell dumpsys media.audio_flinger > "$OUT_DIR/audio_flinger.txt" || true
    "$ADB" shell dumpsys media.audio_policy > "$OUT_DIR/audio_policy.txt" || true
    "$ADB" shell dumpsys media.aaudio > "$OUT_DIR/aaudio.txt" || true
    "$ADB" shell dumpsys audio > "$OUT_DIR/audio_service.txt" || true
    "$ADB" shell 'for f in /proc/asound/card*/pcm*/sub0/hw_params; do echo "=== $f ==="; cat "$f" 2>/dev/null; done' > "$OUT_DIR/hw_params.txt" || true
    "$ADB" shell 'logcat -d -t 1500 | grep -iE "KaraokeLab|DUDU_RESULT|C7739|dspmic|AudioFlinger|AAudio|FAST|UsbAlsa|UsbHost|audio_hw"' > "$OUT_DIR/logcat_audio.txt" || true

    # 4. Pull world-readable Unisoc HAL .so & policy XMLs for offline mining!
    "$ADB" shell 'ls /vendor/lib64/hw/ 2>/dev/null | grep -iE "audio|sprd|unisoc|usb"; true' | tr -d '\r' | while read -r so; do
      [ -n "$so" ] && "$ADB" pull "/vendor/lib64/hw/$so" "$OUT_DIR/hal/" </dev/null >/dev/null 2>&1 || true
    done || true
    "$ADB" shell 'ls /vendor/etc/*audio* /vendor/etc/*mixer* 2>/dev/null; true' | tr -d '\r' | while read -r f; do
      [ -n "$f" ] && "$ADB" pull "$f" "$OUT_DIR/vendor_etc/" </dev/null >/dev/null 2>&1 || true
    done || true
    "$ADB" pull /vendor/etc/audio_policy_configuration.xml "$OUT_DIR/vendor_etc/" >/dev/null 2>&1 || true
    "$ADB" pull /vendor/etc/audio_effects.xml "$OUT_DIR/vendor_etc/" >/dev/null 2>&1 || true

    echo "=== Quick Triage Summary ==="
    cat "$OUT_DIR/security_and_lsec.txt"
    echo "---"
    head -n 25 "$OUT_DIR/usb_triage.txt"
    echo "Saved full harvest to: $OUT_DIR"
    ;;

  dump)
    mkdir -p "$OUT_DIR"
    "$ADB" shell dumpsys media.audio_flinger > "$OUT_DIR/audio_flinger.txt" || true
    "$ADB" shell dumpsys media.audio_policy > "$OUT_DIR/audio_policy.txt" || true
    "$ADB" shell dumpsys media.aaudio > "$OUT_DIR/aaudio.txt" || true
    "$ADB" shell 'for f in /proc/asound/card*/pcm*/sub0/hw_params; do echo "=== $f ==="; cat "$f" 2>/dev/null; done' > "$OUT_DIR/hw_params.txt" || true
    "$ADB" shell 'logcat -d -t 800 | grep -iE "KaraokeLab|DUDU_RESULT|C7739|AudioFlinger|AAudio|FAST"' > "$OUT_DIR/logcat_audio.txt" || true
    echo "Saved live dump to: $OUT_DIR"
    ls -lh "$OUT_DIR"
    ;;

  levers)
    MODE="${2:-on}"
    if [ "$MODE" = "on" ]; then
      echo "Enabling unrooted low-latency levers..."
      "$ADB" shell cmd power set-fixed-performance-mode-enabled true 2>/dev/null || true
      "$ADB" shell settings put global hidden_api_policy 1 2>/dev/null || true
      "$ADB" shell dumpsys deviceidle whitelist +com.dudu.karaokelab 2>/dev/null || true
      "$ADB" shell cmd appops set com.dudu.karaokelab RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true
      echo "usb_audio_automatic_routing_disabled = $("$ADB" shell settings get secure usb_audio_automatic_routing_disabled)"
      echo "Done! Run './scripts/dudu_adb_diag.sh levers off' to restore."
    else
      echo "Restoring default settings..."
      "$ADB" shell cmd power set-fixed-performance-mode-enabled false 2>/dev/null || true
      "$ADB" shell settings delete global hidden_api_policy 2>/dev/null || true
      echo "Restored."
    fi
    ;;

  usb-enable)
    echo "Setting usb_audio_automatic_routing_disabled = 0..."
    "$ADB" shell settings put secure usb_audio_automatic_routing_disabled 0
    echo "NOW UNPLUG AND REPLUG YOUR USB MIC! (Android 13 only applies this on new attach.)"
    ;;

  pull)
    mkdir -p "$OUT_DIR"
    echo "Pulling Karaoke Lab results into $OUT_DIR ..."
    "$ADB" shell 'ls /sdcard/Download/dudu_karaoke_* /sdcard/Android/data/com.dudu.karaokelab/files/results/* 2>/dev/null; true' | tr -d '\r' | while read -r f; do
      [ -n "$f" ] && "$ADB" pull "$f" "$OUT_DIR/" </dev/null || true
    done || true
    ls -lh "$OUT_DIR"
    ;;

  *)
    echo "Usage: $0 [install|harvest|dump|levers on|levers off|usb-enable|pull]"
    exit 1
    ;;
esac
