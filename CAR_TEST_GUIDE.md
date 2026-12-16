# DUDU7 Car Testing Guide — Karaoke Lab (`com.dudu.karaokelab`)

## 1. Connect & Install on DUDU7
Once your Mac and DUDU7 are on the same hotspot/Wi-Fi:
```bash
cd /Users/jura_hostic/Documents/repos/dudu-karaoke
adb connect 172.20.10.2:5555          # or your DUDU7's Wireless ADB IP:port
./scripts/dudu_adb_diag.sh install    # installs APK + grants RECORD_AUDIO
```

## 2. Before Testing in the Car
1. Put the DUDU7 audio source on **Android Player** (e.g., pause Spotify/YouTube so the AK7739 DSP is on `IN3`, not FM radio or BT).
   - Because the package is `com.dudu.karaokelab`, `com.syu.ms`'s `ignore_audio_app.txt` (`%com\.dudu\..`) will **never** interrupt or duck your music when singing later!
2. Set car speaker volume to roughly **45–55%** (loud enough for the mic to clearly hear the 250 ms chirp without clipping).
3. Keep the cabin reasonably quiet (AC fan low) during latency tests.

## 3. Recommended 5-Minute Car Test Procedure
1. **Sanity Check (5 s):** Open **Karaoke Lab → TESTER** tab and tap **Self-Test** to confirm the native FFT analyzer runs cleanly on the UIS7870 (`PASS`).
2. **Built-in Mic Full Sweep (~75 s):**
   - With **no USB mic plugged in** (or with Built-in Mic selected), tap **`▶▶▶ Full Sweep (~80s)`**.
   - It automatically tests:
     - **Stage A (Backends):** AAudio Low-Latency Shared, AAudio Exclusive, AAudio MMAP=NEVER (legacy), AAudio Perf=NONE baseline, OpenSL ES Fast (2-buf), Java `AudioTrack` LL + `AudioRecord`
     - **Stage B (Input Presets):** `VOICE_PERFORMANCE` (Android karaoke preset), `UNPROCESSED`, `VOICE_RECOGNITION`, `GENERIC (MIC)`, `CAMCORDER`, `VOICE_COMMUNICATION` (negative control)
     - **Stage C (Output Usage):** `GAME`, `MEDIA`, `NAV_GUIDANCE`, `SONIFICATION`
     - **Stage D (Format/Rate/Buffer):** `1× burst`, `PCM_I16`, stereo input (HAL channel-mask match), 48 kHz vs 44.1 kHz
     - **Stage F (Topology):** Mode A single-callback Full-Duplex
     - **Stage G (DUDU7 AK7739 DSP):** Snapshots your Time Alignment & EQ, temporarily zeroes TA/Surround/EQ/Loudness, re-measures, and **automatically restores** your exact DSP profile!
3. **USB Mic + Direct UAC Bypass Sweep (~60 s):**
   - Plug in your **USB microphone** (or USB audio interface/dongle) to a DUDU7 USB port.
   - Go to **LAB** (or **DIAG**) and tap **Grant USB Perm** so the app can claim the USB device directly via Linux `usbdevfs`.
   - Back on **TESTER**, tap **`▶▶ Quick Sweep (~30s)`** (or Full Sweep) — Stage E automatically compares:
     - `E1`: USB Mic through Android's USB Audio HAL → Car Speakers
     - `E2`: **Direct USB UAC Isochronous (`usbdevfs`, ~2–4 ms mic capture, bypassing Android USB HAL completely!)** → AAudio Car Speakers (both in-callback reaping & dedicated thread)
     - `E3` *(if USB audio interface/combo dongle)*: **Direct USB UAC IN → Direct USB UAC OUT** (~4–8 ms total — you can even patch its line-out into DUDU7 AUX-in to test AUX latency!)
4. **Capture Unisoc HAL Dumps (while streaming):**
   - Go to **LIVE** or **LAB**, make sure an engine is running, and run on your Mac:
     ```bash
     ./scripts/dudu_adb_diag.sh dump
     ./scripts/dudu_adb_diag.sh pull
     ```
   - Send/share the `car-captures/<timestamp>/` folder (especially `dudu_karaoke_summary_*.txt`, `dudu_karaoke_results_*.json`, `audio_flinger.txt`, `audio_policy_configuration.xml`, `hw_params.txt`, `props_audio.txt`) back in chat!

## 4. How to Read the Verdict Immediately on Screen
The **Decomposition Bar** splits Total Round-Trip Latency into `Out (HAL) + In (HAL) + Air (~2.9 ms) + Unaccounted (U)`:
- **`< 25 ms` total:** Software karaoke works great! Tap **Use** on the winning row and sing on the **LIVE** tab over Spotify/YouTube.
- **`25–45 ms` total:** Borderline usable — try enabling **Reverb** + **Slapback Echo** on the LIVE tab to mask the slight delay.
- **`U >= 40 ms` across BOTH built-in AND Direct USB UAC:** Proves the delay is trapped below Android's HAL (Unisoc output HAL / I2S / MCU / AK7739 path) and no Android software API can remove it → hardware options are:
  1. **Wireless FM-transmitter mic into DUDU7's built-in FM tuner** (FYT firmware's own `BusKtv` design — zero Android latency),
  2. **External mic preamp/mixer into AUX-in** (verify AUX latency with `E3` USB-out → AUX-in), or
  3. **External analog mixer after the head unit**.
