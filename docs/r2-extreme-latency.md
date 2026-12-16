# R2: Extreme latency hunt on DUDU7 (UIS7870 / Android 13 / AK7739): what works, what doesn't, what to try next

Task `task_70f7896a7b9a`. Date: 2026-12-16.
Inputs: the decompiled `com.syu.ms` smali (`/tmp/dudu7-research/ms`, same APK as `ms.dexdump`), the existing app source (`dudu-karaoke/src`, `cpp`, `scripts`), the three earlier reports in `dudu-karaoke/docs/`, the sibling report `r2-usb-waveeditor.md`, AOSP source history and web search.
This report covers only what the earlier reports don't.

Tags:
- **[CODE]**: read directly from `com.syu.ms` smali in this session (file:line given).
- **[AOSP]**: AOSP framework behaviour, backed by source or commit history.
- **[HIGH] / [MED] / [LOW]**: inference.
- **[DEVICE]**: only a measurement on the car can settle it.

---

## 0. Bottom line

1. **The best karaoke path needs no Android capture at all: a USB audio interface with hardware direct monitoring, feeding AUX-in.** [HIGH, needs AUX-in on the harness]
   - The mic goes into the interface, the interface's direct-monitor knob mixes it with the USB playback, and the interface's line out goes to DUDU7 AUX-in (IN5).
   - Android sends Spotify/YouTube to the USB interface as a normal USB DAC.
   - Mic latency is about 0 ms analog plus the AK7739 (≤ 1–2 ms with Time Alignment at 0). Music latency doesn't matter for karaoke: only the mic-to-ear loop does.
   - Spotify keeps playing because it is routed to the USB device.
   - About €40–100 (Behringer UMC22/UMC202HD, Focusrite Scarlett Solo, or any "zero-latency direct monitor" interface).
2. **FM wireless mic into the tuner: the firmware hook is open to us.** [CODE]
   - The `com.syu.ms` BusKtv receiver is **registered unconditionally at boot and exported**. Any app, or `adb shell am broadcast`, can trigger it: `com.action.ACTION_OPEN_RADIO --ei extra_radio_frequence 8800`.
   - This **corrects `research-dudu7.md` §0.5/§7.6**, which said it needs `com.aske.carktv.xz` installed. That package only adds a "foreground app" auto-trigger.
   - In KTV mode the AK7739 **mixes Android audio over the radio source through a second I2S ("TwII2s")**. So mic (FM, ~0 ms) plus backing track from Android both play.
   - Open risk: an app that requests audio focus (Spotify) may make `com.syu.ms` switch the source back to "player" (IN3), which kills the FM mic. Our own `com.dudu.*` app is on the ignore list and won't do that.
3. **AUX-in (IN5) mutes Android audio; radio (IN1) and BT (IN4) don't.** [CODE]
   - `C7739.a(int)` enables the dual-I2S Android mix (`J1(true)`) only when the selected input is IN1 or IN4.
   - So "USB DAC from our app → AUX" loses Spotify on the head unit, unless Spotify itself goes into the same USB device (point 1).
4. **The stream-type and usage trick (ALARM / NOTIFICATION / SYSTEM / NAV for a faster mixPort) almost certainly gains nothing.** [AOSP + CODE]
   - On Android 13 the audio policy manager (APM) strips `DEEP_BUFFER` from every non-MUSIC stream. It adds `DEEP_BUFFER` to MUSIC only when the client asked for *no* flags and `audio.deep_buffer.media` / `useDeepBufferForMedia()` is on.
   - A FAST request with USAGE_GAME already lands on the primary (FastMixer) output if one exists.
   - FYT's "navi mix" is a **DSP-side second-I2S mix that is active only while the source is radio or BT**. It is not a faster Android mixPort.
   - Still worth a 2-minute sweep, because the Unisoc APM could be patched (§2.2).
5. **The real Android-side gates are four numbers to read from `dumpsys`:**
   - (a) the primary output's HAL period: a FastMixer exists only if it is well under ~20 ms;
   - (b) the input HAL period: FastCapture only if < 12 ms;
   - (c) the native sample rate (a rate mismatch kills FAST);
   - (d) whether any `F` (fast) tracks show up at all.
   - If (a) ≥ 20 ms, no API, stream type or usage can get FAST output on this unit. Only root (HAL/props) or hardware can.
6. **`_nosec` most likely means "secure boot disabled", not "userdebug".** [LOW-MED] It does **not** imply `adb root`. Check it in 10 seconds with `getprop ro.debuggable`, `ro.build.type`, `ro.boot.verifiedbootstate` and `getenforce`.
   - If `ro.debuggable=1` or SELinux is permissive, a whole tier of levers opens up (§3.2), including the **AK7739-internal mic→DAC route (< 3 ms)** over `/dev/i2c-4`.
7. **Cheap new unrooted levers:**
   - `settings put global hidden_api_policy 1`: lets our app reflect FYT's hidden `AudioManager.setAudioSwitch2iis/setVoiceSwitch2iis` and enumerate other OEM methods.
   - `cmd power set-fixed-performance-mode-enabled true`: stable CPU clocks, so smaller buffers survive without xruns.
   - `adb pull` the Unisoc audio HAL `.so` and policy XMLs for offline key and period mining. This is the single most valuable research step left.
   - The `usb_audio_automatic_routing_disabled` check (see `r2-usb-waveeditor.md`), because point 1 depends on it.

---

## 1. New evidence from `com.syu.ms` (this session)

### 1.1 The AK7739 mixes Android over radio/BT through a second I2S, never over AUX [CODE]

`smali_classes2/module/sound/C7739.smali`:

- **`a(int src)` (L24710–25219)**:
  - computes `ch = sourceToInput[src] & 0xF`;
  - sets `mix = (ch == IN1 || ch == IN4)`, with a CarPlay/linking override (`n0/e4.l3()`, chip `N()`) that forces it off;
  - calls hidden FYT `AudioManager.setVoiceSwitch2iis(mix)` and `setAudioSwitch2iis(mix)` by reflection, falling back to `setWiredDeviceConnectionState(0x8, !mix, "", "")`;
  - then calls `J1(mix, ch)` and `G1(ch)`.
- **`J1(on, ch)` (L15688)**: logs `"TwII2sOn on:"` and writes **DSP CRAM 0xD7** (page 0x82) with selector `0` = off, `1` = second I2S mixed in, or `2` = BT variant (when `ch == IN4`).
- **`G1(ch)` (L13369)**: AK7739 control reg page 3 / 0x0A, low 2 bits. IN1/IN2 → `1`, IN3/IN5 → `2`. This is the main-input mux.
- **CHANNEL enum** (`C7739$CHANNEL`): IN1 = 0, IN2 = 1, IN3 = 2, IN4 = 3, IN5 = 4.

Consequences:

| Main source (DSP input) | Android audio heard? | Path Android takes |
|---|---|---|
| player (IN3) | Yes, as the main source | primary I2S, the normal case |
| radio / navi / tv / car.usb (IN1) | **Yes, mixed on top** | FYT framework reroutes Android output to a second I2S (`setAudioSwitch2iis(true)`), mixed in DSP (CRAM 0xD7) |
| BT music / phone (IN4) | Yes, mixed (selector 2) | same, BT variant |
| **AUX (IN5)** | **No** | `J1(false)`; Android is still on IN3, and IN3 is not selected |

- It is **[MED]** whether `setAudioSwitch2iis` moves *all* Android streams or only "audio" vs "voice" (navi/TTS) streams. The two separate method names suggest the HAL can route media and voice separately.
- **New experiment idea (E-6):** the second-I2S path may have **its own ALSA PCM and HAL buffer size**. Output latency while the source is radio (Android over TwII2s) could be smaller or larger than through IN3. Measuring it is cheap with the broadcast in §1.2.

### 1.2 BusKtv: exported, always registered, sticky [CODE]

- `n0/e4.M2()` (`bootReady`, L5977–6046) **always** calls `BusKtv.X().Y(app)`.
- `Y()` registers `ACTION_OPEN_RADIO` and `ACTION_SET_RADIO_FREQUENCE` through `o1/c.a(ctx, rcv, filter)`, which passes flag `2` = `Context.RECEIVER_EXPORTED`. On SDK < 34 it falls back to a plain `registerReceiver`, which is exported anyway.
- The `com.aske.carktv.xz` check in the `BusKtv` constructor only adds the package to `y0/j.g` (an app list) and registers a package-keyed callback that calls `R(true/false)`.

`onReceive` (L348):
- **OPEN_RADIO**:
  - if KTV is already on, it returns;
  - otherwise it saves the current source (`f = u0/b.D`), sets `BusKtv.g = true`, switches the source to radio (`u0/b.c.c(1)`), and tunes `extra_radio_frequence` (int, **MHz × 100**; the code default is `0x21FC` = 8700 = 87.00 MHz).
- **SET_RADIO_FREQUENCE**: retunes. It is ignored while KTV is on, so pass the frequency in OPEN.
- **ACTION_ClOSE_RADIO**: handled in code but **not in the IntentFilter**, so it is unreachable by broadcast. `BusKtv.g` therefore **stays true until reboot** unless the carktv package callback calls `R(false)`.
  - Side effect: the "keep Android mix unmuted" flag (§1.3) stays set.
  - Switching the source manually restores normal audio. Whether `g` itself resets on a manual switch is [DEVICE].

Trigger from the app:

```java
Intent i = new Intent("com.action.ACTION_OPEN_RADIO");
i.putExtra("extra_radio_frequence", 8800);   // 88.00 MHz, the FM mic's channel
sendBroadcast(i);                             // implicit broadcast to a runtime receiver works
```

Or from adb:

```sh
adb shell am broadcast -a com.action.ACTION_OPEN_RADIO --ei extra_radio_frequence 8800
```

### 1.3 `persist.lsec.navi_direct` decoded [CODE]

- It is read only when the platform check `g/f.n(11)` passes (C7739.smali L30446–30464), into field `J8`.
- **`t0()` (L32657), meaning "keep the Android-mix channel unmuted"**:
  - `navi_direct == 2`: true if `y0/f.R0`, `y0/f.Q0` or `y0/f.T0` (navi/voice-active flags, set from `f/a`, `f/d`, `e/f`) is set, **or `BusKtv.g`** is set;
  - `== 1`: `super.t0() || (Q0 && !T0)`;
  - else: `super.t0()`.
- **`B2(int)` (L8256) and `P1(int,double,double)` (L19255)** write DSP mixer gains at CRAM 0x65/0xCC (main) and 0x66/0xCD (second I2S). `-145.0` means mute. `P1` is driven by the master volume (`s0()` L31094).
  - When `navi_direct > 0`, the second-I2S channel's mute is decoupled from the main volume.
- **What it means:** "navi direct" means the navigation voice goes over the second I2S and is mixed in the DSP independently of the main source's volume and mute. **It is not a low-latency Android output.**
- It is a `persist.*` property, so it can't be set unrooted. It doesn't need setting anyway for the radio/KTV case, because `BusKtv.g` already satisfies `t0()` when the value is 2. **Read it** (`getprop persist.lsec.navi_direct`) to predict the KTV behaviour:
  - 2: Android stays unmuted in KTV;
  - 0/1: the Android mix may be muted except while navi is speaking [MED].

### 1.4 `extdsp_play` is the FYT "HiFi" accessory board, not for us [CODE]

- It lives in `smali/f0/b.smali` `y(boolean)` (L11132), log tag `"HiFi"`, `"setOutputIIS iis last: … ==>>> iis :"`.
- It does three things:
  - sends an MCU command 0x0E `[!on, 2]`;
  - toggles GPIO via `ToolsJni.cmd_251_Normal_Io_Set(12, !on)`;
  - calls `AudioManager.setParameters("extdsp_play=1|0")`.
- So it **reroutes Android's I2S to an external HiFi DSP/DAC module**, which DUDU7 doesn't have.
- **Verdict:** won't help, may silence output. If it's tested at all, do it only with an immediate `extdsp_play=0` restore. Low priority.

### 1.5 `C=85` OPTICAL_DIRECT only touches S/PDIF [CODE]

- `D2(int)` (L9181), then `C2()` (L8815), then a write to AK7739 control reg **page 0 / 0x0123**: `0x82` (direct) vs `0x87` (normal). That is a source select for the digital (DIT/S/PDIF) output: input directly versus DSP output.
- Analog speaker outputs are unaffected. It only matters if an external amp/DSP sits on optical/coax, and then that amp's own processing latency dominates.
- **Verdict:** no help for the speaker path. [CODE for the register; HIGH for the interpretation]

### 1.6 Other setParameters keys

- In the whole APK, `setParameters` is only called with `extdsp_play=*`, `lsecVol=*` and a generic `key=value` builder (`lsecDriverlr`, `sprd_voip_start`, as in `research-dudu7.md` §4.3).
- **`com.syu.ms` has no HAL key for latency, buffer size or fast mode.** Any such key would be in the Unisoc HAL (§3.3).

---

## 2. OUTPUT path: what decides latency on Android 13, and what is left to try

### 2.1 The gates, in order [AOSP]

1. **Does the primary output thread have a FastMixer?**
   - AudioFlinger `MixerThread` creates one when the HAL period (`mFrameCount`) is smaller than the computed normal-mixer period, which is the first multiple of the HAL period ≥ ~20 ms.
   - If the Unisoc primary output's HAL period is already ≥ 20 ms, there is **no FastMixer**, and every FAST request is denied, for every API and every stream type.
   - `dumpsys media.audio_flinger`: look for `FastMixer` / "Fast track availMask" under the primary output thread.
2. **Is the FAST request compatible?**
   - The rate must equal the HAL rate; only PCM 16/float, and stereo or mono are allowed.
   - No session ID: it drops RAW and invites effects.
   - At most 8 fast tracks (`kMaxFastTracks`). DuduOS UI clicks or nav SDKs holding fast tracks can starve us, so read "Fast track availMask".
3. **Effects:**
   - A software effect on *our* session denies FAST.
   - Global (session 0) effects on the output mix are a [MED] concern.
   - On DUDU7 the "EQ" is AK7739 hardware via `com.syu.ms`, and `com.syu.eq` is a stub, so Android-side effects are probably absent. Confirm with "Effect Chains" in `dumpsys`. `pm disable-user` of an EQ app only matters if a session-0 or per-session chain is actually listed.
4. **Client buffer:** with FAST, 1–2 bursts. Without FAST, AudioTrack's `frameCount` is at least the normal-sink period × 2–3, plus the HAL period.
5. **Downstream, invisible to Android:**
   - I2S → AK7739 SRC → DSP (TA ≤ 8–16 ms) → DAC → MCU amp;
   - plus the TwII2s path if the source isn't IN3.
   - The `U` term in the tester decomposition measures this.

`af.fast_track_multiplier` (default 2) scales the fast track buffer. It is a system property read at AudioFlinger start, so it needs root or permissive SELinux plus an `audioserver` restart.

### 2.2 Stream types / usages: probably no gain, but test once [AOSP + MED]

- **APM in `getOutputForDevices`:**
  - `if (stream != MUSIC) flags &= ~DEEP_BUFFER; else if (flags == NONE && useDeepBufferForMedia()) flags = DEEP_BUFFER`.
  - **Any FAST request is therefore never forced to deep_buffer**, and non-music streams never are either.
  - Output selection then prefers the output whose mixPort flags best match: FAST → primary or a `fast` mixPort.
  - So ALARM / NOTIFICATION / SYSTEM / SONIFICATION land on the *same* output as GAME+FAST.
- **Where a difference *could* appear on a vendor build [LOW-MED]:**
  - the Unisoc `audio_policy_configuration.xml` has a stream- or usage-specific `route`, or a separate low-latency mixPort reachable only by certain attributes (AAOS-style `bus` ports; DuduOS is phone-style, so unlikely);
  - a patched APM;
  - the FYT framework routing "voice" (navi/TTS) to the second I2S when `setVoiceSwitch2iis(true)`. That is only active on IN1/IN4 sources.
- **Car-specific downsides:**
  - RING/NOTIFICATION follow the ringer mode (may be silent);
  - ALARM/RING can be "enforced audible" or duplicated;
  - NAV and ASSISTANT can trigger DuduOS/MCU ducking.
- **Verdict:** run the sweep (E-3) once to close the question, then stay on GAME (or MEDIA).

### 2.3 Other output tricks

| Idea | Verdict | Why |
|---|---|---|
| `AudioAttributes.FLAG_LOW_LATENCY` (0x100) explicitly, Java | Same as `PERFORMANCE_MODE_LOW_LATENCY` | Builder sets it already [AOSP]. Worth one sweep row only to catch a vendor `AudioTrack` patch keyed on the flag |
| `MODE_STATIC` AudioTrack / `SoundPool` | No gain for monitoring | Static tracks can be FAST, but it's the same output path. Useful only as an **output-only probe**: a click with no capture involved (E-8) |
| `AUDIO_OUTPUT_FLAG_DIRECT` via high-res PCM (AAudio `I32`/`I24_PACKED`, 96 kHz, or > 2 ch) | Cheap probe, LOW odds | If the Unisoc policy exposes a direct PCM mixPort (HiFi/"direct_pcm"), it bypasses the mixer, but such ports usually have *large* periods. Check `dumpsys` for a `DIRECT` thread |
| `VOIP_RX` (VOICE_COMMUNICATION usage) | Avoid | 20 ms VoIP port, call routing, FYT phone-mode switching (prior reports) |
| MMAP | Only if the policy has `MMAP_NOIRQ` mixPorts | Already toggled. `dumpsys media.aaudio` settles it |
| Keep the output stream open with silence | Yes, already recommended | Avoids HAL standby and amp un-mute (`IIS=ON/OFF` uevents, `/sys/lsecinfo/i2s_ampmute_enable`) |
| Match the AK7739 rate | Small | 48 k Android → AK7739 SRC costs ~1 ms either way |
| Output via radio source (TwII2s path) | **Unknown, worth measuring** (E-6) | Different I2S, possibly a different HAL PCM/period |
| USB DAC output (Android-routed) | Usually *worse* | The `audio.usb` HAL is ~20 ms periods, plus no FAST. Our direct-UAC OUT is the better variant |

### 2.4 Global effects (session 0)

- If `dumpsys media.audio_flinger` shows an effect chain on session 0 of the primary output (e.g. a third-party "Viper/JamesDSP/Wavelet" in global mode), disable that app (`pm disable-user --user 0 <pkg>`) and re-measure.
- Otherwise it is a no-op. [MED]
- DuduOS's EQ, surround and TA are on the AK7739 (`SyuDspClient` bypass already covers them).

---

## 3. `_nosec`, root, and what adb can change

### 3.1 What `_nosec` likely means [LOW-MED]

- Unisoc board/product names carry suffixes for the security config.
- "nosec" most plausibly means **secure boot off**: images not signature-enforced, or a fuse-less dev config.
- It is a property of the bootloader chain, **not** of `ro.build.type`. NCC Group's Unisoc work shows unfused boards accept unsigned bootloaders. That is consistent, but not proof for this unit.
- **Practical meaning:** a boot-image root (Magisk patch, or the classic FYT USB `lsec_updatesh/*lsec.sh` updater-script method used on UIS7862) is *more likely* to work. `adb root` is not implied.

Check everything in one go:

```sh
adb shell 'getprop ro.build.type; getprop ro.debuggable; getprop ro.secure; getprop ro.adb.secure;
  getprop ro.boot.verifiedbootstate; getprop ro.boot.flash.locked; getprop ro.boot.secboot;
  getenforce; id; ls -l /dev/i2c-4 /dev/snd/'
adb root   # succeeds only if ro.debuggable=1
```

### 3.2 Levers by privilege level

| Privilege | Lever | Expected effect |
|---|---|---|
| **Unrooted adb** | `settings put global hidden_api_policy 1` | App can reflect FYT-added hidden `AudioManager`/`AudioSystem` methods (`setAudioSwitch2iis`, …) and list them (E-5). Reversible: `settings delete global hidden_api_policy` |
| | `settings get/put secure usb_audio_automatic_routing_disabled` | Must be **0** for the "Spotify → USB interface" hardware path (§4). Unplug and replug after changing it (see `r2-usb-waveeditor.md`) |
| | `cmd power set-fixed-performance-mode-enabled true` | Pins CPU/GPU clocks (Android 12+ CTS hook). Fewer xruns, so 1-burst buffers become usable. [MED: PowerHAL may ignore it] |
| | `cmd thermalservice override-status 0`, `dumpsys deviceidle disable`, `settings put global low_power 0` | Remove throttling and idle as jitter sources. Small |
| | `cmd appops set com.dudu.karaokelab RUN_ANY_IN_BACKGROUND allow`; `dumpsys deviceidle whitelist +com.dudu.karaokelab` | Keeps the engine alive behind other apps (e.g. while YouTube is in front) |
| | `am broadcast -a com.action.ACTION_OPEN_RADIO --ei extra_radio_frequence N` | FM-KTV mode (§1.2) |
| | `adb pull` HAL `.so`/XMLs (§3.3) | Offline discovery of HAL keys and period sizes |
| | `setprop debug.*` only | Nothing audio-relevant lives in `debug.*` on Android 13. `aaudio.mmap_policy`, `af.*` and `persist.*` are **not** shell-writable on an enforcing user build |
| **SELinux permissive** (`getenforce` = Permissive) | `setprop aaudio.mmap_policy 3`, `setprop af.fast_track_multiplier 1` + `setprop ctl.restart audioserver`, `setprop persist.lsec.navi_direct 2` | Most props become writable (except `ro.*`). Gains depend on the HAL having FAST/MMAP at all |
| | `tinymix`/`tinyplay`/`tinycap` from shell (shell uid is in group `audio`) | Read the real ALSA period and buffer sizes, the Unisoc mixer controls, and loopback controls. Diagnostic gold |
| **Root** (`adb root` or Magisk) | AK7739 over `/dev/i2c-4`: route the MIC ADC to the DAC or DSP mixer while `com.syu.ms` is idle | **< 3 ms mic monitor inside the DSP.** Spotify stays on IN3 (`research-dudu7.md` H7). Highest payoff, highest risk: needs the datasheet register map, and a wrong write can mute or damage the chain |
| | Edit `/vendor/etc/audio_policy_configuration.xml` (bind-mount via Magisk module): add `AUDIO_OUTPUT_FLAG_FAST` / smaller periods | Only if the HAL supports small periods. Find out with `tinyplay -p 240 -n 2` |

### 3.3 Offline mining of the Unisoc HAL: the highest-value research step left

These files are world-readable on user builds:

```sh
mkdir -p hal && cd hal
adb shell 'ls /vendor/lib64/hw/ /vendor/lib/hw/ | grep -iE "audio|sprd|unisoc|usb"'
adb pull /vendor/lib64/hw/ .               # audio.primary.*.so, audio.usb.*.so, sound_trigger…
adb pull /vendor/etc/ vendor_etc/           # audio_policy_configuration*.xml, audio_effects.xml, audio_param/, mixer paths, codec configs
adb pull /odm/etc/ odm_etc/ 2>/dev/null
adb pull /system/framework/framework.jar .  # FYT AudioManager patches: setAudioSwitch2iis etc.
```

On the Mac:

```sh
strings -n 4 audio.primary.*.so | grep -iE '=|period|buffer|fast|low_?lat|deep|mmap|loop|vbc|agdsp|dsp|i2s|iis|lsec|fyt|tdm|navi|karaoke|ktv|sidetone|monitor' | sort -u
```

What to look for:

- **`set_parameters` keys:** Unisoc HALs typically parse `routing`, `screen_state`, test/loopback keys and VBC/AGDSP keys. Whether a "loop" key does a codec-level AD→DA loop is [LOW]. If one exists, it would be a **near-zero-latency SoC-codec mic monitor**. It is only useful if the mic reaches the SoC codec, which `research-dudu7.md` H2 says is unlikely (mic on the AK7739). Still worth 10 minutes of grepping.
- **`pcm_config` tables:** period_size and period_count for primary, deep, fast/low-latency, record and voip. That gives the Android-side output floor directly.
- **FYT/lsec keys:** `lsecVol`, `extdsp_play`, `iis`/`TwII2s` and any second-I2S PCM device numbers.
- **`framework.jar`:** decompile with jadx and search for `Switch2iis` to see which streams the second I2S carries (answers §1.1 [MED]).

---

## 4. Hardware paths: full ranking

Assumptions:
- "Mic latency" = mouth → mic → car speakers, excluding air.
- Music latency is irrelevant: the singer hears the music and their own voice from the same speakers, and only voice-monitor delay matters. Lyric sync can be offset in software.

| # | Path | Mic latency | Spotify/YouTube on head unit keeps playing? | Cost | Confidence |
|---|---|---|---|---|---|
| 1 | **USB audio interface with direct monitor → AUX-in (IN5)**. Android routes Spotify to USB. Mic mixed in the interface's analog domain | **~0 ms + AK7739 (≈1–2 ms; TA → 0)** | **Yes**: Spotify plays *into the interface*, which goes to AUX. Needs USB routing enabled, and DUDU7 to pick the USB DAC for media [DEVICE] | €40–100 | HIGH (physics), DEVICE (AUX-in on the harness, USB routing) |
| 2 | **FM wireless mic → tuner (IN1) via BusKtv broadcast**, backing track from Android mixed over TwII2s | **~1–5 ms** (analog FM ≈ 0; tuner DSP a few ms; AK7739) | **Our app's audio: yes.** Spotify/YouTube: **at risk**, because a focus request may switch the source back to IN3. Test order: start Spotify, then broadcast; also try starting playback after KTV is on. FM noise/hiss, 87.5–108 MHz legality | €15–40 (FM car-karaoke mic) | CODE for the mix; DEVICE for Spotify behaviour |
| 3 | Small analog mixer: mic + BT-receiver/phone music → AUX-in | ~0 ms | Music comes from the phone (or a BT receiver), not head-unit Spotify | €30–60 | HIGH |
| 4 | Mixer *after* the head unit (pre-out/speaker level) | ~0 ms | Yes | install work | HIGH |
| 5 | USB interface, our direct-UAC IN → direct-UAC OUT (same clock) → AUX-in | ~4–8 ms | **No** (AUX mutes Android, and our usbfs claim blocks Android from using the same device for Spotify) | €40–100 | HIGH |
| 6 | Root: AK7739 internal MIC ADC → DAC/DSP mix | < 3 ms | Yes (stays on IN3) | free + risk | MED (feasible), unverified registers |
| 7 | USB mic → direct UAC IN → AAudio OUT (car speakers) | output path + 1–3 ms in | Yes | €20–60 | Limited by the Android output floor (§2), likely ≥ 40–100 ms if there's no FastMixer |
| 8 | Built-in mic / rear 3.5 mm mic → Android capture → Android out | ~250 ms measured | Yes | 0 | Dead unless §2/§3 finds FAST paths |
| 9 | 2.4 GHz digital wireless mic (receiver into the USB interface or AUX) | +3–20 ms on top of #1/#3 (spec-dependent; Shure digital ≈ 3 ms, cheap 2.4 GHz is often 10–20 ms) | as host path | €30–150 | MED |
| 10 | Bluetooth mic / BT karaoke mic | 100–250 ms (A2DP/HFP) | — | — | Dead (§5) |

Notes:

- **#1 vs #2:** #1 is the most robust (no source-switch politics, no RF noise, Spotify keeps working). #2 needs no new hardware beyond a cheap FM mic, and is first-party firmware behaviour.
- **#1 detail:** pick an interface with a mono/stereo direct-monitor switch or a blend knob, plus a mic preamp. Phantom power is only needed for condenser mics. Turn DUDU7's AK7739 TA, surround and EQ to bypass (`SyuDspClient`) for the AUX source as well: TA applies to every source.
- **AUX-in availability:** DUDU7 harnesses vary. Check for "AUX IN" RCA or 3.5 mm on the main harness and for an "AUX" source in the launcher. IN5 exists in the DSP mapping, but that doesn't guarantee a connector.

---

## 5. What definitely won't work (save the car time)

| Dead end | Reason | Confidence |
|---|---|---|
| Bluetooth mics (HFP or A2DP) | A2DP 100–250 ms codec buffering. HFP is 8/16 kHz mono SCO and switches FYT to phone mode (`setVoiceSwitch2iis`, `sprd_voip_start`), muting media | HIGH |
| `MODE_IN_COMMUNICATION` / `VOICE_COMMUNICATION` / `USAGE_VOICE_COMMUNICATION` | AEC/NS attach (removes FAST and cancels the voice monitor), VoIP 20 ms ports, MCU phone mode | HIGH |
| WebRTC / WebAudio / browser karaoke | Chrome on Android adds 40–100+ ms over AAudio, plus VOICE_COMMUNICATION | HIGH |
| Unrooted `/dev/snd` (tinyalsa) | SELinux `audio_device` blocks `untrusted_app` and `shell` on enforcing user builds; HAL holds the PCMs | HIGH (unless `getenforce` = Permissive) |
| Unrooted I2C writes to the AK7739 (`/dev/i2c-4`) | Root/system only. `com.syu.ms`'s `MsApi` (`runShell`/`propSet`) is signature-guarded | HIGH |
| `C=89` raw DSP passthrough | No-op stub on every chip class | CODE |
| `C=85` OPTICAL_DIRECT for speaker latency | S/PDIF source select only (§1.5) | CODE |
| `extdsp_play` | External HiFi-board routing (§1.4) | CODE |
| `persist.lsec.navi_direct` as a "fast lane" | DSP mute/mix policy for the second I2S, not an Android latency path; also not writable | CODE |
| `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` for speed | Same Android output. Navi mixing is DSP-side and only on IN1/IN4 sources | CODE + AOSP |
| `AUDIOFOCUS_*` games to keep Spotify on top of AUX | AUX (IN5) disables the Android mix in the DSP (§1.1) | CODE |
| `AudioManager.createAudioPatch` (HW patch mic → speaker) | Hidden and needs `MODIFY_AUDIO_ROUTING` (signature/privileged); `hidden_api_policy` doesn't grant permissions | HIGH |
| AudioPlaybackCapture of Spotify | Needs MediaProjection consent, and Spotify may opt out. It also only moves the *music*, whose latency doesn't matter | HIGH |
| Java `AudioRecord` FAST | No public knob | prior report, HIGH |
| `setprop` of `aaudio.*`, `af.*`, `persist.*` from an enforcing user-build shell | Property contexts deny shell | HIGH |
| The DuduOS "sound effects" toggles as a big win | AK7739 processing ≤ ~8–16 ms (TA). Already handled by `SyuDspClient` bypass | CODE (prior report) |

---

## 6. Experiments to add to Karaoke Lab (prioritised)

What the app already has (checked in source): AAudio/OpenSL/Java/USB backends, usages GAME/MEDIA/NAV(12)/SONIFICATION(13), OpenSL stream type hard-coded to `SL_ANDROID_STREAM_MEDIA`, MMAP policy, presets, AK7739 bypass, `dudu_adb_diag.sh` with `dump`/`pull`.

### P0: decisive and cheap

- **E-1 "Floor readout" panel (no audio needed).**
  - Parse `dumpsys media.audio_flinger` output captured via adb (or run the `dump` command) and display:
    - primary output HAL frame count and rate;
    - FastMixer present?;
    - fast-track availMask;
    - input thread HAL frame count;
    - FastCapture present?;
    - effect chains (including session 0);
    - our track flags.
  - Rule shown to the user:
    - **if the output HAL period ≥ 20 ms and there's no FastMixer, show "Android output floor ≈ X ms; stop tuning software, go to hardware path #1/#2".**
  - In-app, log `AudioManager.getProperty(OUTPUT_FRAMES_PER_BUFFER/SAMPLE_RATE)`, `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED`, `FEATURE_AUDIO_LOW_LATENCY/PRO` next to it.
- **E-2 FM-KTV mode button.**
  - Frequency picker (MHz × 100). Sends `ACTION_OPEN_RADIO`; shows `getprop persist.lsec.navi_direct` (via `SystemProperties` reflection) to predict muting.
  - Plays the backing track from our app; offers "now start Spotify" with a check of whether the source flips (watch `logcat -s C7739` for `TwII2sOn on: false`).
  - Clear warning: KTV state persists until reboot or a manual source change.
- **E-3 Output-attribute sweep (one sweep group, ~30 s).**
  - AAudio usages: add ALARM (4), NOTIFICATION (5), ASSISTANCE_ACCESSIBILITY (11), ASSISTANT (16), to the existing 1/12/13/14.
  - **OpenSL `SL_ANDROID_KEY_STREAM_TYPE` sweep** over VOICE 0 / SYSTEM 1 / RING 2 / MEDIA 3 / ALARM 4 / NOTIFICATION 5. Currently it is hard-coded to MEDIA at `cpp/engine_opensl.cpp:70`.
  - Java `AudioAttributes.FLAG_LOW_LATENCY` explicit vs `PERFORMANCE_MODE_LOW_LATENCY`.
  - Record the *granted* performance mode, track flags and measured output latency per row. Expected: all equal. Any outlier means a vendor route worth exploiting.
- **E-4 ADB toolkit `harvest` and `levers` commands** (add to `scripts/dudu_adb_diag.sh`):
  - `harvest`: the §3.1 security getprops, `getenforce`, `persist.lsec.navi_direct`, `sys.lsec.*`, plus the §3.3 pulls (HAL `.so`, `vendor/etc`, `odm/etc`, `framework.jar`), `/proc/asound/{cards,pcm}`, and `hw_params` **while streaming**.
  - `levers on|off`: `hidden_api_policy`, `set-fixed-performance-mode-enabled`, deviceidle whitelist, `usb_audio_automatic_routing_disabled` readout. Store the previous values and restore them on `off`.

### P1: high value, moderate work

- **E-5 FYT hidden-API explorer** (needs `hidden_api_policy=1`):
  - reflect `AudioManager`, `AudioSystem` and `AudioService` stubs;
  - list non-AOSP methods (diff against the API 33 public list);
  - expose `getParameters(key)` for any key found by `strings`;
  - offer "invoke with restore" for `setAudioSwitch2iis(bool)` / `setVoiceSwitch2iis(bool)`.
  - This could let us force Android onto the second I2S without changing the source, which is a path to E-6. Risk: audio silence until restored; always restore in `finally` and in a crash handler.
- **E-6 "Output via second I2S" latency A/B.**
  - Measure output-only or round-trip latency with source = player (IN3) vs source = radio via E-2 (Android over TwII2s).
  - Use a quiet frequency, or the FM mic switched on but muted, as the radio carrier to avoid hiss.
  - A smaller HAL period on the second I2S would be a free software win.
- **E-7 Hardware-path wizard ("Direct monitor via AUX").**
  - Detect the USB interface, check that Android routes media to it (`AudioManager.getDevices` plus the active playback routing via `AudioManager.getActivePlaybackConfigurations` → `getAudioDeviceInfo()`), and remind the user to select AUX on the head unit.
  - Then run the tester in an **external-loop mode**: chirp out → interface → AUX → speakers → *interface mic* (direct UAC IN). That verifies the physical mic loop latency and should read ≈ AK7739 + air.
- **E-8 Output-only probes:**
  - (a) `SoundPool`/`MODE_STATIC` click vs streaming AAudio click, both captured by a **USB mic through direct UAC** (known ~1–3 ms input), giving per-API output latency with no Android capture in the loop;
  - (b) direct-UAC OUT → AUX vs AAudio → speakers. This splits the 250 ms definitively.

### P2: nice to have

- **E-9 DIRECT-output probe:** AAudio `I32` / `I24_PACKED` at 96 kHz and/or 6–8 channels. Check whether a DIRECT thread opens (`dumpsys`) and its latency.
- **E-10 Input FAST-capture checks:** add input `channels = 2` (match the HAL's native channel count) and `rate = output native rate` rows. Report `AAudioStream_getPerformanceMode(in)` and FastCapture presence. AOSP requires the input HAL period to be < 12 ms for FastCapture.
- **E-11 Mic-route probes:**
  - read `sys.lsec.dual_mic`, `sys.lsec.dmicMono`, `sys.syu.extra_mic`, `persist.lsec.txz_micsw`, and (if readable) `/sys/lsec_iom/lsec_txz_mic/{value,inout}`;
  - correlate with which preset yields which mic and latency (CAMCORDER may pick the second mic).
- **E-12 Fast-track starvation check:** count our denied FAST opens versus "Fast track availMask" while DuduOS UI sounds and nav are active. If starved, disable touch sounds (`settings put system sound_effects_enabled 0`).

### P3: root-only, separate supervised session

- **E-13 AK7739 register read-only dump** over `/dev/i2c-4` (with `com.syu.ms` idle), and map the MIC-ADC routing against the datasheet. Only then try a mic→DAC route with full snapshot and restore.
- **E-14 tinyalsa period test:** `tinyplay -p 240 -n 2` on the primary PCM. If the HAL hardware accepts 5 ms periods, a policy/HAL config overlay can add a real FAST path.

---

## 7. Decision tree for the next car session (≈ 20 min)

1. `harvest`, ~2 min. Read the `_nosec` and SELinux results and the FastMixer/FastCapture presence.
2. **No FastMixer** (HAL period ≥ 20 ms):
   - skip all software tuning except E-6 (second-I2S A/B);
   - go to hardware: try E-2 (FM-KTV) with a €20 FM mic, or #1 (USB interface → AUX).
3. **FastMixer present but our track isn't FAST:** fix compatibility (rate, channels, session, effects, starvation). Then E-3.
4. **Permissive SELinux or `ro.debuggable=1`:** prioritise E-14, then E-13 (internal AK7739 monitor). That is the only route to a < 3 ms loop with *no extra hardware* and Spotify untouched.

---

## Sources

- AOSP APM deep-buffer rule ("only allow deep buffering for music stream type", `audio.deep_buffer.media`): https://android.googlesource.com/platform/frameworks/av/+/439e4ed%5E%21/
- AOSP AudioFlinger `Threads.cpp` (FastMixer sizing, `af.fast_track_multiplier`, `kMinNormalCaptureBufferSizeMs` = 12): https://android.googlesource.com/platform/frameworks/av/+/c52b1ffec2/services/audioflinger/Threads.cpp
- FastCapture gate change ("Fix capture overruns at non-primary sample rate"): https://android.googlesource.com/platform/frameworks/av/+/eb9487e%5E%21/
- AOSP "Design for reduced latency" (FAST is a hint; normal period = first multiple ≥ 20 ms): https://source.android.com/docs/core/audio/latency/design
- AOSP SELinux validate (`getenforce`, permissive only on userdebug/eng): https://source.android.com/docs/security/selinux/validate
- NCC Group, Unisoc boot-ROM / secure-boot fuse findings (context for `_nosec`): https://m.ok.ru/group/70000002543940/topic/155821363893572 (mirror of "There's Another Hole In Your SoC: Unisoc ROM Vulnerabilities")
- UIS7862 FYT root via USB updater method: https://shidevil.github.io/tutorial/Rooting-UIS7862-Android-Car-Headunit
- XDA FYT UIS7862/UMS512 general thread: https://xdaforums.com/t/general-fyt-based-spreadtrum-uis7862-s-unisoc-ums512-uis8581a-sc9863-q-a-mods-tips-firmware.4396339/page-231
- Shure, analog vs digital wireless latency (analog ≈ 0; digital ≈ 3 ms on pro gear): https://www.shure.com/en-us/insights/analogue-vs-digital-wireless-microphones , https://www.shure.com/en-GB/insights/shure-whiteboard-digital-wireless-latency-explained
- Car FM karaoke mics (product class exists; tune to an empty FM channel): https://www.sharperimage.com/view/product/Wireless+Radio+Karaoke/206434
- Local code: `com.syu.ms` smali `module/sound/C7739.smali` (a L24710, J1 L15688, G1 L13369, t0 L32657, B2 L8256, P1 L19255, D2/C2 L9181/L8815), `plugins/BusKtv.smali`, `n0/e4.smali` M2 L5977, `o1/c.smali`, `f0/b.smali` y L11132.
