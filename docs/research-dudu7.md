# DUDU7 (UIS7870 + AK7739 + `com.syu.ms`): research on low-latency mic monitoring

Task `task_c3871ae32f3b`. Date: 2026-12-16.
Inputs: `com.syu.ms.apk` (decoded with apktool to smali, scratch copy in `/tmp/dudu7-research/ms`), `ms.dexdump`, `com.syu.eq.apk`, `live_dsp_dump.txt`, the `dsp-profiles` Java client, and web research.

Confidence tags: **[CONFIRMED]** means read directly from code or the live dump. **[HIGH]**, **[MEDIUM]** and **[LOW]** are inferences.

---

## 0. Summary

1. **`com.syu.ms` has no karaoke, mic monitor, loopback or DSP-bypass command for the AK7739.** [CONFIRMED]
   - I enumerated every `C=` command the sound module accepts (§2). The only mic-related one is **`C=93`, the AK7739 mic pre-amp gain**.
   - `C=89` (generic read/write) is a **no-op stub on every chip class**, so there is no raw-register passthrough either.
   - The hardware could probably do a mic-to-DAC path inside the AK7739 (see point 2), but `com.syu.ms` exposes nothing to set it up.
2. **The built-in and rear 3.5 mm mic most likely go into the AK7739's MIC ADC, not into the UIS7870 codec.** [MEDIUM-HIGH]
   - The driver programs AK7739 mic gain (register 0x0004, "dspmic").
   - It configures BT hands-free ECNR for a QCC3031 BT module in the DSP init.
   - AKM documents the AK7739 as having "a 24-bit stereo ADC with MIC gain amplifiers", and its "internal path connection … can be set freely via register settings".
   - If this holds, a mic→DSP→DAC path under 3 ms is physically possible inside the AK7739. It would need custom I2C register or DSP-RAM writes on `/dev/i2c-4` (root, or the system uid of `com.syu.ms`). No third-party app API exists for it.
3. **The AK7739 itself adds very little latency.** [HIGH for Time Alignment, MEDIUM for the rest]
   - Time Alignment (`C=32` / `U=34`) is decoded exactly: **delay_samples = value × 768 / 100** (class `C7739`) or **value × 384 / 100** (class `C7739_48`). Values are clamped to 0..100.
   - Both classes give a **maximum of 8.0 ms and 0.08 ms per step** if `C7739` runs at 96 kHz and `C7739_48` at 48 kHz. If both run at 48 kHz, the `C7739` class gives 16 ms max and 0.16 ms per step.
   - Your live values (FL 65, FR 50, RL 100, RR 85, Center 0, Sub 12) therefore mean about 4–8 ms (or 8–16 ms), not tens of ms.
   - EQ, loudness and surround run sample-by-sample (AKM DSP, 6144 steps/fs) and add well under 1 ms. SRC/ADC/DAC group delay adds about 1–2 ms (typical AKM figures; I could not read the datasheet).
   - **So the AK7739 explains under ~10 ms of the 250 ms you measured. The rest is Android: the Unisoc HAL, AudioFlinger buffering, resampling and input effects.**
4. **Mic processing, ducking and source switching** [CONFIRMED in code]
   - `com.syu.ms` does **not** watch `AudioRecord` or recording configurations. Its reaction to microphone apps is driven by **audio focus** and asset package lists:
     - `voice_app.txt`: apps that get media muted when they request focus.
     - `ignore_audio_app.txt`: apps that never cause a DSP source switch. It contains `%com\.dudu\..`, so **any `com.dudu.*` package, including your `com.dudu.dspprofiles`, is ignored**.
   - The VOICE_ASSIST ducking you saw does not come from `com.syu.ms` code. It is most likely Android audio policy or `com.dudu.autoui`, which I did not analyze.
5. **A hardware karaoke path already exists in FYT firmware: `plugins/BusKtv`.** [CONFIRMED in code]
   - The bus-KTV app `com.aske.carktv.xz` sends `com.action.ACTION_OPEN_RADIO` with `extra_radio_frequence`. `com.syu.ms` then switches the head unit to the **FM tuner** at that frequency.
   - In other words, FYT's own karaoke design uses **wireless FM-transmitter microphones received by the head unit's FM tuner**. The tuner feeds the DSP directly, so the voice path never touches Android and has near-zero latency.
   - This is the cheapest "external hardware" route and it is already supported in firmware.
6. **Likely verdict** [MEDIUM until measured]
   - Under 30 ms mic-to-speaker through *Android* capture/playback on this Unisoc HAL is unlikely, because Unisoc car HALs typically lack MMAP/fast paths. It must be measured with the checks in §6 before ruling it out.
   - Under 30 ms through *hardware* is achievable three ways:
     - (a) the AK7739 internal route, which needs root I2C work and is risky;
     - (b) an FM mic into the tuner (the BusKtv approach);
     - (c) an external analog mixer feeding AUX-in, or mixing after the head unit.
   - A USB mic only helps if the Unisoc USB HAL plus AAudio give a fast path. They usually do not.

---

## 1. Which DSP driver runs on this unit

`y0/h.smali` (sound module manager) selects the driver by module id [CONFIRMED]:

| moduleId | Driver class |
|---|---|
| 1 | C3702 |
| 2 | C8288 |
| 6 | C32107 |
| 7 | `module/sound/a` |
| 8 | C2313 |
| 9 | C7729 |
| 10 | C32107S |
| 11 | C7604 / C7604_NAVI_DIR |
| 12 | DU561 |
| 13 | C7738 |
| 14 | C7738FC |
| **15** | **C7738NOR7870** (or **C7738NOR7870TDM** if `sys.lsec.tdm > 0`) |
| **16** | **AK7739 family** (see below) |
| 17 | DU561NEW |
| 18 | DU561NEW2 |
| 20 | C7738NOR_QC / C7738NOR_QUALCOMM |
| 21 | C7739CH8 |

- The live dump shows **`U=1 ints=[16]`**. U=1 is published as `s0(1,[moduleId])`, so **moduleId = 16, the AK7739 family**.
- Within module 16 the class depends on two properties:
  - `sys.lsec.dspfs == 1` and `sys.lsec.ext_dsp == 1` → `C7739_QC`
  - `sys.lsec.dspfs == 1` and `ext_dsp != 1` → **`C7739`**
  - `sys.lsec.dspfs != 1` → **`C7739_48`**
- **Action:** run `getprop sys.lsec.dspfs` and `getprop sys.lsec.ext_dsp` on the car to know which one runs. `logcat -s C7739 C7739_48` also prints the class tag.
- DSP firmware ships as raw resources: `res/raw/akm7739_{pram,cram}_table{1,2}[_48|_qc|_ch8].txt`. `C7739.L1()` downloads it over I2C with a CRC check (log strings "Write AkmPramTable1 Crc pass").
- **Transport:** `com.syu.ms` (uid `android.uid.system`) writes the AK7739 directly from userspace through `Lo1/o` (logs "open I2c Device Path:", "i2cW"). On UIS-family platforms it opens **`/dev/i2c-4`** (`z/k.smali`). [HIGH that the AK7739 is on `/dev/i2c-4`; verify with logcat.]

---

## 2. Complete `com.syu.ms.sound` command (`C=`) map for the AK7739

The dispatcher is `y0/j.N2(int cmd, int[] ints, float[], String[])` (logs `"00 >>>>>>>>>>>>>>    cmd :  "` under tag `sound`), plus `y0/j.b3()` and the per-chip handler `C7739.E()`. Codes not listed are no-ops on the AK7739.

| C | Handler | Meaning (★ = matches existing `SyuDspClient` mapping) | Status / U echo |
|---|---|---|---|
| 0 | `h.u0(int)` | Master volume (absolute, or step codes -1..-7) | U=? |
| 1 | `i.h(band,gain)` | ★ 36-band EQ gain | U=9 |
| 2 | `i.j(mode)` | ★ EQ mode/preset | U=10 |
| 3 | `h.p(bal,fade)` | ★ Balance/Fader | U=8 |
| 4 | `h.I(on)` | ★ Loudness | U=11 |
| 5–14, 20–23 | `h.T/g0/k/r/b0/d0/c0/D/m/B/n/k0/p0/n0` | Generic sound-manager settings (mute flags, beep, etc.). Not decoded individually; none touch mic or routing | — |
| 15 | `AudioDevice.M(band,hz)` | ★ EQ band frequency | U=18 |
| 16 | `i.l(band,q)` | ★ EQ band Q | U=20 |
| 17, 18 | `i.n`, `i.p` | EQ sub-params (custom EQ banks) | — |
| 19 | `f.p` / `h.M()` | Mute toggle (skipped when platform id == 9) | — |
| 24 | `K0(int)` | Subwoofer on/level | — |
| 25 | `f1(idx,val)` | ★ Sub frequency | U=27 |
| 26 | `F0(bool)` | ★ P2Bass on | U=25 |
| 27 | `E0(mask,val)` | ★ P2Bass gain | U=29 |
| 28 | `D0(mask,val)` | ★ P2Bass freq | U=30 |
| 29 | `h0(mask,val)` | ★ HPF | U=31 |
| 30 | `m1(bool)` | ★ Surround / TA enable | U=32 |
| 31 | `l1(mode)` | ★ Surround mode 0..2 (logs "进入混响 1/2" = "enter reverb/ambience", "关闭混响" = off). **This "reverb" is the surround ambience, not a mic echo** | U=33 |
| 32 | `k1(chMask,0..100)` | ★ **Time Alignment** (decoded in §3) | U=34 |
| 33 | `j1(a,b)` | Unknown pair setting | — |
| 35 | `U0(int)` | Unknown | — |
| 36 | `g1(bool)` | Unknown toggle | — |
| 44 | `g0(bool)` | Unknown toggle | — |
| 52 | `V0(int)` | ★ Sub level | U=52 |
| 53 | `b1(mask,gain)` | ★ Speaker gains | U=53 |
| 54 | `i1(a,b)` | Unknown | — |
| 55 | `c1(bool)` | ★ Sub sync | U=55 |
| 57 | `L(int)` | Unknown | — |
| 60 | `y0/j.Z2(bool)` | Service-level toggle | — |
| 63 | `C7739.I2(idx,val)` | ★ Stereo params (STORE `STEREO_PAEAM`) | U=63 |
| 67 | `y0/j.p3(a,b)` | Service-level | — |
| 68 | `C7739.F1(idx,val)` | ★ CSAuto: SRS / Focus / TruBass / Phantom / Cinema / Music / Mono | U=68 |
| 69 | `C7739.X1(idx,val)` | ★ Delay mixer (`DLY_MIXER_LVL/PHASE/TAP`; front→rear and center→rear mix) | U=69 |
| 70 | `C7739.K2(x,y)` | ★ Sound field X/Y. **Recomputes all TA delays via `k1()`** | U=70 |
| 71 | `C7739.L2(preset)` | Sound-field preset (calls K2 with 25/50/75) | — |
| 73 | `L0(int)` | Unknown | — |
| 77 | `C7739.H2(spk,phase)` | ★ Speaker phase | U=77 |
| 79, 80 | MCU command arrays (`z/k.s`) | MCU-side audio switches | — |
| 81 | `S0(bool)` | Unknown toggle | — |
| 82 | `j3(vol)` | FM transmitter volume (`fmsendervolume`) | — |
| 83 | `C7739.r2(0..3)` | Unknown 4-state setting (live U=83=[1]) | U=83 |
| **85** | `C7739.D2(int)` | **`OPTICAL_DIRECT`**: optical out direct mode (live U=85=[0]). Affects the S/PDIF path only, not analog speakers [MEDIUM] | U=85 |
| 86 | `y0/j$b` (async) | Async helper | — |
| 89 | `AudioDevice.c0/q1` | Generic "raw" read/write. **No-op on every chip class: no class overrides c0/q1** | — |
| **90** | `C7739.E2(int)` | **`OPTICAL_TYPE`** (live U=90=[1]) | U=90 |
| **91** | `y0/j` BitSet | **Mute-request bitmask**: `[1,bit]` sets and `[0,bit]` clears a bit 0..127. Any bit set → global mute flag `0x4000` via `h.Y()`. Useful to know; do not leave bits set | U=91 |
| 92 | `y0/j.i3(a,b)` | Service-level | U=92 |
| **93** | `C7739.n2(gain)` | **AK7739 MIC pre-amp gain**, clamped −10..30. Stored in `persist.dspmic.gain`. Written to AK7739 reg **0x0004** high nibble as `((clamp(g,-3,30)/3)+1)<<4` (logs `"micGain:0x%02X - Reg0004:0x%02X"`, tag `dspmic`) | U=93 |
| 94 | `C7739.s2(idx,val)` | ★ Crossovers / filters | U=94 |
| 95 | `A(int)` | Unknown | — |
| 112 | `y0/j.k3(bool)` | UI dialog show/hide | U=112 |

**Conclusions from this map:**

- **No karaoke, mic-mix, loopback, ADC→DAC or bypass command exists.** The only mic control is `C=93` (mic gain). The 36-band EQ, CSAuto, surround, stereo, delay mixer and crossovers are individually switchable or zeroable, but there is no single "DSP bypass / direct" command.
- `OPTICAL_DIRECT` (`C=85`) is the closest thing to a direct mode. It applies to the optical output, and its effect on analog outputs is unverified.
- **Proposed test toggle:** snapshot, set TA to 0 (`C=32 [0x40000000, 0]` sets all six channels), set surround off (`C=30 [0]`), CSAuto off, loudness off, EQ flat; measure; restore. `SyuDspClient.applySnapshot()` already supports the restore. Expected gain: about 4–8 ms (or 8–16 ms) from TA, and under 1 ms from everything else.

---

## 3. Time Alignment units, decoded

Code chain [CONFIRMED]: `C7739.k1(mask,v)` clamps v to 0..100, then `J2()` maps the channel, then `c2(ch, v)`.

- **Channel masks:**

  | Mask | Channel | Live value |
  |---|---|---|
  | `0x11000` | FL | 65 |
  | `0x12000` | FR | 50 |
  | `0x21000` | RL | 100 |
  | `0x22000` | RR | 85 |
  | `0x10000` | Front-center (probably) | 0 |
  | `0x20000` | Sub or rear-center (probably) | 12 |
  | `0x40000000` | All channels | — |

- **`C7739.c2`:** `samples = v * 0x300 / 100` (768 samples max). It is written as a DSP delay-RAM read pointer `base − samples`, with bases `0x47F, 0x8FF, 0xD7F, 0x11FF, 0x167F, 0x1AFF` (1152 words per channel).
- **`C7739_48.c2`:** `samples = v * 0x180 / 100` (384 samples max), bases spaced 576 words apart.
- The `_48` class has exactly half the delay range. The most consistent reading is that **`C7739` runs the DSP at 96 kHz and `C7739_48` at 48 kHz**: 768/96000 = 384/48000 = **8.0 ms max**, so **1 step = 0.08 ms**, about 2.7 cm of sound travel; 100 steps ≈ 2.74 m. [MEDIUM-HIGH]
- If `C7739` actually runs at 48 kHz, the figures are 16 ms max and 0.16 ms per step. `getprop sys.lsec.dspfs` together with which class appears in logcat settles this.
- **Live state:** FL 65 = 5.2 ms, FR 50 = 4.0 ms, RL 100 = 8.0 ms, RR 85 = 6.8 ms, C 0, Sub 12 ≈ 1.0 ms (all at 0.08 ms per step).
- Sound Field (`C=70`, live [25,25]) **recomputes the per-speaker TA**. Write order must therefore stay field first, then TA, which your `APPLY_ORDER` already does.

---

## 4. Audio routing and source switching inside `com.syu.ms`

### 4.1 Source to AK7739 input map

`C7739.G()` [CONFIRMED]. Source ids come from the `y0/h` name table: 0 radio, 1 dvd, 2 btphone, 3 btav, 4 ipod, 5 aux, 6 player, 7 navi, 8 tv, 9 car.btphone, 10 car.usb, 11 car.radio.

| Source | AK7739 input |
|---|---|
| radio, navi, tv, car.btphone, car.usb | **IN1** |
| dvd | IN2 |
| btphone, btav | **IN4** |
| ipod, **player (Android)** | **IN3** |
| aux | **IN5** |

### 4.2 What happens on a source switch

`C7739.a(int src)` [CONFIRMED]:

- If the input is IN1 or IN4, it calls hidden FYT `AudioManager` methods **`setVoiceSwitch2iis(boolean)`** and **`setAudioSwitch2iis(boolean)`** by reflection.
- If those methods are missing, it falls back to `setWiredDeviceConnectionState(0x8 /*DEVICE_OUT_WIRED_HEADPHONE*/, state, "", "")`. **On FYT, the SoC output routed to the DSP is modelled as the wired-headphone or speaker device of the primary HAL.** [HIGH]
- It then calls `J1()`: the "TwII2sOn" dual-I2S mixer coefficients, with a special case for IN4/BT.
- It then calls `G1()`: AK7739 register (page 3, 0x0A) low 2 bits = input select (1 for IN1/IN2, 2 otherwise).

### 4.3 HAL parameter keys used by `com.syu.ms`

These are `AudioManager.setParameters` keys [CONFIRMED strings]:

- `lsecVol=<n>` / `lsecVol=-1` (FYT volume into the HAL; -1 releases it)
- `lsecDriverlr=0|1` (driver-side L/R)
- `extdsp_play=0|1` (external DSP / HiFi playback)
- `sprd_voip_start` (passed through `setParameter` with BT SCO)

Other platform hooks:

- Kernel uevents **`IIS=ON` / `IIS=OFF`** are observed and forwarded to `AudioDevice.i0(bool)`. This is a no-op for the AK7739 class, so I2S idle does not cause DSP mute or unmute on this unit [CONFIRMED].
- Other paths and properties: `/sys/lsecinfo/i2s_ampmute_enable`, `ro.lsec.i2s_event`, `sys.lsec.tdm`, `sys.lsec.dspfs`, `sys.lsec.ext_dsp`, `persist.lsec.navi_direct`, `sys.lsec.opticalDirectDef`, `persist.dspmic.gain`, `persist.dspmic.gainR` (TDM class), `sys.lsec.dmicMono`, `sys.lsec.dual_mic`, `sys.syu.extra_mic`, `persist.audio.mic.senstivity`, `persist.blinkbt.qcc3031.ecnr.disable`, `/sys/lsec_iom/lsec_txz_mic/{value,inout}`, `persist.lsec.txz_micsw`.

### 4.4 Reaction to microphone use (question 1c)

- **No `AudioRecordingCallback`, `getActiveRecordingConfigurations`, `AudioRecord` or `MediaRecorder` usage exists in `com.syu.ms` code.** The only `AudioRecord` hits are framework stub classes. `com.syu.ms` therefore does **not** react to which audio source (`MIC`, `VOICE_RECOGNITION`, `VOICE_COMMUNICATION`, `UNPROCESSED`) your app records with. [CONFIRMED]
- What it does react to:
  - **Audio focus plus package lists** in `assets/app_category` and `assets/property`.
  - `voice_app.txt`: "voice apps need the machine temporarily muted while recording… when these apps request audio focus the service mutes, and restores on release". Google, TXZ, iFlytek and similar are listed.
  - `ignore_audio_app.txt`: apps that never trigger a channel switch. Includes `%com\.syu\..`, `%com\.fyt\..` and **`%com\.dudu\..`**.
  - `audio_foucs_app.txt`, `no_sound_deal_app.txt`, `player_app.txt`, `navi_app.txt`: other per-app policies.
- **Implications for the test app:**
  - A `com.dudu.*` package will **not** pull the DSP source to "player/IN3" when it plays. If the unit is on radio or BT when you start, your output may go out as a navi-style mix or not at all. Always switch to the Android player source first, or test with a non-`com.dudu` package id as a control.
  - Do **not** request `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` unnecessarily, and avoid VOICE_ASSIST-like behaviour.
  - The ducking you saw with `VOICE_ASSIST` is not from `com.syu.ms`. It is most likely AOSP audio policy (assistant capture and concurrency rules) or `com.dudu.autoui` (not analyzed). Prefer `VOICE_RECOGNITION` or `UNPROCESSED` and `USAGE_MEDIA`/`USAGE_GAME` output.

### 4.5 Other findings

- **`plugins/BusKtv`** is the hardware karaoke integration, described in §0 point 5. It listens for `com.action.ACTION_OPEN_RADIO`, `com.action.ACTION_SET_RADIO_FREQUENCE` and `com.action.ACTION_ClOSE_RADIO` with `extra_radio_frequence`, and is active only if `com.aske.carktv.xz` is installed.
- **`classes3.dex` adds `tool/MsApi` + `tool/ConfigProvider`**, exported as authority `com.syu.ms.mstool`. It exposes `runShell`, `execSh`, `propSet`, `send` (IRemoteModule cmd) and config/prefs read/write. It is **signature-guarded** (the caller must match the `com.syu.ms` signature; otherwise `"unauthorized caller"`), so a third-party app cannot use it. Separately, `com.syu.ms.provider` (`share.ShareProvider`) is exported but was not analyzed.
- **`com.syu.eq.apk`** is a stub. Its only activity (`com.wow.fyt7862.duduos_eq.MainActivity`) jumps to `com.dudu.autoui/.ui.activity.nnset.NNSetActivity`, so there is no DSP logic in it.

---

## 5. Hardware architecture hypotheses

| # | Hypothesis | Confidence | Evidence |
|---|---|---|---|
| H1 | DSP is AK7739, I2C control from Android userspace on `/dev/i2c-4`, firmware downloaded at boot | **CONFIRMED** (chip) / HIGH (bus) | moduleId 16, `C7739*` classes, `akm7739_*` tables, `z/k` opens `/dev/i2c-4` |
| H2 | Built-in mic and rear 3.5 mm mic jack connect to the **AK7739 MIC ADC** (stereo ADC with mic gain amp and mic bias) | MEDIUM-HIGH | AK7739 driver programs mic gain reg 0x0004 ("dspmic", `C=93`); BT ECNR config in DSP init `N1()` (QCC3031 or "blinkbt" module); AKM: "24-bit stereo ADC with MIC gain amplifiers… two low-noise microphone power outputs"; 4PDA user: plugging the rear mic disables the front mic (typical analog jack switch). Counterpoint: an XDA post mentions a "digital noise-cancelling mic" on DUDU7, and the sibling AK7738-on-7870 class has `dmicmono` firmware, so a PDM mic into the DSP is also possible. Either way the mic lands at the DSP |
| H3 | The mic reaches Android through AK7739 → (SRC) → I2S/TDM SDOUT → UIS7870 I2S RX → Unisoc capture HAL. Calls go to the BT module through another SDOUT | MEDIUM | Follows from H2 plus `setVoiceSwitch2iis` and `sprd_voip_start` |
| H4 | Android playback: UIS7870 I2S/TDM out → AK7739 SDIN → (SRC) → DSP → DAC → external amp | HIGH | Source IN3 = "player"; `C7738NOR7870TDM` / `sys.lsec.tdm` show TDM variants exist for the 7870 platform |
| H5 | The AK7739 runs 48 kHz (`C7739_48`) or 96 kHz (`C7739`) internally, with SRCs on the inputs. Android side 48 kHz | MEDIUM | §3 delay math; AKM: 12-ch SRC, two DSPs at "different but synchronized" fs |
| H6 | Radio tuner, AUX and BT audio reach the DSP without Android buffering (analog IN or a direct I2S), so these paths have DSP-only latency | MEDIUM | Separate IN1/IN4/IN5 input selection in `G1()`; BusKtv relies on this |
| H7 | **The AK7739 could route its MIC ADC straight to the DACs or mix it into the DSP output (<3 ms)**. AKM: "internal path connection … can be set freely via register settings". It is not exposed by `com.syu.ms` and would need custom register writes, plus possibly custom DSP RAM code if mixing has to happen inside the DSP program | MEDIUM (feasible) / CONFIRMED (not exposed) | AKM product page, audioXpress, absence of any command |

**Why 150–300 ms round-trip is typical on FYT/Unisoc units** (no Unisoc-specific public source found; inference [MEDIUM]):

- Unisoc car BSPs usually expose only `primary` (normal + deep_buffer), `usb` and `a2dp` outputs. Often there is no `AUDIO_OUTPUT_FLAG_FAST` / `MMAP_NOIRQ` mixPort and no low-latency input profile.
- AAudio then falls back to the legacy path: AudioFlinger MixerThread at about 20 ms periods (often 4× buffering).
- The capture side is a RecordThread with 20–40 ms periods, plus resampling when the HAL runs at 44.1 vs 48 kHz or capture is 16 kHz.
- Unisoc input pre-processing (NR/AGC/AEC from the sprd effect library) adds delay when the source is `VOICE_COMMUNICATION` or `VOICE_RECOGNITION` with effects.
- AK7739 SRCs add about 1–2 ms, the DSP effects and TA up to about 8–16 ms, and the acoustic path about 3 ms.
- Your 250 ms fits "no fast path on either side".
- A USB mic uses the separate `usb` HAL module (`audio.usb.default`), which is also normally non-MMAP with about 20 ms periods. It is unlikely to fix the problem unless the DUDU build ships a custom USB HAL.

Web research found no published latency numbers or audio-policy dumps for the UIS7862 or UIS7870. The checks in §6 will give the real answer.

---

## 6. ADB commands to run on the car

Run all read-only first. Save the output.

```sh
# Identity / platform
getprop ro.product.device; getprop ro.build.fingerprint; getprop ro.build.type   # userdebug? adb root available? ("nosec")
getprop | grep -iE 'lsec|fyt|syu|dsp|audio|aaudio|mic|tdm|i2s'
#   key: sys.lsec.dspfs, sys.lsec.ext_dsp, sys.lsec.tdm, persist.dspmic.gain, aaudio.mmap_policy,
#        aaudio.mmap_exclusive_policy, ro.audio.*, ro.vendor.audio.*, persist.vendor.audio.*
pm list features | grep -iE 'audio|usb'     # android.hardware.audio.low_latency / .pro / usb.host

# Audio HAL and policy
ls -l /vendor/lib*/hw/ | grep -iE 'audio|sprd|usb'
cat /vendor/etc/audio_policy_configuration.xml           # also /vendor/etc/audio/*.xml, /odm/etc/
ls /vendor/etc/ | grep -iE 'audio|mixer|effects|codec'
cat /vendor/etc/audio_effects.xml 2>/dev/null || cat /vendor/etc/audio_effects.conf
cat /vendor/etc/audio_para* 2>/dev/null | head   # Unisoc tuning
cat /vendor/etc/mixer_paths*.xml 2>/dev/null | head -200

# Live state (run while OboeTester round-trip test is active)
dumpsys media.audio_flinger      # per-thread: type (MIXER/FAST/MMAP/DIRECT), sample rate, frameCount, HAL buffer, latency, "Fast" tracks, input threads + effects
dumpsys media.audio_policy       # output/input profiles & flags (FAST, RAW, MMAP_NOIRQ), routing
dumpsys audio | sed -n '1,200p'  # focus stack, recording configs, ducking
dumpsys media.aaudio             # MMAP endpoints (if any)

# ALSA / kernel side
cat /proc/asound/cards; cat /proc/asound/pcm; ls -l /dev/snd/
cat /proc/asound/card*/pcm*/sub0/hw_params    # while streaming: period_size, buffer_size, rate
cat /proc/asound/card*/pcm*/sub0/status
tinymix -D 0 2>/dev/null | head -300          # if tinymix exists (may need root)
ls -l /dev/i2c-*; ls /sys/bus/i2c/devices/; cat /sys/bus/i2c/devices/4-*/name 2>/dev/null
ls /sys/lsec_iom /sys/lsecinfo 2>/dev/null; cat /sys/lsecinfo/i2s_ampmute_enable 2>/dev/null

# com.syu.ms logs (DSP class, I2C path, mic gain, source switches)
logcat -d | grep -iE 'C7739|dspmic|open I2c|Sound moduleId|setup  iis|TwII2sOn|cmd :|btEcnr|alex'
logcat -s sound C7739 C7739_48 dspmic alex audio_hw_primary AudioFlinger AudioPolicyManager AAudio
```

What to look for:

- `FAST` / `MMAP` flags in the policy.
- The input thread's frameCount and sample rate (16k? 44.1k?).
- Pre-processing effects attached to your input.
- `hw_params` period sizes.
- Whether `AAudioStream_isMMapUsed()` is true.

---

## 7. Recommendations for the DUDU7 test app

1. **Latency instrumentation**
   - Report `getFramesPerBurst`, `getBufferSizeInFrames`, sample rate, sharing mode, performance mode, **`isMMapUsed`** (through AAudio NDK) and the input preset actually granted, for both streams.
   - Log `AudioManager.getProperty(PROPERTY_OUTPUT_FRAMES_PER_BUFFER / OUTPUT_SAMPLE_RATE)` and `FEATURE_AUDIO_LOW_LATENCY / PRO`.
   - Add a test matrix:
     - input presets: `UNPROCESSED`, `VOICE_RECOGNITION`, `MIC`, `VOICE_PERFORMANCE` (API 29+), `CAMCORDER`;
     - sample rates: 48k / 44.1k / unspecified;
     - modes: exclusive / shared;
     - USB mic vs built-in.
   - Measure each with an in-app click/correlation round-trip like OboeTester. Keep the output stream running with silence so routing and amp are settled.
2. **DSP "minimum latency" toggle** (through the existing `SyuDspClient`):
   - Snapshot all tracked U codes, then: TA all = 0 (`C=32 [0x40000000,0]`), surround off (`C=30 [0]`), CSAuto off (`C=68`), delay mixer levels 0 (`C=69`), loudness off (`C=4 [0]`), P2Bass off (`C=26 [0]`), EQ flat.
   - Restore on exit or crash using a persisted snapshot.
   - Expect a few ms of gain, not tens.
3. **Mic gain control:** expose `C=93` (−10..30). It writes the AK7739 mic pre-amp and `persist.dspmic.gain`. Read the current value first (register U=93) and restore it on exit.
4. **Source sanity:** before a test, make sure the DSP source is the Android player (IN3). Note that a `com.dudu.*` package id is in `ignore_audio_app.txt`, so it will not trigger the switch by itself. Show the current source (U=1 is the module id; the source code needs to be found among the U codes, or read from logcat `setup  iis current`).
5. **Avoid `VOICE_ASSIST`** and `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` (both lead to muting or ducking). Use `USAGE_GAME` or `USAGE_MEDIA` output and `AUDIOFOCUS_GAIN`. Do not set bits in `C=91` (mute mask).
6. **Hardware fallbacks to document in the app:**
   - (a) **FM wireless mic plus the built-in tuner**: replicate the BusKtv intent `com.action.ACTION_OPEN_RADIO` with `extra_radio_frequence` (MHz×100, e.g. 8700). This is supported by firmware, but `com.syu.ms` only registers the receiver when `com.aske.carktv.xz` is installed. Otherwise switch radio through the normal radio app or IRemoteModule radio module. Note that the music would then come from Android mixed as a "navi/mix" channel; verify the DSP mixes both.
   - (b) **AUX-in (IN5) with an external analog mic preamp or mixer.** Near-zero latency, but it may replace Android audio rather than mix with it.
   - (c) **An external mixer after the head unit.**
7. **Research-only (root, risky):** if `adb root` works on this `nosec` build, read AK7739 control registers over `/dev/i2c-4` while `com.syu.ms` is idle. Map the MIC-ADC → SDOUT/DAC path-select registers against the AK7739 datasheet (I could not download the PDF; Arrow mirror timed out). An internal mic-monitor route would be **under 3 ms**. Wrong writes can mute or damage the speaker chain, so treat this as a separate, supervised experiment.

---

## 8. Open items and gaps

- I could not read the AK7739 datasheet; the Arrow PDF timed out. Exact ADC/DAC/SRC group delays and the path-select register map are therefore not verified.
- U-code names for C=5–14, 17–23, 33, 35, 36, 44, 54, 57, 73, 81, 83, 95 are not decoded. None of them reach mic or routing code in `C7739`.
- `com.dudu.autoui` (EQ UI, possibly the ducking) was not analyzed.
- No public UIS7870/DUDU7 latency measurements were found. DUDU7 forum posts covered mic gain, front/rear mic switching and TA presence, not latency.

## Sources

- AKM AK7739VQ product page: https://www.akm.com/us/en/products/audio-voice-dsp/lineup-audio-voice-processor/ak7739vq/
- audioXpress, AKM AK7739/AK7737 launch: https://audioxpress.com/news/akm-launches-new-4-channel-32-bit-a-d-converter-and-two-new-multicore-dsp-audio-processors
- AK7739VQ datasheet (Arrow mirror, not readable from here): https://static6.arrow.com/aropdfconversion/15cb64f0f0591d180eee57c3fc47b01bf6e22446/ak7739vq-en-datasheet.pdf
- AOSP AAudio and MMAP: https://source.android.com/docs/core/audio/aaudio
- Android audio latency guide: https://developer.android.com/ndk/guides/audio/audio-latency
- Smule/Oboe latency thresholds: https://android-developers.googleblog.com/2022/02/smule-adopts-googles-oboe-to-improve.html
- 4PDA DUDU7 thread: https://4pda.to/forum/index.php?showtopic=1088920
- DIYMA DUDU7 thread: https://www.diymobileaudio.com/threads/dudu7-game-changer-android-headunit.470412/page-6
- XDA Dudu-OS thread: https://xdaforums.com/t/new-os-coming-for-fyt-devices-dudu-os.4652452/page-17
- XDA FYT UIS7862 general thread: https://forum.xda-developers.com/t/general-fyt-based-spreadtrum-uis7862-unisoc-ums512-q-a-mods-tips-firmware.4396339/page-4
