# R2 audit: DUDU Karaoke Lab — latency traps, USB-mic reliability, karaoke-in-the-car UX

Scope: `cpp/{audio_common.h, engine_base.h, engine_aaudio.cpp, engine_opensl.cpp, engine_usb_uac.cpp, vocal_dsp.h, jni_bridge.cpp}`, `UsbAudioHelper.java`, `SweepRunner.java`, `MainActivity.java`, `AndroidManifest.xml`, `res/xml/usb_audio_filter.xml`. I read every line of these files. Line numbers below refer to the current tree.

**DUDU7 context:** UIS7870, with about 250 ms round trip measured on the built-in mic (see `docs/research-dudu7.md`). WaveEditor sees the USB mic, but OboeTester and Kmic do not. WaveEditor ships its own user-space USB Audio Class driver, just like our `engine_usb_uac.cpp`. So on this unit Android's audio framework (USB HAL / audio policy / snd-usb-audio) does **not** expose the mic. **Direct USB UAC (usbfs) is therefore the main path on DUDU7, not an experiment**, and most P0 items below are on that path. The output side is still AAudio through the Unisoc HAL. It is probably non-FAST with large bursts (about 10–20 ms), which is exactly where several of the traps below bite.

---

## 0. TL;DR — ranked patch list

### P0: bugs and latency killers. Fix before the next car session.

| # | Where | Problem | Fix |
|---|---|---|---|
| P0-1 | `engine_usb_uac.cpp:151`, `:405` | **USB IN URB starvation when the AAudio burst is large.** URBs in flight are clamped to 24 (≤ 24 ms at 1 pkt/URB), and the reap loop is capped at 32 URBs per callback. With a 20 ms output burst (typical for a non-FAST Unisoc path), a single late callback lets the host run out of queued ISO URBs. `ISO_ASAP` then drops whole packets, which you hear as clicks and lost audio. A 40 ms burst loses packets on every callback. | Size the URB queue for `3×burstMs + 10 ms` (cap 128, not 24). Set the reap guard to `inNumUrbs_`. Above about 8 ms output bursts, switch to the reaper thread automatically. Code in §1.3. |
| P0-2 | `UsbAudioHelper.java:419`, `engine_usb_uac.cpp:88,165,186,271,426` | **High-speed `bInterval` is ignored.** It uses `isUac2` as a stand-in for "high speed" and assumes 1 ms per ISO packet everywhere. For an HS device with `bInterval=1` (125 µs) the code sets 4 pkts/URB, thinks it is 4 ms (192 frames) when it is really 0.5 ms, and sets **targetFill = 384 frames = 8 ms**: **~6 ms of pure wasted latency**. Telemetry `lInRepMs`=5 ms is also wrong. With `bInterval=2/3`, URB coverage is 4–8× smaller than assumed, which leads to starvation. Duplex `fillOutUrb` sends 48 frames per *microframe* packet on HS, which is wrong. | Get the speed with `ioctl(fd, USBDEVFS_GET_SPEED)`. Compute `servicePeriodUs = (HS ? 125 : 1000) << (bInterval-1)`. Derive frames/pkt, pkts/URB, URB count and target fill from it. Code in §1.3. |
| P0-3 | `engine_aaudio.cpp:134`, `audio_common.h:157-181` | **Mode-B ring target over-buffers, and the hard cap lets latency sit high for a minute.** `targetFill = max(inBurst,outBurst)+48` adds about `inBurst/2` (and up to a whole `outBurst` when out > in) above what is needed. That is +2 ms at 192/192 and **+10–20 ms with 960-frame bursts**. `hardCap = 4·target + 4·n + 1024` is about **185 ms at n=960** before any trim, and the PI loop corrects at most 0.2%. **A 150 ms backlog after one HAL stall takes about 75 s to drain.** | Use a **min-fill servo** (control the 1–2 s rolling *minimum* fill toward a 0.5–1 ms margin instead of the mean). Add **catch-up**: skip the excess with a 2 ms crossfade when the minimum stays above `margin + 1 ms` for 250 ms. On underrun, grow the margin by `inBurst/4`. Code in §1.1. |
| P0-4 | `engine_usb_uac.cpp:340-368`, `engine_aaudio.cpp:256-273`, `engine_opensl.cpp:234-236` | **Only channel 0 is used.** Stereo USB receivers (most dual wireless-mic karaoke dongles put Mic 1 on L and Mic 2 on R), right-only mics, and the AAudio fallback that reopens input with *unspecified* channels all lose the voice or half the duet. | Add a channel mode, defaulting to **Auto**: sum the live channels, and drop a channel that stays more than 20 dB below the hot one. Also offer L / R / L+R. Code in §1.4. |
| P0-5 | `AndroidManifest.xml:36`, `MainActivity.java:242-252` | **Split-screen kills karaoke.** `configChanges` lacks `smallestScreenSize|screenLayout`, so entering or resizing multi-window *recreates* the Activity. `onDestroy()` then calls `stopAndCloseAllEngines()` and singing stops the moment the user docks YouTube or Spotify beside us. In full-screen YouTube, Android 13 silences AAudio/OpenSL mic capture (no microphone FGS), and the cached-app freezer or the DUDU task-killer can freeze or kill the process. | (a) Add `smallestScreenSize|screenLayout|screenSize|orientation|density` to `configChanges`. (b) Never close the engine in `onDestroy` when `isChangingConfigurations()`. (c) Move engine ownership into **`KaraokeForegroundService`** (§2.1). |
| P0-6 | `MainActivity.java:952,1014`, `SweepRunner.java:256`, `:1331` | **`devs.get(0)` picks the USB device at random.** DUDU units often have USB DVR/dash or 360 cameras (UVC + a UAC mic), USB DACs, or CarPlay dongles. We can claim the camera mic, or detach the audio of a device the car is using. | Score and filter candidates: must have an AS-IN alt; penalise interface class 0x0E (video); boost names like `mic|wireless|karaoke|UHF|receiver`. Remember the user's choice by VID:PID[:serial] and show a picker when there is more than one. §1.5. |
| P0-7 | `engine_aaudio.cpp:248-254`, `engine_usb_uac.cpp:408-411`, `MainActivity.java:163-169` | **No recovery from disconnects.** An AAudio `ERROR_DISCONNECTED` (route change, BT phone connecting at ignition, USB unplug) is only logged, so the engine runs silent. USB `ENODEV` only sets a flag. `USB_DEVICE_DETACHED` only refreshes lists and never stops or re-claims. Each head-unit sleep/wake cycle re-enumerates USB, so after a short stop at a petrol station karaoke is dead until it is manually re-applied. | Error callback → post a restart request to a non-audio thread (the Oboe pattern: close and reopen the same config after 200 ms). USB detach → stop the engine and release. USB attach of the remembered VID:PID → re-claim and restart if karaoke was ON. |

### P1: USB-mic reliability and karaoke UX

| # | Where | Problem → Fix |
|---|---|---|
| P1-1 | `engine_opensl.cpp:22-26` | `rate_` falls back to 48000 and `burstFrames_` is hardcoded 192/96/480. With a native burst of 240/256/480/960 the buffer-queue callbacks beat against the mixer period, so OpenSL is jittery and needs extra buffering (and can miss FAST on devices that have it). → Pass `PROPERTY_OUTPUT_SAMPLE_RATE` / `PROPERTY_OUTPUT_FRAMES_PER_BUFFER` (already read in `JavaAudioEngine.java:73`) through `EngineConfig.nativeRate/nativeBurst`. Use `burst = nativeBurst` and map `bufferBursts` to the *queue depth* (2..4 buffers), not the buffer size. Keep float output (FAST accepts float since Android 7). Add an I16 A/B toggle only as a sweep row. `STREAM_MEDIA` is fine: OpenSL has no GAME stream type, and both map to the music strategy. |
| P1-2 | `UsbAudioHelper.java:378-383` | **Capture gain is never read or set, and AGC is never disabled.** A mic that wakes up at -30 dB or 0% stays there, and our +30 dB digital gain then amplifies ADC noise. → Trace the capture path (USB-streaming OT → FU), read GET_MIN/MAX/RES/CUR, set the FU volume (0 dB default, user slider) and turn **AGC off** (CS 0x07). Persist per VID:PID. Exact requests in §1.6. |
| P1-3 | `UsbAudioHelper.java:445-451` | **Kernel-driver re-attach order bug.** The loop does release(AC) → `USBDEVFS_CONNECT(AC)` *while the AS-IN interface is still claimed by us*. snd-usb-audio probes from the AC interface and skips already-claimed AS interfaces (`"skipping, already claimed"`), so after a Direct-UAC session Android's USB card has **no capture stream** until replug. This affects devices where snd-usb-audio exists, and it also skews later sweep stages. → Release **all** interfaces first, then CONNECT the AC interface last, then sleep ≥ 1 s (not 250 ms) before any AAudio stage. |
| P1-4 | `SweepRunner.java:144-230` | **The sweep is not adaptive.** Every C/D/E/F/G row is derived from the hardcoded `b1` (EXCLUSIVE + VOICE_PERFORMANCE + GAME + built-in mic), whatever A/B found. → Choose the A winner, use it as the base for B, choose the B winner, and derive C..G from it. §1.7. |
| P1-5 | `SweepRunner.java:200`, `:255-262` | **E2 runs only if USB permission already exists**, with no prompt. Answering the brief: when `usbMicId==0` (the DUDU7 case), E2 *does* run, but only if permission was granted earlier; otherwise it is silently skipped. → Before the sweep, if a candidate UAC device lacks permission, request it and block until the permission broadcast arrives (≤ 20 s). Run E2 early (right after A1) because it is the expected winner on DUDU7. Add E2 variants for pkts/URB and the min-fill margin. |
| P1-6 | `engine_aaudio.cpp:344-361` | **Mode A breaks when the bursts differ.** If the input burst (e.g. 960 on Unisoc capture) ≠ output burst, most non-blocking reads return short, the code zero-fills (`fullDuplexGlitch`) and the result is choppy. The trim threshold of `n + 2·inBurst` also allows up to two input bursts of standing latency. → In Mode A, keep a small mono FIFO: read *all available* each callback, output `n` from the FIFO, and keep the cushion at `inBurst/2 + margin` with the same min-fill servo. Or auto-fall back to Mode B when `inBurst != outBurst` or when more than 1% of callbacks are short. |
| P1-7 | `engine_aaudio.cpp:180-207,402-423`, `engine_base.h:332,343`, `jni_bridge.cpp:139-143`, `engine_usb_uac.cpp:410,511` | **Data races that can crash.** `st.tel` (including `std::string` members) is written concurrently by the telemetry thread, the JNI telemetry getter (under `gMutex`), the latency-trial thread (no mutex), the AAudio error callback and the USB RT thread (`errorMsg = "..."` allocates on the RT thread). `runAcousticTrial` holds a raw backend pointer after dropping `gMutex`. `panicMute()` calls `rev.clear()` and writes `masterCur_` from the UI thread while the audio thread runs. → Have a single telemetry writer (only the telemetry thread updates `tel`; others read a snapshot under a small mutex). Use atomic error *codes* from RT/callback threads. Panic sets an atomic flag that the audio thread consumes. Add a `std::shared_ptr` / refcount for the backend during trials. |
| P1-8 | Manifest / MainActivity | **USB permission persistence and auto-start.** The ATTACHED filter exists, which is good: tick "Use by default", and Android 10+ grants USB permission automatically on every attach. But (a) `onNewIntent` is not handled, so attaching the mic does nothing. (b) On Android 10+ a USB device *with audio capture* can only be granted to an app that **already holds RECORD_AUDIO**, so ask for RECORD_AUDIO first, then USB. Handle `onNewIntent(USB_DEVICE_ATTACHED)` → claim and start if karaoke was armed. |
| P1-9 | `vocal_dsp.h` | Karaoke polish: a **zero-latency compressor** (§2.2), **one-tap presets** (§2.3), **auto mic gain + feedback-safe ceiling** (§2.4), **1-tap echo/latency check** (§2.5), and a **variable slap delay** (currently fixed at 95 ms; Echo-Mask needs 30–60 ms). |

### P2: robustness and nice-to-haves

- **URB teardown** (`engine_usb_uac.cpp:235-253`): `DISCARDURB` completes asynchronously, and the non-blocking 64× reap can leave URBs un-reaped before `freeIsoUrbs()`. Today the fd is closed right after, so the kernel drops them. Any future stop/start that keeps the fd open would reap stale pointers into freed memory. → After discard, reap with `poll()` + `REAPURBNDELAY` until every in-flight URB has come back (timeout 100 ms).
- **ADPF:** `adpf_.close()` runs right after an *async* `requestStop`, so `reportWork()` can race the closed session. `adpfTidCaptured_` / `outTid_` are not reset on stop/start of the same instance, so a stale tid gets `createSession` → null → ADPF stays off. → Reset both in `start()`. Close ADPF after `AAudioStream_close` / `waitForStateChange(STOPPED)`. Add the USB reaper tid to the session.
- **AAudio input retry** (`engine_aaudio.cpp:52-58,82`): the retry with UNSPECIFIED channels can give stereo (see P0-4). The rate-mismatch reopen does not retry channels. Log which retry won in telemetry.
- **`autoTuneXruns`** only ever grows the buffer. Add slow decay (−1 burst after 30 s without xruns).
- **UAC parsing:** check UAC1 `wFormatTag` (0x0001 PCM vs 0x0003 IEEE_FLOAT; float-tagged 32-bit subframes are decoded as int32 now). For UAC2 RANGE, ask for 2 bytes first (some devices stall on a 256-byte read; Linux does this two-step). For UAC2 clock selectors, GET_CUR the selected pin instead of assuming pin 1, and verify CLOCK_VALID after setting the rate. Duplex OUT ignores async feedback endpoints, so async USB DACs will drift and click every few minutes (rarely used, but note it).
- **HowlGuard** (`vocal_dsp.h:262-268`) runs `log10f` + `sqrt` per sample. Compare `pk < rms * 10^(cfThr/20)` linearly instead, and hoist the `dbToLin` constants. The reverb comb buffers are not cleared when `reverbOn_` toggles on, so a stale tail can burst out.
- **Car UI:** a PiP mode with RemoteActions (Mute / Preset) floating over YouTube, and an optional `SYSTEM_ALERT_WINDOW` panic bubble.
- **`calcIqr`** returns the full range, not the IQR. Rename it or compute the IQR properly.

---

## 1. Hidden latency traps and bugs: details and exact fixes

### 1.1 Mode-B ring/resampler: `targetFill`, `hardCap`, start order

**Model.** Let `nI` and `nO` be the input and output burst sizes, and `J` the scheduling jitter. Just before an output callback, the fill oscillates over a range of width about `nI` (input lands in chunks of `nI`). That holds whether `nO` is smaller or larger than `nI`. An underrun needs `L_pre < nO`. So the *mean* post-consumption fill only needs to be about `nI/2 + J`. The current `max(nI,nO)+48`:

| nI / nO (frames) | current target | needed (≈ nI/2 + 48) | wasted |
|---|---|---|---|
| 192 / 192 | 240 (5.0 ms) | 144 (3.0 ms) | **2 ms** |
| 960 / 192 (Unisoc capture) | 1008 (21 ms) | 528 (11 ms) | **10 ms** |
| 192 / 960 (non-FAST out) | 1008 (21 ms) | 144 (3 ms) | **18 ms** |
| USB reap-in-CB, nO = 960 | 96 | 96 (OK) | 0 |

The "needed" numbers are theory. Real jitter differs per device, so **servo on the measured minimum instead of a formula**:

```cpp
// in DriftResampler (replace fillEma-vs-targetFill control)
double margin = 48;            // frames of safety above the empty point (≈1 ms), grows on underrun
double winMin = 1e9; int winCbs = 0; int winLen;   // winLen ≈ 1.5 s worth of callbacks
// after consumption each callback:
double post = double(ring.availableToRead());
winMin = std::min(winMin, post);
if (++winCbs >= winLen) {                       // once per window
    minEma = (minEma < 0) ? winMin : 0.7 * minEma + 0.3 * winMin;
    if (winMin > margin + 2.0 * fsIn * 1e-3) {  // >2 ms standing excess for a full window
        size_t drop = size_t(winMin - margin);  // catch-up: skip, with 2 ms crossfade (see below)
        pendingSkip = drop;
    }
    winMin = 1e9; winCbs = 0;
}
const double err = minEma - margin;             // PI on the MINIMUM, not the mean
// ... same PI as now on err, but clamp corr to ±5e-3 while |err| > 1 ms, else ±1e-3
// on underrun: margin = std::min(margin + nI/4, 0.010 * fsIn); primed = false;
```

Crossfaded skip, 0 latency cost and no click: keep the last 96 output samples of the old read position. Advance the ring by `pendingSkip`, then crossfade `out[i] = a*old[i] + (1-a)*new[i]` over 96 samples.

**`hardCap`** (`audio_common.h:157`): replace it with `target + nO + 2*nI` *plus* the catch-up above. The current cap allows about 185 ms at nO=960 with a 75 s drain time.

**Start order** (`engine_aaudio.cpp:145-150`): input then output is **correct**. The resampler priming (`audio_common.h:141-147`) trims any backlog that builds while the output starts, and Mode A drains for 4 callbacks. No change is needed apart from the warm-up.

**`setBufferSizeInFrames`** (`:40-43`): fine (`bufferBursts × burst`, applied before start). The auto-tuner only grows; add the decay from P2.

**Mode A** (`fdDrained_`, `:330-349`): the 4-callback drain is fine. The real problem is the burst mismatch (P1-6) and the `n + 2·inBurst` trim threshold, which allows up to 2 input bursts of standing latency. Use the same min-fill servo on the input backlog.

### 1.2 OpenSL (`engine_opensl.cpp`)

- `:22-26`: replace with
  ```cpp
  rate_        = cfg.sampleRate > 0 ? cfg.sampleRate : (cfg.nativeRate > 0 ? cfg.nativeRate : 48000);
  burstFrames_ = cfg.nativeBurst > 0 ? cfg.nativeBurst : 192;      // PROPERTY_OUTPUT_FRAMES_PER_BUFFER
  queueDepth_  = std::clamp(cfg.bufferBursts, 2, 4);              // SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, queueDepth_
  ```
  If `cfg.sampleRate != nativeRate`, the FAST mixer is never available (AudioFlinger requires the native rate for fast tracks). Log it.
- Java side:
  ```java
  cfg.nativeRate  = Integer.parseInt(am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE));
  cfg.nativeBurst = Integer.parseInt(am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER));
  ```
- Recorder: `SL_DEFAULTDEVICEID_AUDIOINPUT` cannot pick a device. It is irrelevant for the USB mic on DUDU7, because Android does not expose it there.
- Float vs I16: on Android 13, float tracks are FAST-eligible. Keep float, but add I16 as one sweep row (`D2` already covers AAudio).
- Telemetry claims `actualBufOut = 2·burst`, but the real AudioTrack frameCount is larger. Mark OpenSL `l_out_rep_ms` as an estimate.

### 1.3 Direct USB: speed, `bInterval`, URB sizing, reaping

```cpp
#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)   // Linux ≥3.3; returns enum usb_device_speed
#endif
int spd = ioctl(fd_, USBDEVFS_GET_SPEED);        // 1=LOW 2=FULL 3=HIGH 5=SUPER 6=SUPER_PLUS
bool hs = spd >= 3;
// fallback if ioctl fails: hs = isUac2 || bcdUSB>=0x0200 && bInterval==4 (heuristic, log it)
int periodUs   = (hs ? 125 : 1000) << std::max(0, bInterval - 1);   // ISO service interval
double framesPerPkt = inRate_ * periodUs * 1e-6;                     // 48 @FS, 6 @HS bInterval=1
int pktsPerUrb = std::max(1, int(std::lround(500.0 / periodUs)));    // 0.5 ms URBs at HS, 1 pkt at FS
double urbMs   = pktsPerUrb * periodUs * 1e-3;
double outBurstMs = 1000.0 * outBurst_ / outRate_;
inNumUrbs_ = std::clamp(int(std::ceil((3.0 * outBurstMs + 10.0) / urbMs)), 8, 128);
reapGuard_ = inNumUrbs_;                                             // reap everything that completed
actualBurstIn = int(std::lround(framesPerPkt * pktsPerUrb));        // telemetry + targetFill
lInRepMs  = urbMs + 1.0;                                             // not pkts*1ms+1
reapInCallback_ = reapInCallback_ && outBurstMs <= 8.0;              // large bursts → reaper thread
```

- `fillOutUrb` (duplex, `:426`): `nominalFramesPerPkt = outRate_ * periodUsOut * 1e-6`, not `/1000`.
- The `usbfs_memory_mb` default (16 MB) is far above 128 URBs × 0.5 ms.
- **Answer to the brief's question:** with an AAudio burst of 20–40 ms, `guard++ < 32` *barely* covers 20 ms (20 URBs) and fails at 40 ms. `inNumUrbs_` is capped at 24, so a 20 ms burst plus normal Unisoc callback jitter (bunched callbacks, gaps of 25–40 ms) **does** starve the host controller and drop packets. Watch `usb_pkts_err` and gaps in `rxCbLog`, both of which are already logged.
- If the head unit's internal hub is HS and the mic is FS, ISO-IN runs through split transactions on a TT. Some SoC host controllers handle this poorly. If `usb_pkts_err` grows steadily, try 2 pkts/URB and a direct port.

### 1.4 Channel selection (all backends)

```cpp
// per block: track per-channel mean-square with ~300 ms EMA (ms[c])
// mode: 0=AUTO, 1=L, 2=R, 3=SUM
float hot = *std::max_element(ms, ms + ch);
for (int i = 0; i < n; ++i) {
    float s = 0.f;
    for (int c = 0; c < ch; ++c) {
        bool use = mode == 3 || (mode == 0 && ms[c] > hot * 0.01f /* within -20 dB */)
                || (mode == 1 && c == 0) || (mode == 2 && c == 1);
        if (use) s += x[i * ch + c];
    }
    dst[i] = s;        // no /ch: a single live channel must not lose 6 dB; limiter handles sums
}
```

Use the same routine in `convertUsbPacketToMono`, `AAudioBackend::convertToMonoFloat` and the OpenSL input loop. Show the per-channel meters in the USB Lab so the user can *see* which channel the mic is on.

### 1.5 USB device selection

```java
int score(UsbDevice d, ParsedUsbAudio p) {
    if (p.inputs.isEmpty()) return -1;                         // no mic → skip
    int s = 10;
    for (int i = 0; i < d.getInterfaceCount(); i++)
        if (d.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) s -= 50; // dashcam/DVR
    String n = (d.getProductName() + " " + d.getManufacturerName()).toLowerCase(Locale.US);
    if (n.matches(".*(mic|wireless|karaoke|uhf|receiver|k\\d|ktv).*")) s += 30;
    if (p.outputs.isEmpty()) s += 5;                           // pure mic > headset/DAC
    if (savedVidPid.equals(key(d))) s += 100;                  // user's last choice wins
    return s;
}
```

Show a picker when more than one device has a positive score. Store `VID:PID[:serial]` in SharedPreferences. Note that `UsbDevice.getSerialNumber()` needs permission.

### 1.6 Feature Unit gain / AGC (`UsbAudioHelper`)

Find the **capture** FU. The AS-IN alt's `terminalLink` is the USB-streaming **Output Terminal**. Follow `bSourceID` back through FU / Selector / Mixer units until you reach the mic Input Terminal. Descriptor offsets:

- UAC1 OT: `bTerminalID=d[3]`, `bSourceID=d[7]`. UAC2 OT: `bSourceID=d[7]`.
- UAC1 FU (subtype 0x06): `bUnitID=d[3]`, `bSourceID=d[4]`, `bControlSize=d[5]`, `bmaControls[ch]` at `d[6 + ch*bControlSize]`. Bit 0 = mute, bit 1 = volume, bit 6 = AGC.
- UAC2 FU: `bUnitID=d[3]`, `bSourceID=d[4]`, `bmaControls[ch]` = 4 bytes at `d[5 + 4*ch]`, 2 bits per control. Mute = bits 0-1, volume = bits 2-3, AGC = bits 12-13; value 0b11 = host-programmable.

Requests. `wIndex = (unitId << 8) | acIface`. `wValue = (CS << 8) | channel`, where channel 0 is master and 1..n are per channel. Volume CS = 0x02, AGC CS = 0x07, mute CS = 0x01.

```java
// UAC1: GET_CUR 0x81, GET_MIN 0x82, GET_MAX 0x83, GET_RES 0x84 (bmRequestType 0xA1); SET_CUR 0x01 (0x21)
// UAC2: CUR 0x01, RANGE 0x02 (0xA1 GET / 0x21 SET); RANGE returns wNumSubRanges + {MIN,MAX,RES} int16 triples
short getVol(int req) { byte[] b = new byte[2]; conn.controlTransfer(0xA1, req, (0x02<<8)|ch, (fu<<8)|ac, b, 2, 200); return (short)((b[0]&0xFF)|(b[1]<<8)); }
// units: 1/256 dB (signed). 0x8000 = -inf (silence).
int targetQ8 = clamp(userDb * 256, min, max);   // default userDb = 0 dB, or max if max < 0
conn.controlTransfer(0x21, 0x01, (0x02<<8)|ch, (fu<<8)|ac, le16(targetQ8), 2, 200);
conn.controlTransfer(0x21, 0x01, (0x07<<8)|ch, (fu<<8)|ac, new byte[]{0}, 1, 200);  // AGC OFF
```

- Do this **after** `setInterface()`. Some devices reset controls on alt change. Read back GET_CUR and show "USB mic HW gain: X dB (range a..b)".
- Apply to ch 0 *and* each channel; many cheap mics implement only per-channel controls.
- **Use hardware gain first and digital `micGainDb` second.** Analog PGA gain improves SNR; digital gain does not.
- If no permission and the device is untouched (DUDU7: no kernel driver ever initialised it), defaults may be odd. The current mute-clear is good. Keep it, but restrict it to the capture-path FU and verify with GET_CUR.

### 1.7 SweepRunner adaptivity (`SweepRunner.java`)

```java
EngineConfig best = base;
best = runStageAndPick("A", stageA(base));          // pick: ok && conf>0.5 && xruns==0, min median RT
best = runStageAndPick("B", stageB(best));          // presets on top of A winner
best = runStageAndPick("C", stageC(best));
if (full) best = runStageAndPick("D", stageD(best));
runStage("F", f(best)); runStage("E", e(best)); runStage("G", g(best));
```

Build each stage's specs lazily from the previous winner. Report the winner chain in the summary ("A2 → B2 → C1"), so the final "BEST" is a reproducible config that can be applied with one tap in Live mode.

### 1.8 Why OboeTester/Kmic don't see the mic: a 2-minute confirmation (adb)

```
adb shell dumpsys media.audio_policy | grep -iE "HwModule|usb"     # no "usb" module  → policy/HAL lacks USB
adb shell dumpsys audio | grep -iE "usb|wired.*connection"          # any USB_DEVICE connect events?
adb shell ls -l /dev/snd/                                           # no new pcmC1D0c → snd-usb-audio not bound
adb shell dumpsys usb | grep -iA3 "interface.*class=1"              # device visible to UsbManager (it is)
```

If there is no USB module or no ALSA card, AAudio can never select the mic. Usbfs (our E2 path, and WaveEditor's) is the only route. The good news: the kernel never touched the device, so `claimInterface(force)` does not need to detach anything. Android's `claimInterface(force)` only disconnects a driver on `EBUSY`, so it is harmless. `USBDEVFS_CONNECT` on release is also harmless.

---

## 2. Making karaoke great to sing in the car

### 2.1 `KaraokeForegroundService` (background and split-screen survival)

**Why it is needed on Android 13.** Once the activity stops (YouTube or Spotify full-screen), AAudio/OpenSL capture keeps running but returns **silence**. That is the app-op `RECORD_AUDIO` "while-in-use" rule (Android 9+, tightened in 11+). Only a foreground service of type `microphone`, **started while we are in the foreground**, keeps mic access. Usbfs capture is not subject to the mic app-op, but without an FGS the process becomes "cached". The freezer, LMK or the DUDU "background management" killer will then stop it within seconds to minutes. In split-screen both apps are RESUMED (multi-resume, Android 10+), so the mic works there, *if* P0-5's recreation bug is fixed.

**Manifest**
```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
<uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>
<!-- needed when targetSdk >= 34; harmless now -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE"/>
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"/>
<service android:name=".KaraokeService" android:exported="false"
         android:foregroundServiceType="microphone|mediaPlayback"/>
<!-- activity: -->
android:configChanges="orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden|uiMode|density"
android:resizeableActivity="true" android:supportsPictureInPicture="true"
```

**Service (framework APIs only, no androidx; this matches the build)**
```java
public class KaraokeService extends Service {
    static final String CH = "karaoke_live", A_STOP = "stop", A_MUTE = "mute", A_PANIC = "panic";
    static final int ID = 42;

    public static void start(Context c) {               // call ONLY from foreground UI (mic while-in-use rule)
        c.startForegroundService(new Intent(c, KaraokeService.class));
    }
    @Override public int onStartCommand(Intent i, int flags, int startId) {
        String a = (i != null && i.getAction() != null) ? i.getAction() : "";
        EngineController ec = EngineController.get(this);   // process singleton that owns engine + USB claim
        switch (a) {
            case A_PANIC: NativeAudioEngine.nativePanicMute(); ec.setMonitor(false); break;
            case A_MUTE:  ec.setMonitor(!ec.isMonitorOn()); break;
            case A_STOP:  ec.stopAll(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY;
        }
        startForeground(ID, build(ec),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        if (!ec.isOpen()) ec.openActiveAsync(true);
        return START_NOT_STICKY;   // NOT sticky: a background restart would get a silenced mic anyway
    }
    private Notification build(EngineController ec) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, "Live karaoke", NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_mic).setOngoing(true)
            .setContentTitle(ec.isMonitorOn() ? "Mic LIVE" : "Mic muted")
            .setContentText(ec.summary())                       // "USB mic · 23 ms · Car Karaoke"
            .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
            .addAction(act(A_MUTE,  ec.isMonitorOn() ? "Mute" : "Unmute"))
            .addAction(act(A_PANIC, "PANIC"))
            .addAction(act(A_STOP,  "Stop"))
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build();
    }
    private Notification.Action act(String a, String t) {
        PendingIntent pi = PendingIntent.getService(this, a.hashCode(),
            new Intent(this, KaraokeService.class).setAction(a), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, t, pi).build();
    }
    @Override public IBinder onBind(Intent i) { return null; }
    @Override public void onDestroy() { EngineController.get(this).stopAll(); }
}
```

- Move `stopAndCloseAllEngines`, `applyActiveEngineAsync`, the USB claim and the wake lock out of `MainActivity` into `EngineController`. The Activity only renders and sends commands. `onDestroy` no longer touches the engine.
- Start the service when the user taps **MIC MONITOR ON**. Stop it on OFF + Stop.
- **Never request audio focus.** We don't today, which is good: Spotify and YouTube keep playing and both mix in AudioFlinger. Both are on STREAM_MUSIC, so the car volume knob scales music and vocal together and the balance holds.
- Head-unit specifics: request `POST_NOTIFICATIONS`, because DUDU's shade may hide the notification anyway. Tell the user to whitelist Karaoke Lab in DUDU OS "background/auto-start" settings. Offer **PiP** (RemoteActions Mute / Preset / Panic, plus a live level in the PiP view) and an optional `SYSTEM_ALERT_WINDOW` floating mic bubble. On a head unit the floating bubble is the most reachable panic control.
- Re-arm on USB re-attach (P0-7) from inside the service. This is fine: the FGS is already running with type microphone.

### 2.2 Zero-latency vocal compressor: yes, add it

Car cabin road noise runs at 60–70 dBA, with Spotify on top. Singers swing 20–30 dB between verse and chorus. Today quiet phrases vanish and loud ones hit the limiter's tanh (audible grit). A gentle 3:1 compressor *before* the reverb and limiter keeps the vocal in a ~8 dB window above the music. That is the biggest single "sounds like real karaoke" upgrade, and it costs 0 samples. The design is a feed-forward, log-domain, smoothed-gain compressor (Giannoulis/Massberg/Reiss, JAES 2012):

```cpp
// state: float gs = 0.f;  params: T (dBFS), R, W (knee dB), M (makeup dB), aA/aR = coefForMs(atk/rel)
inline float compress(float x) {
    float xdb  = 20.f * std::log10(std::fabs(x) + 1e-6f);
    float over = xdb - T;
    float gc   = (2.f*over < -W) ? 0.f
               : (2.f*over >  W) ? (1.f/R - 1.f) * over
               : (1.f/R - 1.f) * (over + 0.5f*W) * (over + 0.5f*W) / (2.f*W);   // soft knee, gc <= 0
    gs = (gc < gs) ? aA*gs + (1.f-aA)*gc : aR*gs + (1.f-aR)*gc;                  // attack when reducing more
    return x * std::exp2((gs + M) * 0.16609640f);                                 // 10^(dB/20)
}
```

Defaults for the car: `T = -24 dBFS` (after mic gain), `R = 3`, `W = 8 dB`, attack 3 ms, release 150 ms, `M = +5 dB`.

- Chain order: `DC → HPF → gate → EQ → **compressor** → (reverb/echo send) → howl guard → master → limiter`. The limiter stays as a brick wall for the ~3 ms attack overshoot. Raise its threshold to about -3 dBFS once the compressor is in.
- **Feedback caution:** makeup gain raises loop gain at quiet levels one-for-one. Cap `M` with the feedback-safe ceiling (§2.4). Keep the gate (it acts as a downward expander) *before* the compressor, so road noise isn't pumped up between phrases.
- Cost: one `log10` and one `exp2` per sample, about 40–80 ns at 48 kHz mono, which is negligible.

### 2.3 One-tap presets (replace 8 sliders in the car)

| Preset | HPF | Low-mid (250–300 Hz) | Presence 3.2 kHz | Air 10 kHz | Gate | Comp (T/R/M) | Reverb wet / room / predelay | Echo delay / wet / fb | Dry |
|---|---|---|---|---|---|---|---|---|---|
| **Clean** | 100 Hz | −2 dB | +2 dB | +1 dB | −45 dB | −20 / 2.5 / +3 | 0.08 / 0.40 / 10 ms | off | 0 dB |
| **Car Karaoke** (default) | 140 Hz (cuts road rumble and cabin boom) | −3 dB | +4 dB | +2 dB | −40 dB | −24 / 3 / +5 | 0.18 / 0.50 / 20 ms | off | 0 dB |
| **Hall Echo** | 120 Hz | −3 dB | +3 dB | +2 dB | −42 dB | −24 / 3 / +4 | 0.32 / 0.80 / 30 ms | 110 ms / 0.15 / 0.25 | 0 dB |
| **Echo Mask (30–60 ms)** | 140 Hz | −3 dB | +2 dB | 0 dB | −40 dB | −22 / 3 / +4 | 0.15 / 0.55 / 15 ms | **45 ms** / 0.35 / 0.20, LP 3.5 kHz | **−6 dB** |

- **Echo Mask** explained: with 30–60 ms of monitor latency, the delayed voice clashes with the direct acoustic or bone-conducted voice (comb filtering and a "doubling" feel). Lowering the *dry* monitor by 6 dB and adding a clear 45 ms, low-passed, short-feedback echo plus a bit of room makes the brain hear the delay as an effect. Make the echo delay **auto = max(35, measured latency + 10) ms** when the last latency test is valid.
- DSP change needed: `Reverb::slap` is fixed at 95 ms (`vocal_dsp.h:191`). Allocate 300 ms and add `slapDelaySamples` and `slapFeedback` params, plus a `dryGain` param in `VocalChain::process`. Presets are just structs pushed through the existing `nativeSetVocalParams` + `dirtySeq`. Make them crossfade-safe: params are already smoothed, and the biquad coefficient jumps are small enough.
- UI for Live mode: 4 large chips (≥ 64 dp), MIC ± in 3 dB steps, MUTE, and a mic/music balance bar. Keep the sliders under "Advanced".

### 2.4 Auto mic gain, mic/music balance and a feedback-safe ceiling

1. **Mic check (5 s, monitor OFF):** "Stay quiet 1 s, then sing a line." Take the noise floor as the 10th percentile of 50 ms RMS frames in the first second. Take the voice level as the 95th percentile while singing. Set
   `micGainDb = clamp(-18 - voice95_dBFS, -12, +30)`, with the USB hardware FU gain raised first (§1.6), and `gateThr = noiseFloor + 8 dB` (clamped to −60..−30).
2. **Loop gain from the existing chirp test.** The sweep's measured response gives `H(f)` from the speaker out (digital) to the mic in (digital). Compute the peak band gain `G_loop` (1/3-octave max between 200 Hz and 5 kHz). Then:
   **feedback-safe ceiling:** `micGain + compMakeup + master + G_loop ≤ −6 dB` → `masterMax = −6 − G_loop − micGain − M`.
   Show it as a red line on the master slider and clamp in Live mode. This is the proper fix for "howl in a small car cabin", and the HowlGuard becomes a backstop.
3. **Mic/music balance:** with the monitor OFF and music playing, measure the music level at the mic, `L_music`. Then target `vocalOut_dBFS + G_loop ≈ L_music + 4 dB`, capped by the ceiling above. One tap: "Balance to music". Show the result as a two-segment bar (Music | You).

### 2.5 Quick audible latency check (1 tap, no extra signal)

- **Tap/echo check:** with the monitor ON, the user taps the mic grille twice. The mic hears the tap directly, then again after it comes back through the speakers. Take the autocorrelation of the input envelope (1 ms hop) over 5–300 ms and report the first peak more than 3 ms that is ≥ −20 dB relative to the main peak. That number is the **true mic→speaker→mic loop latency, including DSP and air**. It also cross-checks the chirp's `loop_pred_ms`.
- Display: a big number with a colour band: **< 20 ms green** ("feels live"), **20–35 yellow** (use Car Karaoke), **35–60 orange** (auto-suggest **Echo Mask**, which sets the echo to latency + 10 ms), **> 60 red** (suggest FM mic / AUX / external mixer, as the summary already does).
- Also show "Current path: USB mic → AAudio LL (MMAP Y/N), ring X ms, burst Y ms". When the min-fill servo trims latency, the user sees it fall live.

---

## 3. Specific answers to the brief's questions (quick reference)

| Question | Answer |
|---|---|
| `targetFill = max(in,out)+48` | Over-buffers by `nI/2` to `nO`; 2 ms at 192/192, 10–18 ms with 960-frame bursts. Replace with the min-fill servo (P0-3). |
| `fdDrained_` | Fine (4-callback drain). The real Mode-A trap is the burst mismatch (P1-6). |
| `setBufferSizeInFrames` | Correct use; the auto-tuner never shrinks (P2). |
| `openOneStream` retries | The UNSPECIFIED-channels retry can yield stereo, and then only ch 0 is used (P0-4). No output retry. |
| Start order in→out | Correct; priming trims the backlog. |
| OpenSL `burstFrames_` | Hardcoded; use `PROPERTY_OUTPUT_FRAMES_PER_BUFFER` and the native rate (P1-1). MEDIA vs GAME is irrelevant for OpenSL. Float is OK on Android 13. |
| Parser / claim | Parser offsets checked and correct for UAC1/UAC2 AS_GENERAL, FORMAT_TYPE, terminals and clock source/selector. Gaps: FU path tracing, `wFormatTag`, selector GET_CUR (P1-2, P2). `claimInterface(force)` is harmless when unbound. The re-attach order is buggy (P1-3). |
| FU gain | Only mute is cleared; no volume/AGC handling (P1-2). |
| HS vs FS `bInterval` | Not handled; it uses `isUac2` as a proxy and assumes 1 ms everywhere (P0-2). |
| Stereo mics | Channel 0 only (P0-4). |
| Multi-device | `get(0)` (P0-6). |
| `reapInNonBlocking` with 20–40 ms bursts | Starves: 24-URB cap, 32-URB guard (P0-1). |
| `inRate_ != outRate_` in USB mode | Handled by the drift resampler `baseRatio`. Prefer a 48 kHz alt (it does). |
| SweepRunner E2 without Android USB mic | Runs only if USB permission was already granted, with no prompt (P1-5). |
| SweepRunner adaptivity | Not adaptive; C–G hardcode `b1` (P1-4). |

---

## 4. Suggested implementation order (about 2–3 dev days)

1. **P0-1, P0-2, P0-4** (USB engine): speed ioctl, URB sizing, reap guard, channel mix. Then a USB-only car test with 3 configs: E2 at 0.5 ms URBs, E2 at 1 ms, and E2 on the thread.
2. **P0-3** min-fill servo + catch-up in `DriftResampler`, which every Mode-B and USB path shares. Verify `ring_fill_ms` drops and `xruns` stay at 0.
3. **P0-5 + §2.1**: configChanges, then the EngineController + `KaraokeService`. Test YouTube full-screen, split-screen and PiP.
4. **P0-6, P0-7, P1-8**: device picker/persistence, disconnect and re-attach recovery, `onNewIntent`.
5. **P1-2** FU gain/AGC, then **§2.2–2.5**: compressor, presets, mic check, tap echo check.
6. **P1-1, P1-3, P1-4/5, P1-6, P1-7**, then P2.
