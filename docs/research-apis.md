# Android 13 (API 33) Low-Latency Audio: APIs, Direct USB Audio, and Tuning Knobs

Implementation reference for the DUDU7 karaoke app and latency tester. The DUDU7 is a FYT / DuduOS head unit: `uis7870sc_2h10_nosec`, Unisoc UIS7870, arm64, Android 13, AK7739 DSP managed by `com.syu.ms`. It is not rooted.

Each claim carries a confidence tag:
- **[SRC]**: checked against AOSP, Oboe or Linux source, or official docs.
- **[HIGH]**: well-established behaviour, not re-checked line by line for Android 13.
- **[MED]**: likely, but the behaviour differs between versions or OEMs.
- **[DEVICE]**: must be measured or checked on the DUDU7. No amount of research settles it.

---

## 0. Executive summary (read this first)

1. **Measure where the 250 ms goes before optimising anything.** Round-trip latency is output path + input path + air. Every software technique here, including direct USB capture, only shortens the Android-side buffers. If most of the 250 ms is in the speaker chain (Unisoc HAL period size, the I2S link to the AK7739, AK7739 sound-field / EQ / time-alignment processing, MCU amp path), then no app-side API will fix it. In that case only an external hardware path will: a mixer, or *USB/analog out → the head unit's AUX-in*, if AUX-in skips the slow processing. §7 has a decomposition procedure that uses AAudio timestamps and `dumpsys`.
2. **AAudio (raw NDK) is the primary path.** Use `LOW_LATENCY` + `EXCLUSIVE` and do not set a session ID; a session ID removes the `RAW` input/output flag. Leave the sample rate unspecified or match it to the native rate. Set the input preset to `VOICE_PERFORMANCE` (try `UNPROCESSED` and `VOICE_RECOGNITION` too), and the usage to `GAME` or `MEDIA`. AAudio only sees MMAP if the HAL exposes MMAP mixPorts. On a Unisoc car build that is unlikely, so expect the **legacy AudioFlinger FastMixer / FastCapture path**. Whether you got it shows in `AAudioStream_getPerformanceMode()` after open: it reads `LOW_LATENCY` only if the FAST flag was granted. [SRC]
3. **OpenSL ES** on Android 8+ is a wrapper around the same `AudioTrack`/`AudioRecord` client as AAudio's legacy path. It can never use MMAP. It gives *different* latency only when (a) MMAP on the device is worse than FastMixer, (b) its default preset, stream type or buffer sizing routes differently in the vendor HAL, or (c) the vendor's AudioFlinger treats clients differently. It is cheap to implement, so include it as an A/B backend. [HIGH]
4. **Java `AudioTrack`** can get a fast track (`PERFORMANCE_MODE_LOW_LATENCY`, and leave the buffer size unset). **Java `AudioRecord` has no public API to request `AUDIO_INPUT_FLAG_FAST`**, so assume normal capture. The Java threads also don't get SCHED_FIFO. Java is a baseline and comparison path only. [MED]
5. **Direct USB Audio Class capture through usbfs is feasible on unrooted Android 13.** UAPP, USB Audio Recorder PRO and UVC camera apps already do isochronous transfers this way, and libusb supports it via `libusb_wrap_sys_device`. Claim the AudioControl and AudioStreaming interfaces with `force=true`. Set the alt setting and the sample rate via `UsbDeviceConnection`. Pass `getFileDescriptor()` to JNI and stream iso URBs with `USBDEVFS_SUBMITURB` / `USBDEVFS_REAPURB(NDELAY)`. Input latency drops to about 1–3 ms (packets per URB + reap delay); Android's USB path is typically 10–40 ms. **This fixes only the mic side.** A USB mic and the SoC/DSP speaker run on different clocks, so you need a drift-compensating ring buffer (§1.9). [SRC/HIGH]
6. **Direct USB OUT is also feasible.** The killer combination: direct UAC IN + direct UAC OUT on the *same* USB interface (one clock domain, about 4–8 ms round trip), feeding the head unit's AUX-in or an external amp. That skips Android's speaker chain entirely. Whether DUDU7 AUX-in is low-latency is a [DEVICE] question.
7. **Direct ALSA (`/dev/snd/pcmC*D*`) is not feasible unrooted.** SELinux (`audio_device`) blocks it and the HAL holds the PCMs open. The adb shell domain can't do it on user builds either.
8. **Never call `AudioManager.setMode(MODE_IN_COMMUNICATION)`, `setSpeakerphoneOn`, or `setCommunicationDevice`, and never use `USAGE_VOICE_COMMUNICATION` / `VOICE_COMMUNICATION` input.** On FYT units these can switch the MCU/DSP into phone or Bluetooth-call routing, attach AEC/NS (which removes FAST), and go mono. Don't request audio focus either: without a focus request Spotify keeps playing and is not ducked.

---

## 1. AAudio (NDK, `<aaudio/AAudio.h>`, link `-laaudio`)

### 1.1 Constants (API 33 headers) [SRC]

| Group | Constant | Value |
|---|---|---|
| Direction | `AAUDIO_DIRECTION_OUTPUT` / `INPUT` | 0 / 1 |
| Format | `AAUDIO_FORMAT_PCM_I16` / `PCM_FLOAT` / `PCM_I24_PACKED` (31) / `PCM_I32` (31) | 1 / 2 / 3 / 4 |
| Sharing | `AAUDIO_SHARING_MODE_EXCLUSIVE` / `SHARED` | 0 / 1 |
| Performance | `AAUDIO_PERFORMANCE_MODE_NONE` / `POWER_SAVING` / `LOW_LATENCY` | 10 / 11 / 12 |
| Usage | `MEDIA` 1, `VOICE_COMMUNICATION` 2, `VOICE_COMMUNICATION_SIGNALLING` 3, `ALARM` 4, `NOTIFICATION` 5, `NOTIFICATION_RINGTONE` 6, `NOTIFICATION_EVENT` 10, `ASSISTANCE_ACCESSIBILITY` 11, `ASSISTANCE_NAVIGATION_GUIDANCE` 12, `ASSISTANCE_SONIFICATION` 13, `GAME` 14, `ASSISTANT` 16 | |
| Content type | `SPEECH` 1, `MUSIC` 2, `MOVIE` 3, `SONIFICATION` 4 | |
| Input preset | `GENERIC` 1, `CAMCORDER` 5, `VOICE_RECOGNITION` 6, `VOICE_COMMUNICATION` 7, `UNPROCESSED` 9, `VOICE_PERFORMANCE` 10 | |
| Capture policy (29) | `AAUDIO_ALLOW_CAPTURE_BY_ALL` / `SYSTEM` / `NONE` | 1 / 2 / 3 |
| Session | `AAUDIO_SESSION_ID_NONE` / `ALLOCATE` | -1 / 0 |
| Callback result | `AAUDIO_CALLBACK_RESULT_CONTINUE` / `STOP` | 0 / 1 |
| Errors | `DISCONNECTED` -899, `ILLEGAL_ARGUMENT` -898, `INTERNAL` -896, `INVALID_STATE` -895, `UNIMPLEMENTED` -890, `UNAVAILABLE` -889, `TIMEOUT` -885, `WOULD_BLOCK` -884, `INVALID_FORMAT` -883, `OUT_OF_RANGE` -882, `NO_SERVICE` -881, `INVALID_RATE` -880 | |
| MMAP policy (testing API) | `AAUDIO_UNSPECIFIED` 0, `AAUDIO_POLICY_NEVER` 1, `AUTO` 2, `ALWAYS` 3 | |

Not available on API 33: `AAudioStream_getHardwareChannelCount/Format/SampleRate` (API 34), and the public MMAP policy API (public from API 36). `AAudioStreamBuilder_setChannelMask` and the spatialization setters arrived in API 32 and are available.

### 1.2 What the performance mode actually does on Android 13 [SRC]

- **MMAP path** (AAudioService, `MMAP_NOIRQ` HAL stream). Used only if the device's `audio_policy_configuration.xml` has a mixPort with `AUDIO_OUTPUT_FLAG_MMAP_NOIRQ` / `AUDIO_INPUT_FLAG_MMAP_NOIRQ` and the MMAP policy allows it. On Android 13 the policy comes from the HAL (`IAudioFlinger::getMmapPolicyInfos`), falling back to the legacy sysprops `aaudio.mmap_policy` and `aaudio.mmap_exclusive_policy`. [MED on the exact Android 13 plumbing]
  - `EXCLUSIVE` + MMAP: the app writes or reads the DMA buffer directly with no mixer. This is the lowest latency possible, but only one stream per direction is allowed.
  - `SHARED` + MMAP: AAudioService mixes several clients in an MMAP buffer. This usually adds about one burst over EXCLUSIVE.
  - `getSharingMode()` reports `EXCLUSIVE` only if exclusive MMAP was actually granted, so **EXCLUSIVE after open implies MMAP**.
- **Legacy path** (`AudioStreamTrack` / `AudioStreamRecord`, wrapping `AudioTrack` / `AudioRecord`). The requested `LOW_LATENCY` maps to:
  - Output: `AUDIO_OUTPUT_FLAG_FAST`, plus `AUDIO_OUTPUT_FLAG_RAW` when no session ID is requested.
  - Input: `AUDIO_INPUT_FLAG_FAST | AUDIO_INPUT_FLAG_RAW` when `sessionId == AAUDIO_SESSION_ID_NONE`, otherwise `FAST` only. The source comment reads: "If the app asks for a sessionId then it means they want to use effects. So don't use RAW flag."
  - After open, AAudio reads back the flags actually granted. If `FAST` is absent, `getPerformanceMode()` returns `NONE`. **This is the cheapest fast-path detector you have.**
- `POWER_SAVING` maps to the deep-buffer or offload output (tens of ms). `NONE` maps to the normal mixer (one HAL period of about 20 ms, plus client buffers).

### 1.3 Detecting and toggling MMAP (A/B testing) [SRC]

These are hidden "testing" symbols in `libaaudio.so`, declared in `AAudioTesting.h`. Oboe's `AAudioExtensions` / `AAudioLoader` resolves them with `dlsym`:

```cpp
#include <dlfcn.h>
typedef int32_t aaudio_policy_t;
struct AAudioTestingApi {
  int32_t (*setMMapPolicy)(aaudio_policy_t) = nullptr;   // "AAudio_setMMapPolicy"
  aaudio_policy_t (*getMMapPolicy)() = nullptr;          // "AAudio_getMMapPolicy"
  bool (*isMMapUsed)(AAudioStream*) = nullptr;           // "AAudioStream_isMMapUsed"
  bool load() {
    void* h = dlopen("libaaudio.so", RTLD_NOW);   // NDK public lib: allowed by linker namespaces
    if (!h) return false;
    setMMapPolicy = (int32_t(*)(aaudio_policy_t)) dlsym(h, "AAudio_setMMapPolicy");
    getMMapPolicy = (aaudio_policy_t(*)()) dlsym(h, "AAudio_getMMapPolicy");
    isMMapUsed    = (bool(*)(AAudioStream*)) dlsym(h, "AAudioStream_isMMapUsed");
    return isMMapUsed != nullptr;            // any may be null -> fall back to heuristics
  }
};
// A/B: api.setMMapPolicy(AAUDIO_POLICY_NEVER /*1*/) before opening -> forces legacy path (per process).
//      api.setMMapPolicy(AAUDIO_POLICY_AUTO /*2*/) -> default behaviour.
```

- `setMMapPolicy` changes only *this process's* AAudio client policy. It cannot turn MMAP on if the HAL lacks it.
- Oboe exposes the same calls as `oboe::OboeExtensions::isMMapUsed(stream)` / `setMMapEnabled(bool)` / `isMMapSupported()`, documented as "for testing only".
- Fallback detection if the symbols are missing:
  1. `getSharingMode()==EXCLUSIVE` means MMAP.
  2. `adb shell dumpsys media.aaudio` lists MMAP endpoints and streams.
  3. `adb shell dumpsys media.audio_flinger` shows "MmapPlaybackThread" / "MmapCaptureThread" while your stream runs.
  4. `adb shell getprop | grep aaudio` (values 1/2/3 as above; absent usually means no MMAP).
- System properties can't be set without root.

### 1.4 Input presets: behaviour and FAST eligibility

| Preset (AAudio / Java `MediaRecorder.AudioSource`) | Value | Intended processing | FAST capture eligible? |
|---|---|---|---|
| `GENERIC` (`MIC`) | 1 | Device default. OEMs may apply AGC/NS. | Yes if no software pre-processing is attached and the rate and channel mask match |
| `CAMCORDER` | 5 | Camera-oriented mic, often with processing | Usually yes, but may route to a different mic or path |
| `VOICE_RECOGNITION` | 6 | **CDD: NS and AGC, if present, must be disabled**; flat response. **AAudio's default preset.** | Yes |
| `VOICE_COMMUNICATION` | 7 | **AEC + NS (+AGC) auto-attached** via `audio_effects.xml <preprocess>`; the HAL may switch to a VoIP input path | **Usually NO.** Software pre-processing makes `EffectChain::checkInputFlagCompatibility` strip FAST/RAW. Avoid. |
| `UNPROCESSED` | 9 | Raw: no NS/AGC/AEC, flat. Only if `AudioManager.getProperty(PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)=="true"`; otherwise the device may substitute another source. | Yes |
| `VOICE_PERFORMANCE` (API 29) | 10 | AAudio docs: for live performance (karaoke); processing tuned for real-time and low latency | Yes, and it's the semantically correct choice |

Practical rules [HIGH/SRC]:
- Disabling an attached effect does **not** restore FAST. The compatibility check looks at the effects present in the session chain, not whether they're enabled. The only fix is a source that gets no pre-processing auto-attached: `VOICE_PERFORMANCE`, `UNPROCESSED`, `VOICE_RECOGNITION`, or `GENERIC` on most builds.
- Don't call `setSessionId(AAUDIO_SESSION_ID_ALLOCATE)` on the input. It drops `RAW` and invites effects.
- Presets can select **different HAL input routes and buffer sizes** in vendor HALs. On Unisoc, `VOICE_RECOGNITION` may go through a DSP NR path, for example. **Test every preset**: latency can differ by tens of ms. [DEVICE]
- The car's built-in mic may be wired to the Bluetooth module for hands-free, with Android seeing a separate ADC or the DSP's ADC. A different preset can even mean a different physical mic. [DEVICE]

### 1.5 Usage: FAST output, mixing with Spotify, no ducking

| Usage | Stream / strategy | FAST possible | Mixes with Spotify without ducking | Notes |
|---|---|---|---|---|
| `GAME` (14) | `STREAM_MUSIC` / media strategy | Yes | Yes (no focus request) | **Recommended.** |
| `MEDIA` (1) | `STREAM_MUSIC` / media | Yes | Yes | Also fine. Pair with `CONTENT_TYPE_MUSIC`. |
| `ASSISTANT` (16) | `STREAM_ASSISTANT` (media-like strategy) | Usually | Head unit MCU may treat it like voice prompts and duck media | Avoid |
| `ASSISTANCE_NAVIGATION_GUIDANCE` (12) | Navigation strategy | Usually | **FYT/DuduOS MCU "nav mixing" may duck the radio/media source** | Avoid |
| `VOICE_COMMUNICATION` (2) | `STREAM_VOICE_CALL` / phone strategy | Often **no**: VoIP output mixPort (`VOIP_RX`, 20 ms) | Different volume curve, may go mono or front-only, may switch the MCU to call mode | **Never** |

- FAST output is about **flags plus format, not usage**. Usage decides *which output* (mixPort) the policy picks. In AAOS bus routing, usage also picks the bus. DuduOS is phone-style Android, not AAOS. [MED][DEVICE: check with `dumpsys media.audio_policy`]
- Ducking and pausing of Spotify only happen through **audio focus**. AAudio and OpenSL never request focus, and Java only does if you call `requestAudioFocus`. So don't request focus. [HIGH]
- Optional: `AAudioStreamBuilder_setAllowedCapturePolicy(b, AAUDIO_ALLOW_CAPTURE_BY_NONE)`. This keeps the stream out of playback-capture duplication if a screen recorder or projection app is capturing. It has no latency cost.

### 1.6 Format, channels, sample rate [SRC/HIGH]

AudioFlinger FAST **output** conditions (`PlaybackThread::createTrack_l`):
- frameCount is 0 or ≥ the HAL frame count;
- linear PCM;
- channel mask equals the sink mask, **or mono into stereo** (explicitly allowed);
- **`sampleRate == HAL output rate`**;
- the thread `hasFastMixer()` (exists only if the HAL period is shorter than the "normal" ~20 ms mix period);
- a free fast-track slot (at most 8);
- no non-fast-compatible software effects on that session.

FAST **input** conditions (`RecordThread::createRecordTrack_l`):
- frameCount ≤ pipe depth;
- linear PCM;
- **channel mask == HAL input mask**;
- **sampleRate == HAL input rate**;
- `hasFastCapture()`, which needs a **HAL input period under 12 ms** (`kMinNormalCaptureBufferSizeMs`) in the default `FastCapture_Static` mode;
- a free slot;
- no software pre-processing.

Consequences:
- **Sample rate:** don't set it (`AAUDIO_UNSPECIFIED`), then read the result with `AAudioStream_getSampleRate()`. Or set it to `AudioManager.getProperty(PROPERTY_OUTPUT_SAMPLE_RATE)`, usually `"48000"`. 44100 on a 48 k HAL means no FAST and an extra resampler buffer. Car mic inputs are sometimes 16 kHz HAL streams. If the input HAL rate differs from the output, FAST capture only works at the input's native rate, so you resample in the app (Oboe's `SampleRateConversionQuality`, or your own polyphase resampler).
- **Format:** FastMixer accepts I16 and FLOAT. In MMAP, AAudio's client flow graph converts. The latency effect is negligible. Use FLOAT for DSP, or I16 if you want zero conversions on the legacy input path. (One Pixel HAL commit notes that "AudioRecord not support PCM_FLOAT on FAST path yet" for some HALs, so test I16 on input if FLOAT input loses FAST.) [SRC]
- **Channels:** output mono is fine. Input should match the HAL mask, typically stereo on HU codecs. Try both and read back `getPerformanceMode()`.
- Query natives in Java: `AudioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)` and `PROPERTY_OUTPUT_FRAMES_PER_BUFFER` (the FastMixer burst). Feature flags: `PackageManager.FEATURE_AUDIO_LOW_LATENCY` (`android.hardware.audio.low_latency`), `FEATURE_AUDIO_PRO`.

### 1.7 Builder recipe (output + input) [SRC]

```cpp
static AAudioStream* openStream(aaudio_direction_t dir, int32_t deviceId, int32_t rate,
                                int32_t channels, aaudio_format_t fmt, int32_t preset,
                                AAudioStream_dataCallback cb, void* user,
                                aaudio_sharing_mode_t share = AAUDIO_SHARING_MODE_EXCLUSIVE) {
  AAudioStreamBuilder* b = nullptr;
  if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return nullptr;
  AAudioStreamBuilder_setDirection(b, dir);
  AAudioStreamBuilder_setDeviceId(b, deviceId);           // AudioDeviceInfo.getId(), 0 = default
  AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
  AAudioStreamBuilder_setSharingMode(b, share);           // falls back to SHARED automatically
  AAudioStreamBuilder_setFormat(b, fmt);
  AAudioStreamBuilder_setChannelCount(b, channels);       // or AAUDIO_UNSPECIFIED
  AAudioStreamBuilder_setSampleRate(b, rate);             // AAUDIO_UNSPECIFIED preferred
  // DO NOT call setSessionId (keeps RAW flag); DO NOT call setFramesPerDataCallback
  // (a fixed callback size inserts a block-adapter = extra latency unless == burst).
  if (dir == AAUDIO_DIRECTION_OUTPUT) {
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_GAME);
    AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MUSIC);
    AAudioStreamBuilder_setAllowedCapturePolicy(b, AAUDIO_ALLOW_CAPTURE_BY_NONE);
  } else {
    AAudioStreamBuilder_setInputPreset(b, preset);         // AAUDIO_INPUT_PRESET_VOICE_PERFORMANCE
  }
  if (cb) AAudioStreamBuilder_setDataCallback(b, cb, user);
  AAudioStreamBuilder_setErrorCallback(b, onError, user);  // reopen on DISCONNECTED (off-thread!)
  AAudioStream* s = nullptr;
  aaudio_result_t r = AAudioStreamBuilder_openStream(b, &s);
  AAudioStreamBuilder_delete(b);
  return r == AAUDIO_OK ? s : nullptr;
}
// After open, LOG EVERYTHING (this is the measurement data):
// getSharingMode, getPerformanceMode, isMMapUsed (dlsym), getSampleRate, getFormat,
// getChannelCount, getFramesPerBurst, getBufferCapacityInFrames, getBufferSizeInFrames,
// getDeviceId, getInputPreset/getUsage.
```

Error callback rule: on `AAUDIO_ERROR_DISCONNECTED` (USB unplug, route change), signal another thread to stop, close and reopen. Never do that inside the callback.

### 1.8 Buffer tuning (output) and the xrun loop [SRC/HIGH]

- `burst = AAudioStream_getFramesPerBurst(out)`.
- `AAudioStream_setBufferSizeInFrames(out, k*burst)` returns the actual value, clamped to capacity. This is your output latency knob: added latency ≈ `bufferSize / rate`.
- Typical minimum stable k: MMAP EXCLUSIVE 1–2; legacy fast track 2 (AudioFlinger allocates at least 2× the fast-mixer frames for fast tracks); normal tracks are not adjustable in any useful way.
- For **input** streams, buffer size is not a latency knob. Input latency is whatever sits unread in the FIFO. Keep it drained (§1.9).

```cpp
// Called from a non-RT control thread every ~100 ms (NOT from the audio callback):
struct LatencyTuner {
  int32_t burst, k = 1, kMax, lastXruns = 0, stableTicks = 0;
  void tick(AAudioStream* out) {
    int32_t x = AAudioStream_getXRunCount(out);
    if (x > lastXruns) { k = std::min(k + 1, kMax); stableTicks = 0; }
    else if (++stableTicks > 600 && k > 1) { /* optional: try going down after 60 s clean */ k--; stableTicks = 0; }
    lastXruns = x;
    AAudioStream_setBufferSizeInFrames(out, k * burst);
  }
};
```

`getXRunCount` counts underruns for output and overruns for input. On the legacy *input* path it may always report 0. Detect overruns there yourself, using frame-position gaps from `getTimestamp`.

### 1.9 Full-duplex architecture

**Option A: output callback drives input (Oboe `FullDuplexStream` pattern). Best for same-clock devices** (built-in mic + speaker on the same codec/DSP clock).
- Open the input stream *without* a callback, and the output stream *with* one.
- In each output callback, call `AAudioStream_read(in, buf, n, 0 /*timeout=0, non-blocking*/)`. A non-blocking read is allowed inside a callback; a blocking one is not.
- Start: start the input, then the output. For the first callbacks, **drain** the input (read everything available and throw it away) and output silence until the input fill is stable. Then keep a cushion of `inputCushionBursts = 1` (Oboe's `mNumInputBurstsCushion` idea).
- Steady state: measure `avail = AAudioStream_getFramesWritten(in) - AAudioStream_getFramesRead(in)`. If `avail > n + cushion + inBurst`, discard the excess. That trims creep. If `avail < n`, read what's there and zero-fill, which counts as a glitch.
- Pros: one RT thread (the AAudio output callback is SCHED_FIFO), no extra ring buffer, latency = input cushion + output buffer. Cons: it assumes the clocks are equal. Slow drift becomes periodic trims and glitches.

**Option B: separate producer → lock-free SPSC ring → output callback consumer. Required for async clocks** (USB mic → SoC speaker, direct-USB capture thread, Java capture).
- The producer is either an AAudio input callback, a usbfs reaper (§4), or done *inside* the output callback via `REAPURBNDELAY` (see §4.9: this uses the SCHED_FIFO thread for free).
- Add a drift-compensating resampler in front of the consumer.

**Option C: input callback drives output writes** (non-blocking `AAudioStream_write`). Rarely better. Partial writes drop data. Avoid.

#### SPSC ring (single producer, single consumer, wait-free)
```cpp
template<typename T> class SpscRing {
  std::vector<T> buf; const uint64_t mask;
  alignas(64) std::atomic<uint64_t> w{0};
  alignas(64) std::atomic<uint64_t> r{0};
public:
  explicit SpscRing(size_t pow2) : buf(pow2), mask(pow2 - 1) {}
  size_t availableToRead() const { return w.load(std::memory_order_acquire) - r.load(std::memory_order_relaxed); }
  size_t write(const T* src, size_t n) {
    uint64_t wi = w.load(std::memory_order_relaxed), ri = r.load(std::memory_order_acquire);
    n = std::min<size_t>(n, buf.size() - (wi - ri));
    for (size_t i = 0; i < n; ++i) buf[(wi + i) & mask] = src[i];
    w.store(wi + n, std::memory_order_release); return n;
  }
  size_t read(T* dst, size_t n) {
    uint64_t ri = r.load(std::memory_order_relaxed), wi = w.load(std::memory_order_acquire);
    n = std::min<size_t>(n, wi - ri);
    for (size_t i = 0; i < n; ++i) dst[i] = buf[(ri + i) & mask];
    r.store(ri + n, std::memory_order_release); return n;
  }
  void skip(size_t n) { r.fetch_add(std::min(n, availableToRead()), std::memory_order_release); }
};
```

#### Clock-drift math
- Two crystals are typically ±20–50 ppm each, so the relative error is up to about 100 ppm. Cheap USB mics are occasionally 200–500 ppm off. At 48 kHz, 100 ppm = **4.8 frames/s**. A 2 ms (96-frame) cushion runs out or doubles in about **20 s**. Ignoring drift guarantees periodic glitches, or latency creep if you use a large buffer.
- Fill dynamics: with input rate `f_in`, output rate `f_out`, and resampler ratio `ρ` = input frames consumed per output frame:
  `dF/dt = f_in − ρ·f_out`, so in steady state `ρ* = f_in / f_out`.
- **Measure the fill at a fixed phase**: in the output callback *after* consuming. Smooth it with an EMA, `F̄ += α(F − F̄)`, α≈0.02–0.05 per callback. Input arrives in chunks (USB: 1 ms; AAudio: bursts), so the raw fill is a sawtooth.
- PI control with error `e = F̄ − F*` in frames: `ρ = 1 + Kp·e + Ki·∫e dt`, clamped to `1 ± 1e-3`.
  - P only: `de/dt = −Kp·f_out·e`, so the time constant is `τ = 1/(Kp·f_out)`.
  - Choose τ ≈ 1 s at 48 kHz: **Kp ≈ 2.1e-5 /frame**.
  - Critically damped (ζ=1): `Ki = Kp²·f_out/4 ≈ 5.2e-6 /(frame·s)`.
  - Clamp the integrator; at 100 ppm it settles at about 19 frame·s.
- Feed-forward (optional, better): estimate `f_in/f_out` from timestamps over 5–10 s windows. For AAudio use `AAudioStream_getTimestamp(CLOCK_MONOTONIC)`; for USB use the reaped frame count against `CLOCK_MONOTONIC`. Use that as the base ratio and let the PI loop trim the remainder.
- Target fill `F*` (after consumption) = input chunk size + jitter margin. For direct USB with 1-packet URBs reaped in the output callback, that's about 48–96 frames (1–2 ms). For AAudio input bursts it's about 1 input burst.
- Startup: prime to `F* + outputBurst` before consuming. On underrun, output silence, re-prime, and count the glitch.

#### Resampler (4-point cubic Hermite / Catmull-Rom, mono)
```cpp
static inline float hermite4(float xm1, float x0, float x1, float x2, float t) {
  const float c0 = x0, c1 = 0.5f * (x1 - xm1);
  const float c2 = xm1 - 2.5f * x0 + 2.0f * x1 - 0.5f * x2;
  const float c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1);
  return ((c3 * t + c2) * t + c1) * t + c0;
}
struct DriftResampler {           // pulls from ring at ratio rho (input frames per output frame)
  float h[4] = {0,0,0,0}; double phase = 0.0;
  // returns false on underrun
  bool process(SpscRing<float>& ring, float* out, int n, double rho) {
    for (int i = 0; i < n; ++i) {
      while (phase >= 1.0) {                 // advance history by one input sample
        float s; if (ring.read(&s, 1) != 1) return false;
        h[0] = h[1]; h[1] = h[2]; h[2] = h[3]; h[3] = s; phase -= 1.0;
      }
      out[i] = hermite4(h[0], h[1], h[2], h[3], (float)phase);  // interpolates between h[1], h[2]
      phase += rho;
    }
    return true;
  }
};
```
The added latency is about 2 samples (0.04 ms). Linear interpolation is fine for voice too. At ratios within 1e-3, the aliasing from either is inaudible.

A cheaper alternative is **drop/slip**. If `F̄ > F* + H` for M consecutive callbacks, drop 1 frame; if `F̄ < F* − H`, duplicate 1 frame. Do it at a low-amplitude point, or crossfade across 16–32 samples. At 100 ppm that's about 5 slips per second. It works but is audible on sustained tones, so use the resampler for the final product and keep slip as a fallback mode for A/B testing.

### 1.10 Measuring latency with timestamps (for §7) [SRC]
```cpp
// Output: how long until the frame I write now reaches the HAL-reported presentation point.
int64_t pos, tNs; AAudioStream_getTimestamp(out, CLOCK_MONOTONIC, &pos, &tNs);
int64_t now = nowNs();
double hwIndexNow = pos + (now - tNs) * rate / 1e9;
double outLatencyMs = (AAudioStream_getFramesWritten(out) - hwIndexNow) * 1000.0 / rate;
// Input: how long ago the frame I read next was captured by the ADC (per HAL).
AAudioStream_getTimestamp(in, CLOCK_MONOTONIC, &pos, &tNs);
double capIndexNow = pos + (now - tNs) * rate / 1e9;
double inLatencyMs = (capIndexNow - AAudioStream_getFramesRead(in)) * 1000.0 / rate;
```
These numbers include only what the **HAL reports** (`get_presentation_position` / `get_capture_position`). Acoustic round trip minus (outLatency + inLatency) is roughly the "invisible" part: DSP, MCU, amp and air. That is the diagnostic that decides whether a hardware mixer is mandatory. Legacy input may return `AAUDIO_ERROR_INVALID_STATE` or `UNIMPLEMENTED` for timestamps. Call `getTimestamp` only while the stream is running, never from the callback in tight loops.

---

## 2. OpenSL ES vs raw AAudio vs Oboe

### 2.1 Why OpenSL ES can differ from AAudio on Unisoc / MTK / car builds [HIGH/MED]
On Android 8+, OpenSL ES (`libOpenSLES` → `libwilhelm`) is implemented on `AudioTrack` / `AudioRecord`, the same client classes as AAudio's legacy path. It **cannot** use MMAP. Measurable differences come from:
1. **MMAP is worse than FastMixer on the device.** Some MTK and early-MMAP devices have large MMAP bursts, or shared-MMAP mixing adds a burst; OpenSL's FastMixer path then wins. This doesn't apply if the DUDU7 has no MMAP. [DEVICE]
2. **Different default preset and stream.** The OpenSL recorder default (`SL_ANDROID_RECORDING_PRESET_NONE`, which maps to the platform default source) and AAudio's default (`VOICE_RECOGNITION`) can pick **different HAL input routes and period sizes** in the vendor HAL.
3. **Buffer sizing.** OpenSL makes you enqueue explicit buffers: 2 × the native burst is the classic minimum. AAudio legacy sizes its buffers itself. A badly tuned vendor `AudioTrack` minimum can make either one bigger.
4. **Vendor AudioFlinger patches** that key on client properties, such as package allow-lists for FAST or "game mode" boosts. Rare, but seen in Chinese ROMs. [DEVICE: compare `dumpsys media.audio_flinger` track flags for both backends]
5. **Format conversion.** AAudio's client flow graph may insert conversion stages (channel count, format) that OpenSL passes to AudioFlinger instead.

Conclusion: OpenSL ES at best equals AAudio-legacy-with-the-same-flags, give or take a burst. It's still worth shipping as a backend because it is about 400 lines of code and settles items 2–4 empirically.

### 2.2 OpenSL ES exact flags (`<SLES/OpenSLES.h>`, `<SLES/OpenSLES_Android.h>`, link `-lOpenSLES`) [SRC]

```c
// OpenSLES_AndroidConfiguration.h
#define SL_ANDROID_KEY_PERFORMANCE_MODE  ((const SLchar*) "androidPerformanceMode")
#define SL_ANDROID_PERFORMANCE_NONE            ((SLuint32) 0x00000000)
#define SL_ANDROID_PERFORMANCE_LATENCY         ((SLuint32) 0x00000001)  // FAST (+RAW)
#define SL_ANDROID_PERFORMANCE_LATENCY_EFFECTS ((SLuint32) 0x00000002)  // FAST, effects allowed
#define SL_ANDROID_PERFORMANCE_POWER_SAVING    ((SLuint32) 0x00000003)  // deep buffer
#define SL_ANDROID_KEY_RECORDING_PRESET  ((const SLchar*) "androidRecordingPreset")
#define SL_ANDROID_RECORDING_PRESET_NONE                ((SLuint32) 0x00000000)
#define SL_ANDROID_RECORDING_PRESET_GENERIC             ((SLuint32) 0x00000001)
#define SL_ANDROID_RECORDING_PRESET_CAMCORDER           ((SLuint32) 0x00000002)
#define SL_ANDROID_RECORDING_PRESET_VOICE_RECOGNITION   ((SLuint32) 0x00000003)
#define SL_ANDROID_RECORDING_PRESET_VOICE_COMMUNICATION ((SLuint32) 0x00000004)
#define SL_ANDROID_RECORDING_PRESET_UNPROCESSED         ((SLuint32) 0x00000005)
// (no VOICE_PERFORMANCE preset in OpenSL ES)
#define SL_ANDROID_KEY_STREAM_TYPE  ((const SLchar*) "androidPlaybackStream")
#define SL_ANDROID_STREAM_VOICE 0  SYSTEM 1  RING 2  MEDIA 3  ALARM 4  NOTIFICATION 5
// Locator / format
SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE == 0x800007BD
SL_ANDROID_DATAFORMAT_PCM_EX == 0x4 ; SL_ANDROID_PCM_REPRESENTATION_SIGNED_INT 1 / UNSIGNED_INT 2 / FLOAT 3
```

The fast-path checklist:
- Locator `SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE` with **2 buffers**, each exactly `PROPERTY_OUTPUT_FRAMES_PER_BUFFER` frames (or 1 burst for input).
- PCM I16 or float (`SLAndroidDataFormat_PCM_EX`).
- `sampleRate` in **milliHz**, equal to the native rate (`48000*1000`).
- Request **only** `SL_IID_ANDROIDSIMPLEBUFFERQUEUE` + `SL_IID_ANDROIDCONFIGURATION` (+ `SL_IID_PLAY` / `SL_IID_RECORD`, which are implicit). **Do not request** `SL_IID_EFFECTSEND`, `SL_IID_ENVIRONMENTALREVERB`, `SL_IID_BASSBOOST`, `SL_IID_EQUALIZER`, `SL_IID_VIRTUALIZER`, `SL_IID_ANDROIDEFFECT*`, or `SL_IID_PLAYBACKRATE`. libwilhelm downgrades `LATENCY` to `LATENCY_EFFECTS` or `NONE` if you do.
- `SL_IID_VOLUME` is OK.
- Output mix: `CreateOutputMix(engine, &mix, 0, NULL, NULL)` with no reverb.
- Set the configuration **before `Realize`**. The Android configuration interface is the one interface you may get on an unrealized object. After `Realize`, call `GetConfiguration(SL_ANDROID_KEY_PERFORMANCE_MODE)`. libwilhelm writes back the *actual* mode, so it reads `NONE` if FAST was denied.
- OpenSL ES cannot target a specific device ID. Routing follows policy: a plugged USB mic usually wins for capture.

```c
// Player
SLDataLocator_AndroidSimpleBufferQueue locBq = { SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, 2 };
SLAndroidDataFormat_PCM_EX pcm = { SL_ANDROID_DATAFORMAT_PCM_EX, 2, 48000 * 1000, 32, 32,
    SL_SPEAKER_FRONT_LEFT | SL_SPEAKER_FRONT_RIGHT, SL_BYTEORDER_LITTLEENDIAN,
    SL_ANDROID_PCM_REPRESENTATION_FLOAT };
SLDataSource src = { &locBq, &pcm };
SLDataLocator_OutputMix locMix = { SL_DATALOCATOR_OUTPUTMIX, outputMixObj };
SLDataSink snk = { &locMix, NULL };
const SLInterfaceID ids[] = { SL_IID_ANDROIDSIMPLEBUFFERQUEUE, SL_IID_ANDROIDCONFIGURATION };
const SLboolean req[]     = { SL_BOOLEAN_TRUE, SL_BOOLEAN_TRUE };
(*engine)->CreateAudioPlayer(engine, &playerObj, &src, &snk, 2, ids, req);
SLAndroidConfigurationItf cfg;
(*playerObj)->GetInterface(playerObj, SL_IID_ANDROIDCONFIGURATION, &cfg);
SLuint32 perf = SL_ANDROID_PERFORMANCE_LATENCY;
(*cfg)->SetConfiguration(cfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &perf, sizeof(perf));
SLint32 stream = SL_ANDROID_STREAM_MEDIA;
(*cfg)->SetConfiguration(cfg, SL_ANDROID_KEY_STREAM_TYPE, &stream, sizeof(stream));
(*playerObj)->Realize(playerObj, SL_BOOLEAN_FALSE);
SLuint32 got = 0, sz = sizeof(got);
(*cfg)->GetConfiguration(cfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &sz, &got);  // verify LATENCY

// Recorder
SLDataLocator_IODevice locDev = { SL_DATALOCATOR_IODEVICE, SL_IODEVICE_AUDIOINPUT,
                                  SL_DEFAULTDEVICEID_AUDIOINPUT, NULL };
SLDataSource rsrc = { &locDev, NULL };
SLDataLocator_AndroidSimpleBufferQueue rbq = { SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, 2 };
SLAndroidDataFormat_PCM_EX rpcm = { SL_ANDROID_DATAFORMAT_PCM_EX, 1 /*or 2: match HAL*/, 48000*1000,
    16, 16, SL_SPEAKER_FRONT_CENTER, SL_BYTEORDER_LITTLEENDIAN, SL_ANDROID_PCM_REPRESENTATION_SIGNED_INT };
SLDataSink rsnk = { &rbq, &rpcm };
(*engine)->CreateAudioRecorder(engine, &recObj, &rsrc, &rsnk, 2, ids, req);
(*recObj)->GetInterface(recObj, SL_IID_ANDROIDCONFIGURATION, &rcfg);
SLuint32 preset = SL_ANDROID_RECORDING_PRESET_UNPROCESSED;   // A/B: VOICE_RECOGNITION, GENERIC
(*rcfg)->SetConfiguration(rcfg, SL_ANDROID_KEY_RECORDING_PRESET, &preset, sizeof(preset));
SLuint32 rperf = SL_ANDROID_PERFORMANCE_LATENCY;
(*rcfg)->SetConfiguration(rcfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &rperf, sizeof(rperf));
(*recObj)->Realize(recObj, SL_BOOLEAN_FALSE);
```

Full duplex in OpenSL:
- Enqueue the input buffer callback → SPSC ring → the player buffer-queue callback dequeues and enqueues the next output buffer.
- Prime the player with 2 silent buffers. Start the recorder first, then the player.
- OpenSL callbacks run on AudioTrack/AudioRecord callback threads. These get FIFO priority when the track is FAST.

### 2.3 Raw NDK vs Oboe: recommendation

| | Raw AAudio + raw OpenSL ES | Oboe (prefab AAR `com.google.oboe:oboe:1.9.x`+) |
|---|---|---|
| Build | `target_link_libraries(app aaudio OpenSLES log android)`; no deps | Gradle `buildFeatures { prefab true }` + `find_package(oboe REQUIRED CONFIG)` + `oboe::oboe`. Also clean, adds about 300 KB `liboboe.so` (or static) |
| Control | Every flag, explicit preset and usage values, exact OpenSL interface list, own MMAP dlsym | Nearly all flags. Some are hidden behind quirk workarounds (QuirksManager may silently change buffer margins or disable MMAP on some devices) |
| Extras | Must write: block adapter, SRC, full-duplex helper, latency tuner (all in this doc, about 1–1.5 kLOC) | `FullDuplexStream`, `LatencyTuner`, built-in SRC/format/channel conversion, `OboeExtensions` (MMAP), ADPF `setPerformanceHintEnabled` |
| Transparency | Exactly what you configured is what you measure | Must log `getAudioApi()`, `usesAAudio()`, actual modes. Conversions may hide the fact that the native rate wasn't used |

**Recommendation:** implement **raw AAudio and raw OpenSL ES as the primary backends**, so every flag is explicit and logged. Then **add Oboe as a third "reference" backend** through prefab (a one-hour job). It cross-checks your implementation against OboeTester's 250 ms and gives a known-good SRC for mismatched input rates. Borrow Oboe's dlsym MMAP trick for the raw backend (§1.3).

---

## 3. Java `AudioTrack` / `AudioRecord` fast path

### 3.1 AudioTrack (FAST is achievable) [SRC/HIGH]
```kotlin
val am = getSystemService(AudioManager::class.java)
val nativeRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toInt() ?: 48000
val burst      = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toInt() ?: 256
val track = AudioTrack.Builder()
  .setAudioAttributes(AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_GAME)                  // or USAGE_MEDIA
      .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
      .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
      .build())
  .setAudioFormat(AudioFormat.Builder()
      .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)           // 4 ; PCM_16BIT = 2
      .setSampleRate(nativeRate)                             // MUST equal HAL rate for FAST
      .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
  .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)   // 1 (NONE 0, POWER_SAVING 2)
  .setTransferMode(AudioTrack.MODE_STREAM)
  // DO NOT call setBufferSizeInBytes: when unset in MODE_STREAM, Builder passes 1 frame
  // and native AudioTrack picks the minimum legal size (fast track: ~2 bursts).
  .build()
track.setPreferredDevice(speakerDeviceInfo)                  // optional, API 23
check(track.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) // API 26: actual result
track.bufferSizeInFrames = 2 * burst                         // API 24: returns the applied value
// monitor: track.underrunCount (API 24); write(buf, 0, n, AudioTrack.WRITE_NON_BLOCKING /*1*/)
```
- `AudioAttributes.FLAG_LOW_LATENCY` (0x100) is the pre-API-26 way and was deprecated in 26. The Builder adds it automatically for `PERFORMANCE_MODE_LOW_LATENCY` and strips `FLAG_DEEP_BUFFER`.

### 3.2 AudioRecord (no public FAST knob) [MED]
```kotlin
val rec = AudioRecord.Builder()
  .setAudioSource(MediaRecorder.AudioSource.VOICE_PERFORMANCE)  // 10; try UNPROCESSED 9, VOICE_RECOGNITION 6, MIC 1
  .setAudioFormat(AudioFormat.Builder()
      .setEncoding(AudioFormat.ENCODING_PCM_16BIT)               // FLOAT may lose FAST on some HALs
      .setSampleRate(nativeRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
  .setBufferSizeInBytes(AudioRecord.getMinBufferSize(nativeRate,
      AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))
  .build()
rec.setPreferredDevice(usbOrBuiltinMicInfo)                       // AudioDeviceInfo.TYPE_BUILTIN_MIC=15, TYPE_USB_DEVICE=11, TYPE_USB_HEADSET=22
rec.read(shortBuf, 0, burst, AudioRecord.READ_NON_BLOCKING)       // 1 ; READ_BLOCKING = 0
```
- `AudioRecord.Builder` has **no `setPerformanceMode`**. The JNI layer doesn't map a public "low latency" flag to `AUDIO_INPUT_FLAG_FAST`, and the native `AudioRecord` historically denies FAST to non-callback (read-based) clients ("AUDIO_INPUT_FLAG_FAST denied by client"). So assume **normal capture**: one HAL input period (often 10–20 ms) plus RecordThread buffering. Verify the track flags in `dumpsys media.audio_flinger`. [MED]
- Latency from Java capture is therefore at least AAudio-legacy-input latency. Keep it as a baseline.

### 3.3 Effects bypass [HIGH]
```kotlin
val sid = rec.audioSessionId
if (AcousticEchoCanceler.isAvailable())  AcousticEchoCanceler.create(sid)?.let { it.enabled = false; Log.i(T,"AEC ctl=${it.hasControl()}"); it.release() }
if (NoiseSuppressor.isAvailable())       NoiseSuppressor.create(sid)?.let { it.enabled = false; it.release() }
if (AutomaticGainControl.isAvailable())  AutomaticGainControl.create(sid)?.let { it.enabled = false; it.release() }
```
- `create()` on a session that already has the platform's auto-attached instance returns a handle to the same effect. You may lack control (`hasControl()==false`), and disabling it does not restore FAST (§1.4). The **real fix is the source choice**: avoid `VOICE_COMMUNICATION`.
- List what is attached with `adb shell dumpsys media.audio_flinger` ("Effect Chains") and inspect `/vendor/etc/audio_effects.xml` (`<preprocess>` / `<postprocess>` sections). Vendor post-processing on the *music* stream (EQ, "sound effects") may also block FAST output or add latency. [DEVICE]

### 3.4 Java threading
- `Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)` (-19 nice) on your I/O thread. The docs say apps "cannot normally" set it, but it usually succeeds; catch `SecurityException` and fall back to `THREAD_PRIORITY_AUDIO` (-16). It is **nice-based, not SCHED_FIFO**. Expect jitter, especially from GC.
- Full-duplex loop: blocking `read(burst)` → process → `write(WRITE_NON_BLOCKING)`, with the output pre-filled with N silent bursts. Output fill = latency. Watch `underrunCount`.

---

## 4. Direct USB Audio Class capture/playback (bypassing the Android audio HAL)

### 4.1 Feasibility and what it buys [HIGH]
- **Feasible unrooted.** The fd from `UsbManager.openDevice()` is opened by system_server and handed to the app. usbfs ioctls on it (control, bulk, interrupt, **iso URBs**, `SETINTERFACE`, `DISCONNECT`/`CONNECT` via `USBDEVFS_IOCTL`) work for normal apps. Evidence: UAPP (its own USB audio driver), USB Audio Recorder PRO, UVCCamera/libuvc (iso video), and libusb's official Android path (`libusb_set_option(NULL, LIBUSB_OPTION_NO_DEVICE_DISCOVERY)` + `libusb_wrap_sys_device(fd)`).
- **What Android's USB path costs.** In Android 13 the AOSP USB HAL (tinyalsa, about 5 ms ALSA periods) + RecordThread, usually **without FAST capture** (USB mixPorts normally carry no FAST flag), plus the client buffer: about **10–40 ms** of input latency. Vendor HALs can be worse. [DEVICE: `dumpsys media.audio_flinger` → the USB input thread's "HAL frame count"]
- **Direct usbfs:** URB duration (1 ms) + reap delay (under 1 ms if reaped in the RT callback) + ring target (1–2 ms) ≈ **2–4 ms**. The saving is real, but **only on the input side**.

### 4.2 Manifest and permission [SRC]
```xml
<uses-feature android:name="android.hardware.usb.host" android:required="true"/>
<uses-permission android:name="android.permission.RECORD_AUDIO"/>
<activity ...>
  <intent-filter><action android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED"/></intent-filter>
  <meta-data android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED" android:resource="@xml/usb_audio_filter"/>
</activity>
<!-- res/xml/usb_audio_filter.xml : <resources><usb-device class="1"/></resources> -->
```
- Call `UsbManager.requestPermission(device, PendingIntent)`. On Android 12+ use `FLAG_MUTABLE` with an explicit-package intent, so the system can add `EXTRA_PERMISSION_GRANTED`.
- If the device has audio capture and the app lacks RECORD_AUDIO, the system dialog shows "*has not been granted record permission but could capture audio through this USB device*" and hides "always open". **Hold RECORD_AUDIO first.**
- The intent-filter route gives "use by default" grants that survive replug.

### 4.3 Enumerate and parse descriptors [SRC]
- `UsbDevice.getInterface(i)` lists every *alternate setting* as its own `UsbInterface`. Key fields: `id` = bInterfaceNumber, `alternateSetting`, `interfaceClass` = 1 (`UsbConstants.USB_CLASS_AUDIO`), `interfaceSubclass` = 1 (AudioControl) / 2 (AudioStreaming) / 3 (MIDI), `interfaceProtocol` = **0x00 UAC1, 0x20 UAC2**, 0x30 UAC3.
- Class-specific descriptors are only visible through `connection.getRawDescriptors()`, which returns the device descriptor followed by the active configuration.

Walk the descriptors: `len = d[i]`, `type = d[i+1]`, `i += len`.
- `0x02` CONFIGURATION, `0x04` INTERFACE (`[2]` ifNum, `[3]` alt, `[4]` numEP, `[5]` class, `[6]` subclass, `[7]` protocol), `0x05` ENDPOINT, `0x0B` IAD.
- `0x24` CS_INTERFACE and `0x25` CS_ENDPOINT, interpreted in the context of the last INTERFACE seen.

**AudioControl (subclass 1) CS_INTERFACE subtypes:**
- `0x01` HEADER: UAC1 `bcdADC` 0x0100, with `baInterfaceNr[]` = the streaming interfaces. UAC2: 0x0200.
- `0x02` INPUT_TERMINAL. UAC1: `[3]` bTerminalID, `[4..5]` wTerminalType (0x0201 = microphone, 0x0101 = USB streaming). UAC2: plus `[7]` **bCSourceID**.
- `0x03` OUTPUT_TERMINAL. UAC1: `[3]` ID, `[4..5]` type, `[7]` bSourceID. UAC2: `[7]` bSourceID, `[8]` **bCSourceID**.
- `0x06` FEATURE_UNIT: `[3]` bUnitID, `[4]` bSourceID, then bmaControls (mute bit0, volume bit1).
- UAC2 only: `0x0A` CLOCK_SOURCE (`[3]` bClockID, `[4]` bmAttributes (bits1:0 → 0 external, 1 internal-fixed, 2 internal-variable, 3 internal-programmable; bit2 = synced to SOF), `[5]` bmControls (bits1:0 freq: 01 read-only, 11 read/write)), `0x0B` CLOCK_SELECTOR (`[3]` ID, `[4]` bNrInPins, `[5..]` baCSourceID), `0x0C` CLOCK_MULTIPLIER (`[3]` ID, `[4]` bCSourceID).

**AudioStreaming (subclass 2), the non-zero alt settings:**
- `0x24/0x01` AS_GENERAL.
  - UAC1: `[3]` bTerminalLink, `[4]` bDelay, `[5..6]` wFormatTag (1 = PCM).
  - UAC2: `[3]` bTerminalLink, `[4]` bmControls, `[5]` bFormatType, `[6..9]` bmFormats (bit0 = PCM), `[10]` **bNrChannels**, `[11..14]` bmChannelConfig.
- `0x24/0x02` FORMAT_TYPE I.
  - UAC1: `[3]`=1, `[4]` bNrChannels, `[5]` **bSubframeSize** (2/3/4), `[6]` bBitResolution, `[7]` bSamFreqType (0 = continuous: `[8..10]` min, `[11..13]` max; N = N × 3-byte LE rates).
  - UAC2: `[3]`=1, `[4]` **bSubslotSize**, `[5]` bBitResolution. Rates come from the clock source (RANGE request).
- ENDPOINT `0x05`:
  - `[2]` bEndpointAddress (bit7 = IN).
  - `[3]` bmAttributes: bits1:0 = 01 iso; bits3:2 sync = 00 none, 01 **async**, 10 **adaptive**, 11 **sync**; bits5:4 usage = 00 data, 01 feedback, 10 implicit-feedback data.
  - `[4..5]` wMaxPacketSize: bits10:0 = bytes, bits12:11 = extra transactions per microframe (high-bandwidth HS).
  - `[6]` bInterval. UAC1 endpoints are 9 bytes (`[7]` bRefresh, `[8]` bSynchAddress); UAC2 endpoints are 7.
- `0x25/0x01` CS EP_GENERAL. UAC1 `[3]` bmAttributes: bit0 = sampling-frequency control supported, bit1 = pitch, bit7 = MaxPacketsOnly.

Pick the alt setting with: an IN endpoint, PCM, the wanted channel count and subframe size, and a rate you can set. Bandwidth per alt ≈ wMaxPacketSize. Lowest-bandwidth alts are better behind hubs.

**Service interval:**
- Full-speed: `2^(bInterval−1)` × 1 ms frames. bInterval is almost always 1.
- High-speed: `2^(bInterval−1)` × 125 µs microframes. bInterval=1 means 8 packets/ms (6 frames each at 48 k); bInterval=4 means 1 packet/ms.

### 4.4 Open, claim, set alt, set rate [SRC]
```kotlin
val conn = usbManager.openDevice(dev)
val ac = /* AudioControl iface alt 0 */; val asIf = /* AS iface, alt 0 */; val asAlt = /* chosen alt N */
check(conn.claimInterface(ac, true))    // force=true -> USBDEVFS_DISCONNECT kernel driver, then CLAIM
check(conn.claimInterface(asIf, true))
// UAC2: set clock BEFORE enabling streaming
conn.setInterface(asIf /* alt 0 */)     // USBDEVFS_SETINTERFACE (quiesce)
setRate(conn, ...)                       // see below
check(conn.setInterface(asAlt))          // alt N: bandwidth reserved, endpoint becomes active
// UAC1: (re)issue endpoint SET_CUR after set_interface (Linux snd-usb-audio does it after)
```
Why claim the AudioControl interface too:
- usbfs's `check_ctrlrecip()` claims (or requires) the interface that a class request with interface recipient is addressed to. UAC2 clock and feature-unit requests target the AC interface, and `snd-usb-audio` holds it.
- Detaching any interface triggers `usb_audio_disconnect()`, which **`snd_card_disconnect`s the whole card**. Android's UsbAlsaManager / AudioService then sees the USB audio device vanish. The good part: Android stops routing to it. The bad part: a combo device's headphone-out also disappears from Android, so you must drive it yourself (§4.8).
- Releasing interfaces does **not** necessarily re-bind `snd-usb-audio`. Re-attach via JNI `USBDEVFS_IOCTL{ifno, USBDEVFS_CONNECT}`, or ask the user to replug.

**Sample-rate control requests** (`controlTransfer(type, req, value, index, buf, len, timeoutMs)`):

| | bmRequestType | bRequest | wValue | wIndex | data |
|---|---|---|---|---|---|
| UAC1 SET rate (endpoint) | `0x22` | `0x01` SET_CUR | `0x0100` (SAMPLING_FREQ_CONTROL<<8) | endpoint addr (e.g. `0x81`) | 3 bytes LE Hz |
| UAC1 GET rate | `0xA2` | `0x81` GET_CUR | `0x0100` | ep addr | 3 bytes |
| UAC2 SET clock | `0x21` | `0x01` CUR | `0x0100` (CS_SAM_FREQ_CONTROL<<8 \| ch0) | `(clockID<<8) \| acIfNum` | 4 bytes LE Hz |
| UAC2 GET clock | `0xA1` | `0x01` CUR | `0x0100` | same | 4 bytes |
| UAC2 GET RANGE | `0xA1` | `0x02` RANGE | `0x0100` | same | `wNumSubRanges`(2) + N×{dMIN,dMAX,dRES}(12) |
| UAC2 clock valid | `0xA1` | `0x01` | `0x0200` (CS_CLOCK_VALID_CONTROL) | same | 1 byte |
| UAC2 clock selector | `0x21`/`0xA1` | `0x01` | `0x0100` (CX_CLOCK_SELECTOR_CONTROL) | `(selID<<8)\|acIf` | 1 byte (1-based pin) |
| Mute (UAC1/2 FU) | `0x21` | `0x01` | `(0x01<<8) \| ch` | `(fuID<<8)\|acIf` | 1 byte |
| Volume (FU) | `0x21`; GET_MIN/MAX/RES UAC1 `0xA1` with `0x82/0x83/0x84`; UAC2 `RANGE 0x02` | | `(0x02<<8) \| ch` | `(fuID<<8)\|acIf` | int16 in 1/256 dB |

Gotchas:
- UAC2 clock resolution: follow the streaming terminal's `bCSourceID` through selectors and multipliers to a CLOCK_SOURCE. For IN streaming that is the Output Terminal (type 0x0101) linked by `bTerminalLink`.
- If a UAC1 device has only one rate (`bSamFreqType==1`), or EP_GENERAL bit0 is 0, **skip SET_CUR**. Some devices STALL on it.
- Since the kernel driver is gone, **the mic's mute and gain stay as ALSA or Android last left them**. Read them and set them explicitly (unmute, 0 dB).

### 4.5 usbfs ABI on Android arm64 (`<linux/usbdevice_fs.h>` from the NDK sysroot) [SRC]
```c
struct usbdevfs_iso_packet_desc { unsigned int length, actual_length, status; };   // 12 bytes
struct usbdevfs_urb {                    // arm64 offsets:
  unsigned char type;                    //  0  USBDEVFS_URB_TYPE_ISO = 0 (INTERRUPT 1, CONTROL 2, BULK 3)
  unsigned char endpoint;                //  1  e.g. 0x81
  int status;                            //  4
  unsigned int flags;                    //  8  USBDEVFS_URB_ISO_ASAP = 0x02 (SHORT_NOT_OK 0x01)
  void *buffer;                          // 16  (4 bytes padding before it)
  int buffer_length;                     // 24
  int actual_length;                     // 28
  int start_frame;                       // 32
  union { int number_of_packets; unsigned int stream_id; };  // 36  (1..128 for iso)
  int error_count;                       // 40
  unsigned int signr;                    // 44  0 = no signal
  void *usercontext;                     // 48
  struct usbdevfs_iso_packet_desc iso_frame_desc[0];  // 56
};                                       // sizeof == 56 on arm64 (44 on armv7)
// ioctls: USBDEVFS_SUBMITURB _IOR('U',10,struct usbdevfs_urb)   USBDEVFS_DISCARDURB _IO('U',11)
//         USBDEVFS_REAPURB _IOW('U',12,void*)  USBDEVFS_REAPURBNDELAY _IOW('U',13,void*)
//         USBDEVFS_SETINTERFACE _IOR('U',4,...) USBDEVFS_CLAIMINTERFACE _IOR('U',15,unsigned)
//         USBDEVFS_IOCTL _IOWR('U',18,...) (+ USBDEVFS_DISCONNECT/_CONNECT), USBDEVFS_GET_CAPABILITIES _IOR('U',26,__u32)
static_assert(sizeof(struct usbdevfs_urb) == 56, "arm64 layout");
static_assert(offsetof(struct usbdevfs_urb, buffer) == 16, "arm64 layout");
```
- Always build **arm64-v8a**. A 32-bit app on a 64-bit kernel goes through usbfs compat ioctls. Those work, but never hard-code offsets; use the header.
- `number_of_packets` must be 1..128. Total usbfs memory is capped by `usbfs_memory_mb` (default 16 MB), which is irrelevant at these sizes.
- **IN data layout:** packet *i*'s data starts at `Σ_{j<i} iso_frame_desc[j].length` (the *requested* lengths), **not** the sum of `actual_length`. There are gaps when a short packet arrives.
- Per-packet `status`: 0 ok; `-EXDEV` (-18) = not transferred (late or missed frame); `-EOVERFLOW` (-75) = babble (length too small); `-EPROTO` / `-EILSEQ` = bus error.
- URB `status`: `-ENOENT` = discarded; `-ENODEV` / `-ESHUTDOWN` = unplugged. Stop and close.
- `poll()` on the fd: **`POLLOUT`** means a completed URB is ready to reap. `POLLHUP` / `POLLERR` means disconnect.

### 4.6 Iso IN streaming pattern [SRC/HIGH]
```cpp
struct IsoIn {
  int fd; uint8_t ep; int pktLen /*wMaxPacketSize & 0x7FF (*(1+mult))*/; int pktsPerUrb; int nUrbs;
  std::vector<usbdevfs_urb*> urbs;
  void alloc() {
    for (int u = 0; u < nUrbs; ++u) {
      size_t sz = sizeof(usbdevfs_urb) + pktsPerUrb * sizeof(usbdevfs_iso_packet_desc);
      auto* x = (usbdevfs_urb*)calloc(1, sz);
      x->type = USBDEVFS_URB_TYPE_ISO; x->endpoint = ep; x->flags = USBDEVFS_URB_ISO_ASAP;
      x->buffer_length = pktsPerUrb * pktLen; x->buffer = aligned_alloc(64, round_up(x->buffer_length, 64));
      x->number_of_packets = pktsPerUrb; x->usercontext = (void*)(intptr_t)u;
      for (int p = 0; p < pktsPerUrb; ++p) x->iso_frame_desc[p].length = pktLen;
      urbs.push_back(x);
    }
  }
  int submit(usbdevfs_urb* x) {
    x->status = 0; x->actual_length = 0; x->error_count = 0; x->start_frame = 0;
    for (int p = 0; p < x->number_of_packets; ++p) { x->iso_frame_desc[p].actual_length = 0; x->iso_frame_desc[p].status = 0; }
    return ioctl(fd, USBDEVFS_SUBMITURB, x);
  }
  void start() { for (auto* x : urbs) submit(x); }        // all in flight
  // Non-blocking drain: returns frames pushed; call from RT output callback or a reaper thread
  template<class Sink> int reapAll(Sink&& sink, bool block = false) {
    int frames = 0; usbdevfs_urb* done = nullptr;
    while (ioctl(fd, block ? USBDEVFS_REAPURB : USBDEVFS_REAPURBNDELAY, &done) == 0) {
      if (done->status == -ENODEV || done->status == -ESHUTDOWN) return -1;
      uint8_t* base = (uint8_t*)done->buffer; size_t off = 0;
      for (int p = 0; p < done->number_of_packets; ++p) {
        auto& d = done->iso_frame_desc[p];
        if (d.status == 0 && d.actual_length) frames += sink(base + off, d.actual_length); // convert+push
        off += d.length;                                   // requested length, NOT actual
      }
      submit(done); block = false;                         // immediately recycle
    }
    return frames;                                         // errno==EAGAIN => nothing more ready
  }
  void stop() { for (auto* x : urbs) ioctl(fd, USBDEVFS_DISCARDURB, x);
                usbdevfs_urb* d; while (ioctl(fd, USBDEVFS_REAPURB, &d) == 0) {} }  // reap discarded
};
```

**Sizing and the latency rule:** latency comes from **packets per URB**, not from the number of URBs. An IN URB completes, and its data becomes reapable, only after its last packet. Queued URBs are just *future* slots and add no latency; they add robustness against reap jitter.
- Full-speed (1 ms packets): `pktsPerUrb = 1` (or 2), `nUrbs = 8–16`. That gives 8–16 ms of scheduling headroom while each sample waits at most about 1 ms in the kernel.
- High-speed, bInterval=1: `pktsPerUrb = 8` (1 ms), `nUrbs = 8`. For 0.5 ms granularity use 4 per URB.
- If URBs run out (the reaper stalled longer than nUrbs × duration), `ISO_ASAP` resumes at the next free frame, and you get a *gap*. Detect it with `start_frame` jumps or frame counting against `CLOCK_MONOTONIC`, and insert silence so the drift loop stays sane.

**Sample conversion** (subframe size from the descriptors):
- 2 bytes = S16_LE: `s / 32768.f`.
- 3 bytes = **S24_3LE**: `int32_t v = (b[0] | b[1]<<8 | b[2]<<16) << 8; f = v / 2147483648.f;`
- 4 bytes = S32_LE (24-bit-in-32 is MSB-aligned): `int32 / 2147483648.f`.
- Interleaved channels. Pick one channel for a mono mic, or average L/R.
- Frames per packet = `actual_length / (nCh * subframe)`, which varies (47/48/49) on async devices.

### 4.7 Sync types and feedback [SRC]
- **IN (capture):** the device decides packet sizes. Async: free-running device clock. Adaptive or synchronous: locked to the host SOF, which is derived from the SoC's USB clock, **not the audio PLL**, so it still drifts against the speaker DAC. The host only receives; **no feedback is needed for IN**. Always run the drift loop (§1.9).
- **OUT (playback):** the host decides frames per packet.
  - Adaptive or sync: send nominal frames per interval, using a fractional accumulator for 44.1 k (`44,44,…,45`).
  - **Async with explicit feedback**: read the feedback IN endpoint (usage=01, or UAC1 `bSynchAddress`). The value is frames per (micro)frame in **10.14** (full-speed, 3 bytes) or **16.16** (high-speed, 4 bytes). Size each OUT packet from an accumulator of that value.
  - **Implicit feedback** (usage=10 on the IN data endpoint, e.g. many Roland, Behringer and Pioneer devices): mirror each IN packet's frame count into the next OUT packet.
- **OUT latency does depend on queued URBs:** every in-flight OUT URB is audio waiting to play. Use 2–3 URBs × 1 ms, and top the queue up from the RT callback.

### 4.8 Pairings
| Mic → | Speaker | Clock domains | Expected app-added latency | Notes |
|---|---|---|---|---|
| Direct UAC IN | AAudio/OpenSL → head-unit speakers | 2 (needs drift resampler) | in ≈ 2–4 ms + Android output path | Best "USB mic + car speakers" option; output chain unchanged |
| Direct UAC IN | Direct UAC OUT, **same device/interface** (USB audio interface or combo dongle) | 1 (device clock; lock OUT to IN counts) | about 3–6 ms total | Feed the interface output into head-unit **AUX-in** or an external amp. Bypasses Android's speaker path. [DEVICE: AUX-in path latency] |
| Android USB (AAudio input) | AAudio output | 2 | 10–40 ms in + out path | Baseline for A/B |
| Built-in mic (AAudio) | AAudio output | Usually 1 (same codec/DSP clock) [DEVICE] | out + in fast paths | Option A full duplex |

### 4.9 Running the reaper on the AAudio RT thread
Apps can't get SCHED_FIFO themselves, but the AAudio output callback thread has it. So call `reapAll(sink, /*block=*/false)` **inside the output callback**, then resample from the ring.
- Size `nUrbs × urbDuration ≥ 3 × output burst period`. For example, a 5 ms burst needs ≥ 16 × 1 ms URBs.
- `REAPURBNDELAY` and `SUBMITURB` are non-blocking ioctls costing a few µs each. That breaks the "no syscalls in callbacks" rule, but measurably beats a nice -19 thread.
- Fallback: a dedicated reaper thread at `THREAD_PRIORITY_URGENT_AUDIO`, blocking in `poll(POLLOUT)` or `USBDEVFS_REAPURB`. Use this if the callback's CPU budget gets tight.

### 4.10 Real-world pitfalls on Android 13 [HIGH/MED]
- **SELinux:** fine for the UsbManager-provided fd. Opening `/dev/bus/usb/...` yourself is denied.
- **Hubs:** HU ports often sit behind an internal USB 2.0 hub (shared with CarPlay/AA dongles, the 4G modem and so on). A full-speed mic behind a high-speed hub uses the hub's Transaction Translator. That works, but a *single-TT* hub can run out of periodic bandwidth with several FS iso devices. Prefer the lowest-bandwidth alt, and avoid other USB audio on the same hub. [DEVICE: `dumpsys usb`, `UsbDevice.getDeviceName()` bus/address]
- **Controller:** DWC3/xHCI iso is robust. MUSB-type controllers in older Unisoc parts have weaker iso support. Watch for `-EXDEV` rates. [DEVICE]
- **Autosuspend:** an open usbfs handle keeps the device resumed. Don't close and reopen per session.
- **Re-enumeration:** some cheap mics re-enumerate after a SET_CUR rate change or alt switch. Handle `USB_DEVICE_DETACHED` / `-ENODEV` gracefully.
- **24-bit:** `S24_3LE` (3-byte) is common on UAC1 24-bit devices. `bBitResolution` 24 with subslot 4 is S32 MSB-aligned.
- **UAC1 `MaxPacketsOnly`** (EP_GENERAL bit7): request full `wMaxPacketSize` per packet. Always request `wMaxPacketSize` for IN anyway.
- **Android may grab the device first.** Until you claim it, Android's USB HAL may hold the ALSA capture open if something is recording. Claim before other apps record.
- **Background:** keep the app in the foreground. On Android 13 a foreground service needs `foregroundServiceType="microphone"`.
- **Mixed devices** (USB-C headsets): claiming the IN interface kills Android's playback to that device too (whole card disconnect).

---

## 5. Other bypasses and OS/thread tuning

### 5.1 Direct ALSA / TinyALSA (not feasible unrooted)
- `/dev/snd/pcmC*D*{p,c}` are `crw-rw---- system audio`, with SELinux type `audio_device`. `untrusted_app` has no access (neverallow-protected in AOSP).
- `adb shell` (the `shell` domain) is also denied on `user` builds, even though uid shell is in group `audio`.
- Even with access, the HAL keeps the primary PCMs open, so you'd get `EBUSY`. Only spare PCM devices (or a USB card, which direct usbfs already covers better) could be opened.
- Possible only on `userdebug`/root builds: `adb shell getprop ro.build.type`. FYT builds labelled `*_nosec` are sometimes userdebug-like. [DEVICE: if `ro.build.type=userdebug` or `adb root` works, `tinycap`/`tinyplay` + `tinymix` become a powerful diagnostic for measuring HAL-side buffering, though not an app path]

### 5.2 AudioManager
- **`setMode(AudioManager.MODE_NORMAL)`.** Verify `am.mode == MODE_NORMAL` at start; don't change it otherwise. `MODE_IN_COMMUNICATION` / `MODE_IN_CALL` move the APM to phone strategies: earpiece or voice routing, a mono VoIP path, AEC on capture. On FYT units the `com.syu.ms` MCU may switch to the BT-call channel and mute media.
- Don't call `setSpeakerphoneOn`, `startBluetoothSco`, or `setCommunicationDevice` (31+).
- `AudioAttributes.Builder.setAllowedCapturePolicy(ALLOW_CAPTURE_BY_NONE)` (29+) for output: avoids playback-capture duplication.
- Don't request focus (§1.5).
- `AudioManager.setParameters("key=value")` reaches the vendor HAL (`adev_set_parameters`). The keys are **vendor-specific and undocumented**. Discover candidates in the DSP/`com.syu.ms` research and in `strings` of `/vendor/lib64/hw/audio.primary.*.so`. Treat them as experiments, `getParameters` first. [DEVICE]
- Enumerate devices with `getDevices(GET_DEVICES_INPUTS/OUTPUTS)`. On car builds the speaker may be `TYPE_BUILTIN_SPEAKER` (2), `TYPE_BUS` (21), `TYPE_LINE_ANALOG` (5) or `TYPE_AUX_LINE` (19). Pass `id` to AAudio `setDeviceId`.

### 5.3 ADPF (`<android/performance_hint.h>`, NDK API 33, link `-landroid`) [SRC]
```cpp
APerformanceHintManager* m = APerformanceHint_getManager();             // may be null if HAL absent
int32_t tid = /* gettid() captured in first audio callback, then create off-thread */;
APerformanceHintSession* s = APerformanceHint_createSession(m, &tid, 1, burstNs /*target*/);
// each callback: measure CPU work time with clock_gettime(CLOCK_MONOTONIC) around DSP
APerformanceHint_reportActualWorkDuration(s, workNs);
// APerformanceHint_updateTargetWorkDuration(s, newBurstNs) when buffer size changes
```
- Java equivalent: `PerformanceHintManager` (API 31). Oboe: `stream->setPerformanceHintEnabled(true)` (Oboe 1.8+).
- On Unisoc the PowerHAL may not implement hints. Then `getPreferredUpdateRateNanos` returns -1 or `createSession` returns null; carry on without it.

### 5.4 Scheduling
- Apps **cannot** `sched_setscheduler(SCHED_FIFO)` (EPERM: no CAP_SYS_NICE, RLIMIT_RTPRIO=0).
- The only RT threads available are the AAudio/OpenSL callback threads of **FAST/MMAP** streams. AudioFlinger and AAudioService promote them via the scheduling policy service (FIFO priority 2–3). Do all real-time work there.
- `setpriority` / `Process.setThreadPriority(-19)` for helper threads.
- Avoid locks, allocation, logging and JNI in callbacks.

### 5.5 Keep the system awake and fast
- `window.addFlags(FLAG_KEEP_SCREEN_ON)`.
- `PowerManager.PARTIAL_WAKE_LOCK` while running.
- `window.setSustainedPerformanceMode(true)` if `PowerManager.isSustainedPerformanceModeSupported()`.
- Stay the foreground activity (cpuset `top-app`).
- Disable battery optimisation for the app (head units are usually exempt anyway).

### 5.6 Car-specific knobs [DEVICE]
- The AK7739 sound field / time alignment / EQ / loudness / "sound effects" settings in DuduOS, and Android global effects (Dolby/DTS-like post-processing) can add buffering. Measure round trip with each toggled.
- Navigation mixing, the "media source" logic, and MCU volume ducking can mute or duck streams. Test `GAME` vs `MEDIA`.

---

## 6. API comparison and realistic latency

### 6.1 Feature matrix
| Path | MMAP | FAST out | FAST in | Device select | RT callback thread | Preset control | Notes |
|---|---|---|---|---|---|---|---|
| AAudio (raw) | yes if HAL has it | yes | yes (+RAW without session ID) | `setDeviceId` | yes (FIFO when FAST/MMAP) | all 6 incl. VOICE_PERFORMANCE | Primary |
| Oboe (AAudio backend) | yes | yes | yes | yes | yes | yes | Adds quirks, SRC, FullDuplexStream, ADPF |
| OpenSL ES | **never** | yes | yes | no (policy routing) | yes when FAST | 5 (no VOICE_PERFORMANCE) | A/B for vendor-route differences |
| Java AudioTrack/AudioRecord | never | yes | **no public knob** | `setPreferredDevice` | no (nice only) | all sources | Baseline |
| Direct usbfs UAC | n/a | n/a (own OUT) | n/a | the USB device | reap in AAudio callback | n/a | Fixes input side only; drift handling required |
| Direct ALSA | — | — | — | — | — | — | Root/userdebug only |

### 6.2 Latency expectations (acoustic round trip, mic ~0.5–1 m from speaker = +1.5–3 ms air)
| Configuration | Best | Typical | Worst |
|---|---|---|---|
| Pro-audio phone, MMAP EXCLUSIVE both ways | 8 ms | 12–20 ms | 25 ms |
| Non-pro, legacy FastMixer + FastCapture | 18 ms | 25–45 ms | 60 ms |
| FastMixer out, normal capture | 30 ms | 40–70 ms | 100 ms |
| No fast paths (normal mixer/record) | 60 ms | 80–150 ms | 250 ms+ |
| Chinese head units (FYT/TS-class), any API | ~80 ms | 120–250 ms | 300+ ms (DSP/MCU chain) |
| OpenSL ES vs AAudio-legacy | ±1 burst of each other unless vendor routes differ | | |
| Java vs native | +5–20 ms (cushion for non-RT threads) | | |
| Direct UAC IN replacing Android USB input | saves 8–35 ms of input latency | | |
| Direct UAC IN + OUT, same interface (electrical loop) | 3 ms | 4–8 ms | 12 ms |

The head-unit row is an estimate from community reports, not a measurement. The DUDU7's 250 ms fits "large HAL buffers and/or DSP processing". Decompose it (§7) before investing.

---

## 7. Decision procedure: find out where the latency is

1. **adb inventory** (read-only):
   - `adb shell dumpsys media.audio_flinger`: per output thread "HAL frame count", "Sample rate", "Fast mixer"/"FastMixer" presence, latency; per input thread "Fast capture"; track flags (F = fast) while your app runs; effect chains.
   - `dumpsys media.audio_policy`: mixPorts, flags, routes.
   - `dumpsys media.aaudio`.
   - `getprop | grep -iE 'aaudio|audio'`.
   - `cat /vendor/etc/audio_policy_configuration.xml` (and the files it includes), and `/vendor/etc/audio_effects.xml`.
   - `logcat -s AudioFlinger AudioTrack AudioRecord AAudio` for "FAST denied" reasons (`hasFastMixer=0`, `sampleRate mismatch`, ...).
2. **HAL-visible latency:** run AAudio output and input and log the §1.10 timestamp estimates. Also log `framesPerBurst`, the performance mode actually granted, and MMAP.
3. **Acoustic round trip** with the same streams (impulse or chirp cross-correlation). **Invisible latency = RT − (outHAL + inHAL + air)**. If that exceeds about 50 ms, the AK7739/MCU chain dominates, and only an external mixer or AUX path helps the speaker side.
4. **Input-only isolation:** loop the direct-UAC IN → direct-UAC OUT path through a USB interface with a cable to measure the app's own floor. Then use a USB mic on the car speakers. The difference against the built-in-mic RT isolates the built-in mic's input chain.
5. **A/B matrix** to automate in the tester:
   - backend {AAudio, OpenSL, Java, Oboe}
   - MMAP {auto, never}
   - sharing {EXCLUSIVE, SHARED}
   - preset {VOICE_PERFORMANCE, UNPROCESSED, VOICE_RECOGNITION, GENERIC, CAMCORDER}
   - usage {GAME, MEDIA}
   - format {I16, FLOAT}
   - channels {1, 2}
   - rate {unspecified, 48000, 44100}
   - output buffer {1, 2, 3, 4 bursts}
   - input {built-in, Android-USB, direct-UAC}
   - DSP effects {on, off}

   Log every *actual* parameter after open next to the measured RT and the xrun count.

---

### Sources consulted (spot checks)
- Oboe `AAudioExtensions.h` / `AAudioLoader.cpp` (dlsym of `AAudio_setMMapPolicy`, `AAudio_getMMapPolicy`, `AAudioStream_isMMapUsed`; policy values 1/2/3; MMAP policy public after API 36): https://android.googlesource.com/platform/external/oboe/+/d532179b12a116a9f705db5f903fb381e49d75ee/src/aaudio/AAudioExtensions.h , https://google.github.io/oboe/classoboe_1_1_oboe_extensions.html
- AOSP AAudio and MMAP: https://source.android.com/docs/core/audio/aaudio
- AOSP "Design for reduced latency" (FAST flag is a hint; client- and server-side denial): https://source.android.com/docs/core/audio/latency/design
- AOSP `AudioRecord.cpp` (client-side FAST denial; AAudio `AudioStreamRecord` FAST|RAW mapping): https://android.googlesource.com/platform/frameworks/av/+/cc6ed2d539/media/libaudioclient/AudioRecord.cpp
- Pixel fast-input mixPort commit (FAST|RAW input, PCM_FLOAT note): https://android.googlesource.com/device/google/raviole/+/9c06c83%5E%21/
- NDK audio latency guide: https://developer.android.com/ndk/guides/audio/audio-latency
- USB host overview / permission: https://developer.android.com/develop/connectivity/usb/host ; USB audio permission warning (record-permission dialog): https://android.googlesource.com/platform/frameworks/base/+/main/packages/SystemUI/docs/usb_audio.md
- Everything else (AudioFlinger fast-track conditions, usbfs ABI, UAC1/UAC2 descriptor and request layouts, libwilhelm flag mapping, snd-usb-audio disconnect behaviour) comes from knowledge of the AOSP, Linux and USB-IF specs, tagged [HIGH]/[MED] as above. Check against the exact Android 13 / kernel sources during implementation where noted.
