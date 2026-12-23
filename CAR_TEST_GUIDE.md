# DUDU7 Car Testing Guide — Karaoke Lab v1.1 (`com.dudu.karaokelab`)

## Why WaveEditor Saw Your USB Mic (and OboeTester / Kmic Didn't)
- **WaveEditor ships its own userspace `usbdevfs` UAC driver** (`"WaveEditor USB Input"`), completely bypassing Android's audio stack.
- **OboeTester and Kmic rely on Android's `AudioPolicyManager`**, so **your 250 ms OboeTester measurement was the built-in mic, NOT the USB mic!**
- **Good news:** WaveEditor working proves the DUDU7 kernel, USB host controller, and isochronous scheduling **already work** for your USB mic. Our **`USB→AA` (Direct USB UAC)** backend uses the exact same unrooted `usbdevfs` bypass — now upgraded with High-Speed `bInterval` support, 128-URB anti-starvation queue, Feature Unit hardware PGA gain/unmute/AGC-off, smart DVR-cam avoidance, and AUTO/L+R stereo mic mixing!

---

## 1. Connect & Install on DUDU7
```bash
cd /Users/jura_hostic/Documents/repos/dudu-karaoke
adb connect 172.20.10.2:5555
./scripts/dudu_adb_diag.sh install       # installs APK v1.1, grants mic + notif + background whitelist
./scripts/dudu_adb_diag.sh levers on     # optional: enables fixed CPU perf mode for fewer xruns
```

## 2. Capture Full HAL + USB Triage (2 min — Most Important Step!)
Plug your USB mic into the DUDU7, open **Karaoke Lab** (so an engine is running or ready), and run:
```bash
./scripts/dudu_adb_diag.sh harvest
```
This captures:
1. Why Android hides the USB mic (`usb_audio_automatic_routing_disabled`, `/proc/asound/cards`, `dumpsys usb`, DVR single-mode conflict).
   - If `usb_audio_automatic_routing_disabled = 1`, you can also test enabling Android's USB Audio HAL via:
     `./scripts/dudu_adb_diag.sh usb-enable` *(then unplug & replug the USB mic!)*
2. Whether Unisoc UIS7870 has a **FastMixer / FastCapture** (`dumpsys media.audio_flinger`, `hw_params`), and whether `_nosec` allows root/permissive SELinux (`ro.debuggable`, `getenforce`).
3. Pulls `/vendor/lib64/hw/audio.*.so` and `/vendor/etc/audio_policy_configuration.xml` so we can mine vendor HAL keys & periods offline.

## 3. Run the Adaptive Latency Sweep (~75 s)
1. Ensure DUDU7 audio source is **Android Player** (music paused), volume ~45–55%.
2. Open **Karaoke Lab → TESTER** tab and tap **Self-Test** (`PASS`).
3. With your **USB mic plugged in**, tap **`▶▶▶ Full Sweep (~80s)`**.
   - If USB permission isn't granted yet, the app will prompt you automatically and wait up to 15 s (tick **"Always open"** so ACC sleep/wake never asks again!).
   - It runs **Direct USB UAC (`E2`) early right after `A1`**, adaptively propagates Stage A → B → C → D winners, tests OpenSL stream types (`MEDIA`/`SYSTEM`/`ALARM`) & extra AAudio usages, compares **Built-in Mic vs Android USB HAL vs Direct USB UAC**, and runs **Stage G (AK7739 TA=0 Neutral)** with guaranteed auto-restore!
4. Pull results back to your Mac:
   ```bash
   ./scripts/dudu_adb_diag.sh pull
   ```

## 4. Singing Live (YouTube Karaoke / Spotify Lyrics Split-Screen or Full-Screen!)
- On **TESTER**, tap **Use** on the winning row → jumps to **LIVE**.
- Pick one of the 4 one-tap vocal presets (**Clean Vocal**, **Car Karaoke**, **Hall Echo**, or **Echo Mask** which auto-sets slapback delay to `latency + 10 ms` if latency is 30–60 ms!).
- Tap **MIC MONITOR ON**: our `KaraokeService` foreground service keeps mic capture alive even when you dock **YouTube Karaoke / Spotify / KaraFun** in split-screen OR switch to it full-screen (with Mute/PANIC controls in the notification).

## 5. If Android Output Latency Is Still ≥ 40 ms (Hardware Fallback Ranking)
If `U_ms >= 40 ms` even with Direct USB UAC mic input (meaning Unisoc output HAL has no FastMixer), software cannot fix the speaker side. Ranked hardware solutions from our Round-2 research:
1. **#1 Best Overall (~0 ms mic + Spotify keeps playing!):** A **USB audio interface with hardware direct monitoring** (e.g., Behringer UMC22 / UMC202HD / Focusrite Scarlett Solo, €40–100) connected to DUDU7 USB + line-out into DUDU7 **AUX-in (`IN5`)**. Android routes Spotify/YouTube to the USB interface DAC; the interface mixes your mic in analog at **~0 ms** and feeds AUX-in (~1–2 ms through AK7739 with TA=0). *(Requires `usb_audio_automatic_routing_disabled = 0` + AUX-in on harness.)*
2. **#2 Cheapest Built-in Firmware Route (~1–5 ms mic):** A €15–40 **wireless FM-transmitter karaoke mic** tuned into DUDU7's FM tuner via the **FM-KTV (`ACTION_OPEN_RADIO`)** button on Tab 4 (**DIAG**) — AK7739 switches to FM (`IN1`) and enables **TwII2s (second I2S)** to mix Android backing audio over it!
3. **#3 Inline Analog Mixer** after the head unit pre-outs (or feeding AUX-in with music from phone).

## 6. Simple View, Floating 🎤 Toggle & Anti-Feedback A/B
- The app always opens in **SIMPLE** view: big **KARAOKE ON/OFF**, Mic / Music (Spotify) / Echo sliders, effects pills (**Dry** / **Light Room** / **Hall**) and the **Anti-Feedback A/B** card. **ADVANCED ›** (top right) opens the full 4-tab engineering view; **‹ SIMPLE** goes back. Both views share the same live state.
- Header pill: `4ms HAL · F1 6ms · USB Mic` (+ `RT xx ms` after a latency test, `TA -4ms` while the TA rebase is active). If the 4 ms HAL is not active, a 1-tap **Enable 4ms HAL** button appears next to it.
- **FLOAT OVERLAY** shows a draggable `🎤 ON / 🎤 OFF` pill over Spotify / YouTube / Maps (grant "Display over other apps" the first time). Tap = Karaoke ON/OFF, drag = move (position is remembered), long-press = bring Karaoke Lab to the front. Hide it from the header button or the notification's **Hide overlay**.
- Anti-feedback A/B (0 ms added latency, saved across restarts): Freq Shift `OFF/+2/+4/+6 Hz` with Split (>1.1 kHz) or Full band (default Split +4 Hz), Auto-Notch AFS (default ON, **Clear Notches**, live notch list), Cabin LPF 7 kHz (default ON), Phase Flip (default OFF).
- Car Mode now only **rebases** AK7739 Time Alignment (C=32: removes the common minimum delay of the 4 main speakers, ~4 ms, stereo imaging kept) and restores the exact saved values on every exit path. Auto Echo Mask is OFF by default.
- **Music Reject `Low / Med / High`** (Simple view, saved across restarts) sets the Noise Gate to -32 / -26 / -20 dB (default Med). Music leaking through an idle mic: go up. Quiet singing cut off: go down. It is the same value as the Advanced *Noise Gate* slider.
- **Vocal Removal** tries **root capture** first (no dialog, works with Spotify), then falls back to the Android capture dialog, which Spotify opts out of. While root capture runs, the player is normally routed into the app instead of the speakers, and returns to them by itself when capture stops.
  - Check in the car: `adb logcat -s DUDU_VR DUDU_VR_ROOT` should show `AudioPolicy registered: mode=R` and `Root capture connected`. The helper also logs to `/data/local/tmp/dudu_vr_root.log`.
- ADB: `adb shell am start -n com.dudu.karaokelab/.MainActivity --es autorun overlay_on|overlay_off|karaoke_on|karaoke_off|karaoke_toggle|advanced|simple`
