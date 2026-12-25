# DUDU7 Karaoke Lab

**Ultra-low-latency live car karaoke for Android car head units (optimized for DUDU7 / FYT UIS7870, works on general Android 10–14 head units & phones).**

Standard Android mic-to-speaker monitoring on car head units suffers from **150–400 ms** of round-trip latency — making live singing almost impossible because your own voice echoes back a beat late. **DUDU7 Karaoke Lab** bypasses Android's slow USB audio HAL using direct `usbfs` isochronous UAC1/UAC2 capture, locks onto Android's `FastMixer` (`F1`), optionally shrinks the DUDU7 ALSA output ring to 4 ms (non-persistent, safe across reboots), and adds a full real-time C++17 vocal DSP chain — achieving **~13–17 ms wired** or **~38–42 ms with wireless microphones**, with **no external hardware mixer or AUX cable required**.

Free and open source under the [MIT License](LICENSE).

---

## Key Features

- **Direct USB UAC1/UAC2 Mic Bypass (`E2`, Single or Dual USB Mic):** Claims one or **two** USB mics / USB audio adapters directly on separate USB ports via Android `UsbManager` + Linux `usbdevfs` isochronous URBs in C++17, bypassing Android's slow `AudioRecord` USB HAL (~2–4 ms USB input latency) with independent drift servos and **independent per-mic noise gates** (so an idle 2nd mic stays muted and adds zero feedback bleed).
- **4 ms HAL Low-Latency Mode (DUDU7 / FYT UIS7870):** Non-persistent, crash-safe bind-mount of `/odm/etc/audio_pcm.xml` (`192×2` @ 96 kHz = 4 ms ALSA ring, `FastMixer F1 = 6.1 ms`, 0 underruns). Never flashes or modifies `/odm` or `/system` — a hard reboot restores stock firmware cleanly, and optional laptop-free auto-re-enable restores 4 ms mode on boot.
- **One-Tap Auto-Calibrate Best Latency (`Advanced → ENGINE` or `TESTER`):** Runs an adaptive multi-stage acoustic chirp sweep across Direct USB UAC (`NAV_GUIDANCE`, `GAME`, `MEDIA`, 1×/2× burst), AAudio (`Low-Latency`, `MMAP`, `FLOAT`/`I16`, `VOICE_PERFORMANCE`/`UNPROCESSED`/`VOICE_RECOGNITION`, Mode-A Full-Duplex), OpenSL ES, Java Fast, and AK7739 Time-Alignment rebase — then automatically picks, applies, and saves the lowest-latency stable config for your specific head unit.
- **Independent Music Volume Slider (Spotify / YouTube / etc.):** Uses per-session `DynamicsProcessing` to duck music apps smoothly even on FYT head units that hard-lock `STREAM_MUSIC` volume to 36/36, while keeping your karaoke mic on `USAGE_NAV_GUIDANCE` (`STREAM_SYSTEM`) at full clarity.
- **Live STFT Vocal Removal (0 ms added to mic):** Real-time 48 kHz stereo STFT center-cut + band-limited Mid-Side vocal remover (`130 Hz – 8.5 kHz`, preserving kick/sub-bass and hard-panned stereo instruments) with an automatic mono-track safeguard. Includes a uid-0 `AudioPolicy` `LOOP_BACK` capture helper that works with **Spotify** (even when Spotify sets `AUDIO_FLAG_NO_MEDIA_PROJECTION`) plus automatic `MediaProjection` fallback for non-root devices.
- **Zero-Latency Car Anti-Feedback Suite:**
  - Split-band (>1.1 kHz) Niemitalo Hilbert **Frequency Shifter** (+2 / +4 / +6 Hz, zero low-end vocal pitch warble)
  - 11-slot dynamic **Multi-Notch Auto Feedback Suppressor (AFS)** with vibrato veto & harmonic protection
  - Adaptive **Music-Reject Noise Gate** (`Low / Med / High`) with treble-burst recovery for duets
  - 4th-order HPF (170 Hz), 7 kHz cabin LPF, soft compressor/limiter, Polarity Flip, and HowlGuard safety limiter
- **Minimal-Interference DSP Save & Restore (AK7739 / `com.syu.ms`):** Only rebases Time Alignment (`C=32`) — plus optional **Speaker Zone** (`C=53`: `All` / `Rear Focus` / `Rear Min-Front`) to bias sound toward rear passengers — while Karaoke Mode is ON. Never wipes your EQ, crossover, or surround settings, and automatically restores your exact saved settings when Karaoke Mode turns OFF (including crash/process-death recovery). Also includes zero-latency **Mic Output L/R Pan** for external stereo channel-splitting setups.
- **Driver-Friendly Simple UI + Floating Quick-Toggle Pill:** Clean one-screen Simple mode (`ON/OFF`, `Mic Volume`, `Music Volume`, `Vocal Removal`, `Echo / Reverb`, `Effects`, `Music Reject`, collapsible `Anti-Feedback`), plus a draggable `🎤 ON / 🎤 OFF` floating overlay you can place anywhere on screen (including the very top edge) over Spotify, YouTube, or Maps.

---

## Latency Breakdown (Measured on DUDU7 / UIS7870)

| Setup | Total Heard Latency | Notes |
|---|---:|---|
| Stock Android `AudioRecord` → `AudioTrack` | ~150–350 ms | Unusable for live singing |
| Karaoke Lab `E2` (Direct USB UAC → FastMixer F1, stock 40 ms HAL) | ~55–60 ms (wired) / ~85 ms (wireless) | Unrooted, plug-and-play |
| Karaoke Lab `E2` + **4 ms HAL (`192×2`)** + AK7739 TA Rebase | **~13–17 ms (wired)** / **~38–42 ms (wireless)** | Feels live & natural even with wireless mics |

---

## Hardware Setup

1. **USB Microphone or USB Audio Adapter (1 or 2 devices):**
   - Any standard UAC1/UAC2 USB microphone or USB sound card works (development and testing were done with an Axagon ADA-12 / TI PCM2902 adapter, mentioned only as a tested example — not a specific recommendation).
   - Plug into one of the head unit's USB data ports. To connect **more microphones at once**, plug a **second** USB mic or USB audio adapter into another USB data port — Karaoke Lab detects it automatically (even two identical adapters by device path), gives **Mic 2** its own volume slider and independent noise gate, and keeps Mic 1 running uninterrupted if Mic 2 is unplugged.
   - If using wireless handheld microphones, plug the wireless receiver's 3.5 mm output into the USB adapter's **Mic In** jack.
2. **Volume & Gain Tip (Prevents Feedback!):**
   - Keep **Mic Volume** near **`0 dB`** (the default) and adjust **Music Volume** down to balance your voice against Spotify/YouTube instead of boosting mic gain.
   - If using 2 microphones on a shared receiver, mute the unused mic when only one person is singing (saves 4–5 dB of Gain-Before-Feedback).

---

## Installation

### Option A: Download Pre-Built APK (Easiest)
Download `dudu-karaoke-lab.apk` from the [**Latest Release**](https://github.com/JuraH32/dudu-karaoke/releases/latest) and install it directly on your head unit, or via ADB:
```bash
adb install -r --no-incremental dudu-karaoke-lab.apk
```

### Option B: Build from Source
Requirements: Android SDK (`platform-33` or newer, `build-tools 35.0.1`), Android NDK (r26+), JDK 17+.
```bash
git clone https://github.com/JuraH32/dudu-karaoke.git
cd dudu-karaoke
./build.sh
# Output: build/out/dudu-karaoke-lab.apk (arm64-v8a + armeabi-v7a, signed & verified)
```

Run the host C++17 DSP unit & sanitizer test suite (macOS / Linux):
```bash
clang++ -std=c++17 -O2 -g -fsanitize=address,undefined -pthread -Icpp tests/host_dsp_test.cpp -o /tmp/host_dsp_test && /tmp/host_dsp_test
```

---

## Quick Start Guide

### 1. First Launch & Permissions
1. Plug in your USB mic / USB audio adapter and open **Karaoke Lab**.
2. Grant **Microphone** permission and accept the **USB Device** permission prompt (check *"Always open"* so it auto-connects on boot).
3. Tap **🎤 KARAOKE OFF → ON** and speak into the mic.

### 2. Run Auto-Calibration (Recommended for Any Head Unit)
1. Tap **`ADVANCED ›`** in the top-right header.
2. Go to **`ENGINE`** (or **`TESTER`**) and tap **`⚡ Auto-Calibrate Best Latency`**.
3. Pause any music, set car speaker volume to ~45–55%, and hold the mic ~0.5–1.0 m from a speaker.
4. The app runs an adaptive acoustic chirp sweep across all supported backends (Direct USB UAC `NAV`/`GAME`/`MEDIA`, AAudio, OpenSL ES, Java Fast, 1×/2× bursts, and AK7739 TA rebase), ranks every stable car-speaker path (penalizing xruns), and **automatically applies and saves the lowest-latency winner** for all future launches.

### 3. Enable 4 ms Low-Latency HAL (DUDU7 / FYT UIS7870)
On DUDU7 head units (`ro.debuggable=1`, `ro.adb.secure=0`), you can drop output latency by ~36 ms **without flashing or modifying system partitions**:

**One-time setup (enables laptop-free 1-tap & auto-boot recovery):**
```bash
adb connect <HEAD_UNIT_IP>:5555
adb root
adb shell setprop persist.adb.tcp.port 5555
```
After that one-time command:
- Tap **`4ms HAL`** in the app header (or let `BootReceiver` re-enable it automatically on cold boot).
- Everything runs via a non-persistent `mount --bind` of `/odm/etc/audio_pcm.xml` (`192×2` @ 96 kHz). Deep sleep preserves it for days; a hard reboot cleanly reverts to stock firmware if anything ever goes wrong.
- Optional security: toggle the loopback ADB firewall in `Advanced → DIAG` so port 5555 only accepts local `127.0.0.1` connections.

### 4. Using the Simple Screen (Daily Driving / Singing)
- **KARAOKE ON / OFF:** Turns live mic monitoring, AK7739 minimal Time-Alignment rebase, and Spotify ducking ON/OFF together.
- **Mic Volume (`0 dB` default):** Keep near `0 dB` to avoid cabin feedback; lower the **Music Volume** slider instead when music is too loud.
- **Music Volume:** Independently ducks Spotify / YouTube / media players while Karaoke Mode is ON.
- **Vocal Removal (`0–100%`):** Drag to `75–100%` and release to carve out lead vocals in real time (zero latency added to your mic!). On DUDU7 with `persist.adb.tcp.port=5555`, this automatically captures Spotify via the uid-0 `AudioPolicy` helper; on other devices it falls back to Android's `MediaProjection` capture dialog.
- **Music Reject (`Low / Med / High`):** Sets the idle noise-gate threshold (`-32 / -26 / -20 dB`) so the mic stays silent when nobody is singing while opening cleanly for solo or 2-mic duets.
- **Effects (`Dry / Light Room / Hall`) & `Echo / Reverb`:** Subtle room reverb / slapback (defaults to `Dry`).
- **Floating Overlay (`FLOAT` button):** Shows a draggable `🎤 ON / 🎤 OFF` pill over Spotify / YouTube / Maps. Single tap toggles Karaoke Mode; long-press brings Karaoke Lab to the front; drag it anywhere (including the top bar).
- **Speaker Zone & Channel Mixing (Back-Passenger Karaoke):**
  - On DUDU7 head units, Android's internal speaker bus (`all-i2s`) is strictly **2-channel stereo (`L/R`)** — both Spotify and Karaoke Lab are mixed into one stereo stream before entering the AK7739 DSP, which then drives `FL/FR/RL/RR/C/Sub`. Because of that hardware bus, **sending music to all speakers while sending ONLY the mic to the rear speakers is not possible in software alone** (it would require a multi-zone AAOS audio bus or a 4-channel external amp fed by a separate USB DAC for rear channels).
  - What *is* supported right now:
    - **AK7739 Speaker Zone (`C=53`: `All` / `Rear Focus` / `Rear Min-Front`):** Attenuates `FL`/`FR`/`Center` while leaving `RL`/`RR` untouched (moves both music + singing toward the back passengers and adds +4 to +8 dB extra feedback headroom up front; exact saved `U=53` gains auto-restore on exit/crash).
    - **Mic Output L/R Pan (`Left` / `Center` / `Right` in `Advanced → ENGINE`):** Zero-latency stereo panning of the vocal output for external L/R channel-splitting setups.

---

## Troubleshooting

| Symptom | Cause & Fix |
|---|---|
| Feedback / whistling in the car | Keep **Mic Volume** around `0 dB` (lower **Music Volume** instead). Expand **Anti-Feedback** on the Simple screen and ensure **Shift `+4 Hz` (Split)**, **Auto-Notch (AFS)**, and **7 kHz Cabin LPF** are ON. |
| Mic picks up music when nobody is singing | Switch **Music Reject** from `Med` to `High` (`-20 dB`). |
| Vocal Removal says `NO MUSIC · RETRY` | Make sure music is actively playing (not paused) before releasing the Vocal Removal slider. |
| Vocal Removal says `MONO BYPASS` | The current song is mono — center-cut would silence the whole song, so it safely bypasses until a stereo track plays. |
| Spotify audio stuck muted after a crash | Open `Advanced → DIAG` and tap **Restore Music Audio** (the app also auto-recovers on next launch via its crash-safe AppOps journal). |
| Latency feels high after a cold boot | Tap **`4ms HAL`** in the header (or run the one-time `persist.adb.tcp.port 5555` command above for automatic cold-boot recovery). |

---

## Project Structure

```text
cpp/
  engine_usb_uac.cpp   Direct usbdevfs UAC1/UAC2 capture + AAudio FastMixer F1 output
  engine_aaudio.cpp    AAudio dual-callback & Mode-A full-duplex engine
  engine_opensl.cpp    OpenSL ES fast-path engine
  vocal_dsp.h          NoiseGate, Compressor, HPF/LPF, FeedbackShifter, Reverb/Slap, HowlGuard
  afs_detector.h       11-slot FFT Auto Feedback Suppressor with vibrato veto
  vocal_remover.h      48 kHz stereo STFT center-cut + band-limited M/S vocal remover
  latency_dsp.h        Log-chirp & MLS acoustic round-trip latency correlator
  jni_bridge.cpp       JNI bridge with lifecycle-owned telemetry snapshots
src/com/dudu/karaokelab/
  MainActivity.java              Simple & Advanced UI, Auto-Calibrate, lifecycle management
  KaraokeService.java            Foreground audio/overlay/replay service
  audio/SweepRunner.java         Multi-stage adaptive latency sweep & best-config selector
  audio/VocalRemoverSession.java Root AudioPolicy + MediaProjection vocal removal session
  audio/RootAudioCaptureMain.java uid-0 LOOP_BACK AudioPolicy capture helper
  audio/MusicSessionDucker.java  Per-session DynamicsProcessing music volume slider
  mode/LowLatencyHalEnabler.java Non-persistent 4 ms audio_pcm.xml bind-mount enabler
  mode/CarKaraokeModeManager.java Minimal-interference AK7739 TA save/restore
  ui/FloatingKaraokeOverlay.java Draggable quick-toggle overlay pill
tests/
  host_dsp_test.cpp              Host C++17 DSP & concurrency test suite (ASan/UBSan/TSan)
```

---

## License

MIT License — see [LICENSE](LICENSE). Free to use, modify, and share.
