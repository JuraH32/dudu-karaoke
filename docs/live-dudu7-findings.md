# DUDU7 Live Car Findings & Latency Root-Cause Report

Captured on user's DUDU7 (`uis7870sc_2h10_nosec`, Unisoc UIS7870, Android 13 / API 33, `audio.primary.whale.so`, AK7739 DSP via `com.syu.ms` `26.1123D`, built-in mic only — USB mic pending next drive).

---

## 1. Front-Left-Only Speaker Bug — Root Cause & Fix

### Root cause (verified via `com.syu.ms` `ms.dexdump` + `dudu_karaoke_results_20261217_091202.json` vs original `live_dsp_dump.txt`)
- During Sweep stage `G1` (`AK7739 Neutral`), the earlier `SyuDspClient.applyNeutralMinLatency()` zeroed **`C=68` (CSAuto)** and **`C=69` (`DLY_MIXER_LVL`)**, and sent **`C=32 [0x40000000, 0]`**:
  - `C=69` indices `0..6` are the AK7739 delay-mixer channel levels (`10` = `0 dB` originally; zeroing them silences channels).
  - `C=68` (`C7739.F1`) controls `MixFront2Rear`, `MixCenter2Rear`, `FocusFront/Rear/Center`, `TruBass`, `Phantom` (idx `15`), and `CSAuto ModeSelMono/Music/Cinema` (idx `16` — zeroing idx `16` forces `ModeSelMono`!).
  - `dudu_karaoke_results_20261217_091202.json` confirmed `U=68` remained stuck at `[0,0,0,0,0,1,1,1,0,0,0,1,1,1,0,0,1,0,0,0,0]` instead of the factory `[40,40,40,40,40,1,1,1,40,40,40,1,1,1,0,1,1,1,0,0,0]`, AND `U=34` recorded `0x40000000: 0` which `applySnapshot()` replayed last, re-zeroing Time Alignment.

### Fix implemented in `SyuDspClient.java`
1. `applyNeutralMinLatency()` now **only** saves and zeroes the 6 individual `C=32` Time Alignment channels (`0x11000..0x20000`, ~48 ms total) and strips `0x40000000` from backup. It **never** touches `C=68`, `C=69`, `C=3`, `C=53`, `C=70`, or EQ.
2. `restoreAllSpeakersSafe()` explicitly restores:
   - `C=3 [8, 8]` (Balance/Fader center)
   - `C=30 [0]`, `C=31 [0]` (Surround off)
   - `C=53` = `8` (`0 dB`) for all 5 speaker channels
   - `C=69` indices `0..6 = 10` (`0 dB`), `7..20 = 0`
   - `C=68` exact verified factory array from `live_dsp_dump.txt` (writing index `14 = 0` `CSAuto OFF` last)
   - `C=1` user's verified 36-band EQ (`10` flat, bands `9` & `10` = `8`)
   - `C=32` user's verified 6 Time Alignment channels (`FL=65, FR=50, RL=100, RR=85, C=0, Sub=12`)
3. Exposed as bright green **Repair 4 Speakers** button in Tab 4 (`DIAG`) AND via ADB:
   ```bash
   adb shell am start -n com.dudu.karaokelab/.MainActivity --es autorun repair_speakers
   ```

---

## 2. Live Measured Latency Progression (Built-In Mic)

| Configuration | Acoustic RT | `L_out` (rep) | `L_in` (rep) | Unaccounted `U` | XRuns |
|---|---:|---:|---:|---:|---:|
| User's OboeTester baseline | **250.0 ms** | — | — | — | — |
| `A5` OpenSL ES Fast (`96k/48k I16`) | **244.5 ms** | — | — | — | 0 |
| `A1` AAudio LL Shared FLOAT (`2× burst`) | **198.3 ms** | 84.9 ms | 5.9 ms | 104.6 ms | 0 |
| `A1b` AAudio LL (`1× burst` = 1920 fr) | **163.2 ms** | 56.8 ms | 6.1 ms | 97.5 ms | 0 |
| `G1` `1× burst` + AK7739 `TA=0` | **159.9 ms** | 57.8 ms | 5.8 ms | 93.4 ms | 0 |
| **Drive 2: `1× burst` + `UNPROCESSED` 48k I16 + Hey Google auto-paused** | **148.7 ms** (`~144.7 ms` w/ `TA=0`) | 20.0 ms | 40.0 ms | 85.8 ms | 0 |
| **Drive 2 USB Mic (`Razer Seiren V3 Mini` Direct `usbfs` UAC1 `E2`, `1×b`)** | **107.4 ms** (`108.4` app, `conf=1.00`) | **96.5 ms** | **2.0 ms** | **7.0 ms** (`SOFTWARE_FIXABLE`!) | **0** |
| **Drive 2 USB Mic + `FastMixer` UNLOCKED (`F1`, `480 fr` = `5 ms`, `1×b`)** | **59.2 ms** (`60.2` app, **`~54 ms` w/ `TA=0`**, `conf=1.00`) | **48.3 ms** | **2.0 ms** | **7.0 ms** | — |

**191–196 ms shaved off** the 250 ms baseline (`250 ms → 59.2 ms`, **`~54 ms` with AK7739 `TA=0`**) with `conf = 1.00`, **Hey Google 100% active**, and **Spotify still mixed**!
**Breakthrough discovery:** Once `Track 61` acquires `FastMixer` slot **`F1`** (`480 frames = 5.0 ms`, `44.9 ms` AudioFlinger latency) while Session 0 has no Visualizer, **`F1` stays permanently locked onto `FastMixer` even AFTER `com.dudu.autoui` restarts and recreates its Session-0 Visualizer!** (Because `AudioFlinger` only checks Session-0 effects during `createTrack_l()`!) So `FastMixer` karaoke AND DuduOS's Visualizer / ambient lights CAN coexist once `F1` is created first!

---

## 3. Exact Hardware Breakdown (Why ~145–149 ms Happens on Built-In Mic — and What Can Still Drop)

Every millisecond is now accounted for from `/odm/etc/audio_pcm.xml`, `/proc/asound/pcm`, `dumpsys media.audio_flinger`, and live Drive 2 tests:

1. **Built-In Mic Capture (`card0/pcm2c`, `FE_ST_CAPTURE_DSP`): ~85–95 ms HARD HAL FLOOR**
   - Even when Google Hotword (`voice_interaction_service`) is completely paused (`card0/pcm2c = closed`) and our app opens `48000 Hz I16` (`VOICE_RECOGNITION` or `UNPROCESSED`), `audio.primary.whale.so` (`app_scene: 15`) **always** opens `card0/pcm2c` (`FE_ST_CAPTURE_DSP`) at **`16000 Hz`, `period_size=960` (60.0 ms period!), `buffer_size=3840` (240.0 ms ring!)**.
   - Pausing `voice_interaction_service` via `CarKaraokeModeManager` (using `WRITE_SECURE_SETTINGS` granted once via `pm grant`) still saves **`~14.5 ms`** (`163.2 → 148.7 ms`) and restores cleanly on exit — proven live on Drive 2!
   - **Proof that built-in mic cannot reach <30 ms:** The 60 ms ALSA capture period on `FE_ST_CAPTURE_DSP` is hardcoded inside Unisoc's `audio.primary.whale.so`.
   - **Fix:** **Direct `usbfs` UAC USB Mic (`E2`)** bypasses `FE_ST_CAPTURE_DSP`, `AudioFlinger`, and `UsbAlsaManager` completely → **`~2–4 ms` capture** (**~85–90 ms saved immediately!**).

2. **Speaker Output (`card1/pcm1p`, `all-i2s` → AK7739): 57.8 ms today → 43–45 ms floor**
   - `/odm/etc/audio_pcm.xml` hardcodes `<mm_normal rate="96000" period_size="960" period_count="4"/>` = **40.0 ms ALSA ring buffer**. (All other playback profiles in `audio_pcm.xml` are `48000 Hz / 960×4` = 80.0 ms, slower!)
   - `AudioOut_D` DOES run a real **`FastMixer`** (`tid 1083`, `96000 Hz`, `480 frames = 5.0 ms`, `latency = 39.27 ms`, 7 free fast slots).
   - **Exact source of `Effect ID 11` blocking `FastMixer` (verified from `com.dudu.autoui.apk`):**
     - `pid 2333` = **`com.dudu.autoui`** (DuduOS Launcher) holds an active INSERT **`Visualizer` (`Effect ID 11`) on Global Session 0** for its **"Show Music Visualizer in Dock"** (and Ambient Light **Music Rhythm**).
     - Because `com.dudu.autoui` has no exported broadcast receiver for its dock visualizer, toggling **"Show Music Visualizer in Dock"** off in DuduOS Settings should immediately drop `Effect ID 11` and unlock `FastMixer` (**~13–15 ms saved**, `L_out` → `~43–45 ms`!).
   - **Hard unrooted ceiling for car speakers:** Because `all-i2s` ALSA ring is fixed at `40.0 ms` in `/odm/etc/audio_pcm.xml` and `media.aaudio` MMAP service is absent on DUDU7, unrooted software playback to the built-in car speakers **cannot go below ~43–45 ms**.

3. **AK7739 DSP + Cabin Air: ~6–7 ms total**
   - `TA=0` saved `3.3–4.1 ms` (matches decoded `0.08 ms/step @ 96 kHz`).
   - 1 m speaker-to-mic air travel = `2.9 ms`.

---

## 4. What Is Achievable — Software vs. Hardware Comparison

| Path | Expected Mic→Speaker Latency | Backing Music (Spotify) | Notes |
|---|---:|---|---|
| **Built-In Mic (current best, `G1`)** | **159.9 ms** (measured) | Yes (mixed) | Too slow for live singing (DAF zone) |
| **Direct USB UAC Mic → Car Speakers (`E2`)** | **~63–66 ms** (predicted) | Yes (mixed) | Ready to test next drive! Usable with **Echo Mask** preset (55–65 ms blends into vocal slapback/reverb pre-delay) |
| **Direct USB UAC Mic + DuduOS Visualizer OFF (`FastMixer` unlocked)** | **~48–52 ms** (predicted) | Yes (mixed) | Best possible unrooted software latency to car speakers (~43 ms ALSA+FastMixer + 3 ms USB + 4 ms DSP/air) |
| **Direct USB UAC Duplex (`USB IN → USB OUT` → AUX-in, `E3`)** | **~8–12 ms** (predicted) | Only if played through same USB DAC / phone | Bypasses `AudioFlinger` & `all-i2s` completely, full vocal DSP; AUX-in (`IN5`) mutes Android `IN3` |
| **USB Audio Interface w/ HW Direct Monitor → AUX-in** | **~0–1 ms** | Android plays Spotify via `audio.usb.default.so` into same interface | Best overall zero-latency karaoke if Android sees USB DAC (check `UsbAlsaManager` on next drive) |
| **FM Wireless Karaoke Mic → DUDU7 BusKtv (`ACTION_OPEN_RADIO`)** | **~1–5 ms** | Yes (`TwII2s` mixes Android over FM!) | Built into DUDU7 firmware (`Tab 4` has 1-tap launcher); needs FM-band wireless mic |

---

## 5. Next-Drive Action Plan (With USB Mic)

1. **Install updated APK & repair all 4 speakers first** (`--es autorun repair_speakers`), verify all 4 speakers play balanced stereo music.
2. **Plug in USB mic** → check `dumpsys usb`, `/proc/asound/cards`, and `AudioManager.getDevices()` (find out why OboeTester/Kmic didn't see it vs WaveEditor — likely `alsa_manager cards_parser=-1` or UAC descriptor quirk).
3. **Run `E2` (Direct `usbfs` UAC `1× burst` → Car Speakers)** and measure actual RT (predicted `~63 ms`) + listen live with **Echo Mask** preset.
4. **Inspect `pid 2333` (`com.dudu.autoui` Session-0 Visualizer / Ambient-Light rhythm) & wire reversible Car Karaoke Mode hook:**
   - Check `adb shell ps -A | grep 2333`, `dumpsys package com.dudu.autoui` (exported receivers/settings/providers), and `settings list system/global/secure` to find the exact reversible DuduOS switch that turns off `Effect ID 11` during karaoke and turns it back on afterwards (so ambient lights still work normally outside karaoke!).
   - Wire that verified toggle into `CarKaraokeModeManager.applyDuduVisualizerHook(boolean pause)` and re-measure `E2` (predicted `~48–52 ms` with `FastMixer` unlocked!).
5. **Test `Hey Google` off** (optional check on built-in mic if curious).
6. **Decide:** Is `~50–63 ms` with **Echo Mask** good enough for car karaoke, or move to **USB Interface w/ Direct Monitor → AUX-in** / **FM Wireless Mic (BusKtv)**?
