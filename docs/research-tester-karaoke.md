# DUDU7 Karaoke + Acoustic Latency Tester — Algorithms, Math & UX Specification

Target: DUDU7 head unit (Unisoc UIS7870, Android 13 / API 33, AK7739 DSP managed by `com.syu.ms`), wide landscape touchscreen.
Starting point: ~250 ms speaker→mic round trip, measured with OboeTester and EchoMic.
Scope: (1) acoustic round-trip measurement in a car cabin, (2) automated sweep plus export, (3) zero-latency vocal DSP with feedback safety, (4) car UI.

Code convention in this document:
- ` ```cpp ` blocks are **self-contained, portable C++17**. They were concatenated, compiled (`clang++ -std=c++17 -O2 -Wall`) and run against a synthetic car-cabin test signal on the dev Mac. See §1.12 for the test and its output.
- ` ```c++ ` blocks are **Android-only illustrative snippets** (AAudio/JNI). They were not compiled here.

---

## 0. Executive summary (the decisions that matter)

1. **Signal:** use a **log-swept sine (ESS) of 250 ms, 300→7000 Hz, analysed in a 400–6000 Hz band**. Process it with **regularised frequency-domain deconvolution plus an analytic-signal envelope**, using one FFT pipeline of 3 FFTs at N = 131072. That costs about 15–40 ms of CPU on a UIS7870 A75 core, versus about 0.5–3 s for brute-force time-domain correlation. OboeTester's Manchester-bit pulse is, in its own source comment, *"works well for wired loopback but not very well for through the air loopback"*. Its white-noise variant smears the peak with an envelope follower (decay 0.99 means a time constant of about 2 ms), which is fine for a 250 ms number but too blunt to separate direct sound from early reflections at 0.3–3 ms.
2. **First arrival, not max peak.** In a car, the loudest arrival is often a reflection or a farther, louder speaker. AK7739 **Time Alignment deliberately delays the nearer speakers** (the live dump shows per-channel TA values). The algorithm: global envelope max, then search **back at most 20 ms** for the earliest local maximum within −12 dB of the max and ≥ 6 dB above the noise p99. The back-window **must stay shorter than the ESS harmonic pre-echo offset** (−55 ms for H2 with these parameters). Otherwise loudspeaker distortion gets picked as a "too-early" arrival.
3. **Unbiased t = 0 with separate TX/RX streams:** never use "when I called start()". Record the **exact TX frame index** where chirp sample 0 was written. Map each stream's frame counter to `CLOCK_MONOTONIC` with a **lower-envelope (min-filter) anchor over all callbacks** (callbacks can be late, never early). Independently, map it with **`AAudioStream_getTimestamp(CLOCK_MONOTONIC)`** pairs polled from a non-RT thread. This gives two latencies:
   - `RT_app` = callback-domain round trip (what a karaoke loop experiences, minus the ring wait)
   - `RT_hw` = `t_capture(echo) − t_present(chirp)`. This is the round trip *as the HAL timestamps describe it*.
   - The exact identity `RT_app = L_out_rep + RT_hw + L_in_rep` holds. **`U = RT_hw − air` is the smoking gun:** latency that exists *after* the point where the HAL claims the frame was presented, or *before* the point where it claims it was captured. That means codec/DSP/MCU/BT-module paths that software cannot fix.
4. **Decision rule:**
   - `U ≥ ~40 ms`: software cannot reach usable karaoke latency on that path. Go hardware: AK7739 analog/AUX mix, or an external mixer.
   - `U < 15 ms` while `L_out_rep + L_in_rep` is large: fight in software (fast tracks, MMAP, presets, buffer size).
5. **Triangulation (cheap, decisive):** with a USB mic (and optionally a USB audio interface), measure the combinations {car speakers, USB out} × {built-in mic, USB mic}. Differences cancel the unknown common terms. The result is *exactly* `L_in(built-in) − L_in(USB)` and `L_out(car) − L_out(USB)`. That shows **which side** (input or output) holds the 250 ms.
   - Strong hypothesis to test: the built-in mic on FYT-style units is often wired to the BT module (HFP path), so capture may go through a slow path.
6. **Perception:** 250 ms is almost exactly the **worst case for delayed auditory feedback** (peak speech disruption at about 150–250 ms). Monitoring at 250 ms is worse than not monitoring at all. Usable karaoke needs **< 30 ms loop (ideally < 15–20 ms)**. 30–60 ms is "echo-effect mode" (mask it with reverb, keep the monitor quieter than the dry voice in the cabin). Above 80 ms, the app should **refuse live monitoring by default** and suggest "record and play back" or a hardware path.
7. **Sweep:** about 22 configurations. Adaptive one-factor-at-a-time from a baseline, with 3 chirps per *single* stream open. Trials 2–3 are spaced adaptively (about 0.75 s once latency is known), giving about 3.4 s per config and **≈ 75 s per full sweep**. There is also a re-open stability probe, and manual "DSP off" steps run through `com.syu.ms.sound`.
8. **Include `AAUDIO_INPUT_PRESET_VOICE_PERFORMANCE` (API 29+)**, Android's input preset explicitly meant for *"live performance (e.g. karaoke)"*. Treat **VOICE_COMMUNICATION as a negative control**:
   - its AEC cancels the very chirp being measured;
   - on head units it can flip the DSP into "phone" mode and duck or mute media.

---

## 1. Acoustic round-trip latency measurement in a car cabin

### 1.1 What OboeTester actually does (from `apps/OboeTester/app/src/main/cpp/analyzer/LatencyAnalyzer.h`, Oboe `main`)

State machine (`PulseLatencyAnalyzer`): `STATE_MEASURE_BACKGROUND` (0.5 s of silence; accumulates the background RMS of input channel 0), then `STATE_IN_PULSE`, `STATE_GOT_DATA`, `STATE_DONE`.

- **Domain:** OboeTester runs full duplex. `processOutputFrame()` and `processInputFrame()` are called with matched frames in the *same* callback. Sample index i of the recording therefore pairs with output sample i (the "loop domain"). The recording starts at the first pulse frame, so **latency = lag index**. No timestamps are involved.
- **Pulse length:** `kPulseLengthMillis = 500`, amplitude 0.5. Recording length = pulse + `kMaxLatencyMillis = 1000` ms.
- **Two signals:**
  1. `EncodedRandomLatencyAnalyzer`: random bytes (`rand()`), **Manchester-encoded**, `kFramesPerEncodedBit = 8`. That gives a fundamental at fs/8 (6 kHz at 48 kHz). Each bit edge is rounded with a half-cosine ramp of samplesPerPulse/4 (`RoundedManchesterEncoder`). Min confidence 0.2. The source comment says it works well wired and *"not very well for through the air"*.
  2. `WhiteNoiseLatencyAnalyzer`: white noise gated on and off by the pattern `1,0,0, 1,1,0,0,0, 1,1,1,0,0,0,0, 1,1,1,1,0,0,0,0,0` (24 sections across 500 ms). Before correlation, **both** pulse and recording go through a peak envelope follower (`detectPeaks(decay=0.99)`: `level = max(|x|, level·0.99)`). Correlation therefore happens on the *envelopes*. This is immune to phase and distortion but blurs the peak to about 2 ms time constants. Min confidence 0.5.
- **Normalisation:** the recording is first peak-normalised (`normalize(1.0)`) so that amplitude mismatch doesn't dominate the next formula.
- **Correlation metric** (per lag, time domain):
  `corr(lag) = 2·Σ a[i]·b[i] / Σ (a[i]² + b[i]²)`, with i over the pulse length.
  It equals 1 only if a ≡ b, *including gain*. That is why peak normalisation comes first.
- **Search:** with `USE_FAST_LATENCY_CALCULATION = 1`, a coarse pass with **stride 16** (it subsamples both lags *and* taps), then a fine pass with stride 1 over a ±64-frame window around the coarse peak. Peak = `argmax |corr|`. Latency = `peakIndex` frames.
- **Confidence:**
  `confidence = max(0, |corr_peak| − backgroundRMS/signalRMS)`, where `signalRMS` = RMS of the un-normalised recording over the pulse length at the found lag. If signal ≤ background, the noise ratio is clamped to 1, giving confidence 0.

**Why we don't copy it verbatim for the car:**
- The stride-16 coarse pass on raw broadband data (a chirp) is aliased (effective 3 kHz sampling). It only works because their white-noise variant correlates low-pass envelopes.
- The envelope-follower variant has a 1/(1−0.99) ≈ 100-sample (≈ 2 ms) decay, which smears direct sound together with early reflections.
- `argmax` gives the **max** arrival, not the **first** arrival.
- Confidence has no notion of "ambiguity" (a competing peak elsewhere).

Keep from OboeTester: the loop-domain trick for full duplex, measuring background before the pulse, peak-normalisation, and a 1000 ms search range.

**Practical tip:** install OboeTester on the DUDU7 too and run "Round Trip Latency" on the same config as a cross-reference. Our full-duplex AAudio mode should agree within about 1–2 ms (and our first-arrival result may be 0.5–3 ms *earlier* than OboeTester's max-peak).

### 1.2 Measurement signals compared

| Signal | Crest factor (after bandlimit) | Processing gain for 250 ms at 6.7 kHz BW (≈10·log10(T·B)) | Distortion behaviour | Reverb/noise robustness | Use in app |
|---|---|---|---|---|---|
| **Click / impulse train** (e.g. 5 × 1 ms Hann clicks, 200 ms apart) | very high (energy is tiny for a given peak) | ~0–3 dB | clipping looks like a valid click | **poor**: threshold detection fires on engine thumps, door/HVAC noise, a louder later reflection, or AGC pumping | "Quick visual check" only: the user *hears* it and sees a spike on the scope |
| **MLS / white-noise burst** (OboeTester-style) | 9–12 dB bandlimited (MLS is 0 dB only unfiltered) | ~32 dB | non-linearity spreads as noise over the whole IR (raises the floor) | good for time delay; time-variant gain (AGC, DSP compressor) hurts | Alternative signal "OboeTester-compat mode" |
| **Log-swept sine (ESS, Farina)** | ~3 dB (constant envelope) | ~32 dB, **plus 6–9 dB more loudness at equal peak** | **harmonic distortion is pushed to negative time** (pre-echoes at Δt_k = T·ln k / ln(f2/f1)), so the linear IR stays clean | best: energy at each frequency arrives at a known time, insensitive to stationary noise, robust to mic NS/AGC | **Default** |

Why raw threshold peak detection fails in cars and cross-correlation doesn't:
- Detection SNR of a threshold detector is per-sample SNR. Cross-correlation / matched filtering integrates the whole signal energy: gain ≈ T·B ≈ 1675, i.e. **+32 dB**.
- Car noise (engine 30–120 Hz harmonics, road noise < 500 Hz, HVAC broadband) is largely outside 400–6000 Hz or uncorrelated with the sweep.
- Car cabins are small, so first reflections arrive 0.3–3 ms after the direct sound. RT60 is about 50–120 ms. A threshold fires on whichever arrival crosses first *at whatever gain the AGC currently has*. Matched filtering resolves arrivals separated by ≥ 1/B ≈ 0.15 ms.
- Input DSP (AGC, noise suppression, DSP compressor) changes gain *during* a short click. A swept sine lasting 250 ms is matched in phase, not just level.

**Signal parameters (default):**
- Sweep 300 → 7000 Hz, T = 250 ms. Half-Hann fades of 10 ms at both ends, so the *useful* band covers 400–6000 Hz with full energy.
- **Amplitude:** start at −20 dBFS. Auto-level (§1.8) targets an RX peak between −20 and −6 dBFS, with TX never above −3 dBFS.
- **Pre-silence:** 200 ms of background measurement before the first chirp of each config. Post-silence: the window runs to the max search lag + T + 150 ms of reverb tail.
- **Harmonic pre-echoes** with these parameters, using ln(7000/300) = 3.15: H2 at −55 ms, H3 at −87 ms, H4 at −110 ms relative to the linear IR. The first-arrival back-window (20 ms) is safely shorter.
- **Optional:** play the chirp on **L only**, then **R only**, then both. This tells front-left and right speaker paths apart and exposes per-channel TA delays.

### 1.3 Timeline of one config (one stream open, 3 trials)

```
t: |--open--|--warm 300ms--|--bg 200ms--|CHIRP1 .........window 1.35s.........|CHIRP2 ...0.75s...|CHIRP3 ...0.75s...|close
             discard xruns   noise floor  trial1 (search 0–1000 ms)            spacing adapted after trial1 = L̂+T+150ms+margin
```

- Trial 1 searches 0..1000 ms (`maxLagMs = 1000`, as in OboeTester). The DUDU7's 250 ms is well inside that range.
- After trial 1 gives L̂ with confidence ≥ 0.5, the chirp period becomes `max(0.6 s, L̂ + T + 150 ms + 100 ms)`, and trials 2–3 search only `[L̂ − 50 ms, L̂ + 50 ms]`. This keeps the long tail of one chirp out of the next window.
- If trial 1 fails, keep the 1.35 s period for every trial.

### 1.4 Clock domains and unbiased t = 0 (single and dual stream)

Definitions (all times in ns of `CLOCK_MONOTONIC`, the same clock that AAudio and `AudioTimestamp.TIMEBASE_MONOTONIC` use):

| Symbol | Meaning |
|---|---|
| `n_tx` | TX app frame counter: frames handed to the output stream (callback or `write`). Starts at 0 on start. |
| `n_rx` | RX app frame counter: frames delivered to the app by the input stream. |
| `n0` | **exact** TX frame index of chirp sample 0 = `framesWrittenBeforeThisCallback + offsetInsideBuffer` |
| `fs_tx, fs_rx` | **actual** negotiated rates (read back after open; never assume) |
| `t_k, N_k, B_k` | per callback k: entry time, first frame index, number of frames |

#### Mode A: full duplex, single callback (Oboe `FullDuplexStream`-style, OboeTester's approach)
- The input is read non-blocking *inside* the output callback. After start, **drain** the input (read until empty, possibly twice; prime once), then read exactly `B` frames per callback.
- Assert `n_rx − n_tx = D` stays constant. If a read returns fewer than B frames, mark the trial **invalid (glitch)**.
- Loop domain: TX sample `n0 + j` and RX sample `n0 + j + D'` are paired by construction. Store the RX recording starting at the RX frame read in the same callback in which chirp frame 0 was written, minus a 200 ms pre-roll.
- `RT_loop = lag` (frames) / fs. No timestamps, no bias. `RT_loop = RT_app + B/fs` (see Mode B). Report it as `rt_loop_ms` and don't mix it with `rt_app_ms`.

#### Mode B: dual stream (separate AAudio in/out callbacks, OpenSL, Java, or direct USB IN + AAudio OUT)
Each callback appends `{N_k, B_k, t_k}` to a preallocated lock-free array. `t_k = clock_gettime(CLOCK_MONOTONIC)` as the **first** instruction in the callback.

Lower-envelope anchor (callbacks may be late, never early):
```
a_tx = min_k ( t_k − N_k·1e9/fs_tx )                // "demand time" of TX frame n:  t_tx(n) = a_tx + n·1e9/fs_tx
a_rx = min_k ( t_k − (N_k + B_k)·1e9/fs_rx )        // "ready time"  of RX frame n:  t_rx(n) = a_rx + n·1e9/fs_rx
```
- Use callbacks from the trial window ± 1 s (≥ 50 callbacks).
- Drift (separate crystals, e.g. USB mic vs. car DAC, ±100 ppm) means 0.1 ms per second, which is negligible per trial. Still estimate the slope with a lower-convex-hull fit and report `drift_ppm`.
- Jitter after the min filter is typically < 50 µs. Raw per-callback anchoring (no min filter) would add +0 … +1 burst of **positive bias** (2–20 ms), which is exactly the bias to avoid.

**RX recording alignment:** the analyzer receives RX samples with frame indices `[m0, m0+M)`, where `m0` is the RX frame with `t_rx(m0) ≈ t_tx(n0) − 200 ms`, so a pre-roll exists. The analyzer returns a fractional lag λ (RX samples from `m0 + preRoll`, the first arrival of chirp sample 0). Then:
```
n_echo   = m0 + preRoll + λ                                  // fractional RX frame of first arrival
RT_app   = t_rx(n_echo) − t_tx(n0)                           // ns; what an app loop sees, minus its ring-buffer wait
```
Construct the reference at the RX rate: if `fs_tx ≠ fs_rx`, regenerate the chirp analytically at `fs_rx` (analytic signals need no resampler).

#### Hardware timestamps (both modes, when available)
A **non-RT telemetry thread** every 50 ms (never from the callback, because legacy paths take locks or binder calls):
- AAudio: `AAudioStream_getTimestamp(s, CLOCK_MONOTONIC, &F, &T)`
- Java: `AudioTrack.getTimestamp(ts)`, `AudioRecord.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC)`

It collects pairs `(F_j, T_j)`. Fit `T = c + F·1e9/fs` by **median of residuals**: `c = median_j(T_j − F_j·1e9/fs)`.
```
t_pres(n) = c_tx + n·1e9/fs_tx     // when TX frame n is (claimed to be) presented at the "speaker"
t_cap(n)  = c_rx + n·1e9/fs_rx     // when RX frame n was (claimed to be) captured at the "mic"
L_out_rep = t_pres(n) − t_tx(n)  = c_tx − a_tx          // constant: reported output latency
L_in_rep  = t_rx(n)   − t_cap(n) = a_rx − c_rx          // constant: reported input latency
RT_hw     = t_cap(n_echo) − t_pres(n0)                  // acoustic + UNREPORTED delays only
Identity:  RT_app = L_out_rep + RT_hw + L_in_rep        (exact algebra, use it as a self-check)
```
Validity checks on timestamps:
- Fit residual stddev < 0.5 ms.
- `T` must not be in the future for input or in the past for output by more than the buffer.
- `L_out_rep` and `L_in_rep` must be > 0 and < 500 ms.
- If `getTimestamp` returns `AAUDIO_ERROR_INVALID_STATE` or `UNIMPLEMENTED`, or fails the checks, set `timestamps_valid=false`. Fall back to `L_out_rep ≈ bufferSizeInFrames/fs` (lower bound), mark the decomposition "estimated", and still report RT_app.

On the legacy (non-MMAP) path, AAudio input timestamps come from `AudioRecord::getTimestamp`, which depends on the HAL's `get_capture_position()`. If the Unisoc HAL doesn't implement it, AudioFlinger substitutes server read times. `L_in_rep` then *omits* the ALSA/HAL capture buffer, and that missing part surfaces inside U. Record `timestamp_source` = `"hal"|"server"|"none"` (approximate it by checking whether `T_j − F_j/fs` steps with HAL period granularity).

#### Direct USB IN (libusb or `UsbDeviceConnection` isochronous)
- Anchor on URB completion: `a_usb = min_k (t_complete_k − N_end_k·1e9/fs)`.
- Full-speed iso packets are 1 ms (high-speed microframes 125 µs). The true capture time precedes completion by about one packet interval plus host-controller latency, so add `usb_in_bias_ms = 1.0` as a nominal correction with ±1 ms stated uncertainty.
- Sample-rate feedback for async endpoints: use the measured `fs` (frames per second of the fit), not the nominal one.

#### Calibration and self-checks (run once per app version)
1. **Digital loopback unit test:** feed TX directly into RX with a known offset K inside the app (no audio device). λ must equal K ± 0.01 samples.
2. **Mode A vs Mode B on the same AAudio config:** `RT_loop − RT_app` must be `B/fs ± 0.3 ms`.
3. **Optional electrical loopback** with a USB audio interface (line out → line in cable): the result must match OboeTester ± 1 ms.

### 1.5 Fast cross-correlation: FFT vs. direct vs. coarse/fine

Case: 48 kHz. Reference = 250 ms chirp (L = 12,000). Recording = 200 ms pre-roll + 1000 ms search + 250 ms chirp + 150 ms tail ≈ 1.6 s (76,800 samples).

| Method | Work | Est. time on UIS7870 (A75 @ 2 GHz, scalar float / NEON) | Accuracy |
|---|---|---|---|
| Direct time-domain, all lags | 48,000 lags × 12,000 taps ≈ 5.8·10⁸ MAC | ~1.2 s scalar / ~0.3 s NEON | exact |
| Task example: 28,800 × 28,800 | 8.3·10⁸ MAC | ~1.7 s / ~0.45 s | exact |
| OboeTester coarse (stride 16 on lags *and* taps) + fine ±64 | ≈ (48,000/16)·(12,000/16) + 128·12,000 ≈ 3.8·10⁶ | < 10 ms | **aliased** for raw broadband signals; fine only for envelope-domain correlation |
| Downsample-by-4 with a proper anti-alias FIR (12 kHz), coarse full search, then fine ±2 ms at 48 kHz | ≈ (12,000·3,000) + (192·12,000) ≈ 3.8·10⁷ | ~40 ms | exact if 400–6000 Hz band fits (it does: 6 kHz = Nyquist of 12 kHz is the edge, so use 400–5000 for coarse) |
| **FFT, N = 131,072 (≥ len(rx)+len(ref)−1), 3 FFTs** (rx fwd, ref fwd (cacheable), 1 inverse) | ≈ 3 × 5N·log2N ≈ 3.3·10⁷ flops | **~15–40 ms** scalar radix-2 | exact, gives the *whole* lag axis + analytic envelope for free |

**Choose the FFT.** It is simpler, has no aliasing caveats, and (crucially) yields the band-limited impulse response and its Hilbert envelope in the same pass. Those are needed for first-arrival detection and the correlogram plot. Memory: 2 × 131,072 complex floats = 2 MB. Preallocate per config (not on the audio thread), and run the analysis on a worker thread *after* the trial window closes.

### 1.6 Analysis algorithm (exact)

Inputs: `rx[0..Lr)` (preRoll samples of background, then the window), `ref[0..Lt)`, fs, search range `[minLag, maxLag]` (relative to the pre-roll end).

1. `N = nextPow2(Lr + Lt − 1)`. Zero-pad. `Y = FFT(rx)`, `R = FFT(ref)` (cache R per (fs, chirp params, N)).
2. **Regularised deconvolution in band, directly to analytic form:**
   `H[k] = 2·W(f_k)·Y[k]·conj(R[k]) / (|R[k]|² + ε)` for 0 < k < N/2. Set `H[k] = 0` at k = 0 and k ≥ N/2 (zeroing negative frequencies gives the analytic signal).
   - `ε = 1e−3·max|R|²` (−30 dB regularisation).
   - `W(f)` is a Tukey band window: 0 below 400−150 Hz, cosine taper up to 400 Hz, flat to 6000 Hz, cosine taper to 6150 Hz, 0 above. The tapers keep the band-limited impulse sidelobes below about −40 dB.
   - Deconvolution (not a plain matched filter) whitens the pink ESS spectrum. This gives a sharp, symmetric band-limited impulse (main lobe ≈ 1/5600 Hz ≈ 0.18 ms) for every arrival.
3. `h_a = IFFT(H)`. `h = Re(h_a)` is the band-limited room/system IR versus lag. **Envelope `e[l] = |h_a[l]|`.**
4. **Global peak** `P = max e[l]` over `l ∈ [preRoll+minLag, min(preRoll+maxLag, Lr−Lt)]`, at index `l_pk`.
5. **Noise floor:** RMS and 99th percentile of `e[l]` over all valid lags *outside* `[l_pk − 120 ms, l_pk + 250 ms]`. This excludes the harmonic pre-echoes and the reverb tail. The region includes negative-latency lags (the pre-roll), which are pure noise by causality.
6. **First arrival:**
   - `thr = max(P·10^(−12/20), noiseP99·10^(6/20))`.
   - Scan `l` from `l_pk − 20 ms` upward; take the first `l` with `e[l] ≥ thr`, then climb to the local maximum `l_fa`.
   - Refine with **parabolic interpolation**: `δ = 0.5·(e₋ − e₊)/(e₋ − 2e₀ + e₊)`, `λ_fa = l_fa + δ − preRoll`. Do the same for `λ_max`.
   - Constants: 12 dB because direct sound from the nearest speaker can be well below a later, louder arrival in a car, but not by more than about 10–12 dB at the head position. 20 ms covers physical path differences (≤ 3 m → 9 ms) plus TA up to about 10 ms, and stays < 55 ms (H2 pre-echo).
7. **Metrics:**
   - `PNR_dB = 20·log10(P / noiseRms)` (envelope peak to noise RMS). Good car measurements: 25–45 dB.
   - `uniqueness_dB = 20·log10(P / max e[l])` over valid lags **outside the "near zone"** `[l_fa − 25 ms, l_fa + 80 ms]`, with ±3 ms masks at the predicted harmonic pre-echo positions `l_pk − Δt_k`, k = 2..5. If < 6 dB, there is a competing peak far away: a periodic artefact, a double audio path (e.g. the same audio arriving through two routes), or a wrong window.
   - `rho` = OboeTester-style normalised correlation at the integer first-arrival lag, computed in the time domain over Lt samples: `Σ rx·ref / sqrt(Σrx²·Σref²)`. Reverb lowers it (0.2–0.7 is normal in a car). Report it, but don't gate on it.
   - `snr_dB` = RMS(rx over the chirp window at λ_fa) vs RMS(pre-roll).
   - `clipped_fraction` = share of rx samples with |x| ≥ 0.98.
   - `secondary_peaks` = up to 6 local maxima within `[l_fa − 25 ms, l_fa + 300 ms]`, non-max-suppressed at 1 ms, reported as `(Δms from first arrival, dB re P)`. This is the *car cabin fingerprint*: early reflections and the per-speaker TA spread.
   - `fa_minus_max_ms` = λ_max − λ_fa (0 if the first arrival is the max).
8. **Confidence (0..1):**
   `conf = sat((PNR_dB − 15)/20) · sat((uniqueness_dB − 3)/9) · (clipped_fraction > 1e−3 ? 0.5 : 1) · (rx_peak < −50 dBFS ? 0 : 1)`, where `sat(x) = clamp(x, 0, 1)`.
   Accept a trial if `conf ≥ 0.5`. A config result = **median** of accepted trials (≥ 2 of 3 needed). Jitter = stddev and IQR of accepted trials. Flag `unstable` if any accepted trial deviates from the median by > 1 ms.
9. **Reason codes:** `OK`, `LOW_SNR`, `AMBIGUOUS`, `CLIPPED`, `NO_SIGNAL`, `GLITCH` (xrun during window), `TS_INVALID`, `RANGE` (peak at the search edge).

### 1.7 Reference C++ (self-contained; FFT ≈ 60 lines, analyzer ≈ 150 lines)

```cpp
// ===== latency_dsp.h — portable C++17, no dependencies =====
#pragma once
#include <algorithm>
#include <cmath>
#include <complex>
#include <cstdint>
#include <string>
#include <vector>

namespace lat {
using cpx = std::complex<float>;
static constexpr double kPi = 3.14159265358979323846;

// ---------- iterative radix-2 complex FFT (in place) ----------
class Fft {
public:
    explicit Fft(int n) : n_(n), rev_(n), tw_(n / 2) {
        int lg = 0;
        while ((1 << lg) < n) ++lg;
        for (int i = 0; i < n; ++i) {
            int r = 0;
            for (int b = 0; b < lg; ++b) if (i & (1 << b)) r |= 1 << (lg - 1 - b);
            rev_[i] = r;
        }
        for (int k = 0; k < n / 2; ++k) {            // twiddles computed in double
            double a = -2.0 * kPi * k / n;
            tw_[k] = cpx(float(std::cos(a)), float(std::sin(a)));
        }
    }
    int size() const { return n_; }
    void forward(cpx* x) const { run(x, false); }
    void inverse(cpx* x) const {
        run(x, true);
        const float s = 1.0f / float(n_);
        for (int i = 0; i < n_; ++i) x[i] *= s;
    }
private:
    void run(cpx* x, bool inv) const {
        for (int i = 0; i < n_; ++i) if (i < rev_[i]) std::swap(x[i], x[rev_[i]]);
        for (int len = 2; len <= n_; len <<= 1) {
            const int half = len >> 1, step = n_ / len;
            for (int i = 0; i < n_; i += len) {
                for (int j = 0; j < half; ++j) {
                    const cpx w = tw_[j * step];
                    const float wr = w.real(), wi = inv ? -w.imag() : w.imag();
                    const cpx b = x[i + j + half];
                    const cpx v(b.real() * wr - b.imag() * wi, b.real() * wi + b.imag() * wr);
                    const cpx u = x[i + j];
                    x[i + j] = u + v;
                    x[i + j + half] = u - v;
                }
            }
        }
    }
    int n_;
    std::vector<int> rev_;
    std::vector<cpx> tw_;
};

inline int nextPow2(int v) { int n = 1; while (n < v) n <<= 1; return n; }

// ---------- exponential (log) sine sweep, Farina ----------
// f(t) = f1 * exp(t/K), K = T / ln(f2/f1). Half-Hann fades at both ends.
inline std::vector<float> makeLogSweep(double fs, double f1, double f2, double T,
                                       double fadeMs, float amplitude) {
    const int L = int(std::lround(T * fs));
    const double K = T / std::log(f2 / f1);
    const int fade = std::max(1, int(fadeMs * 1e-3 * fs));
    std::vector<float> s(L);
    for (int n = 0; n < L; ++n) {
        const double t = n / fs;
        const double phase = 2.0 * kPi * f1 * K * (std::exp(t / K) - 1.0);
        double g = 1.0;
        if (n < fade) g = 0.5 - 0.5 * std::cos(kPi * n / fade);
        else if (n >= L - fade) g = 0.5 - 0.5 * std::cos(kPi * (L - 1 - n) / fade);
        s[n] = float(amplitude * g * std::sin(phase));
    }
    return s;
}
// Time offset (s) of the k-th harmonic pre-echo in the deconvolved IR (negative = earlier).
inline double harmonicOffsetSec(double T, double f1, double f2, int k) {
    return -T * std::log(double(k)) / std::log(f2 / f1);
}

struct AnalyzerParams {
    double fs = 48000.0;
    double sweepF1 = 300, sweepF2 = 7000, sweepT = 0.25;   // for harmonic masks
    double bandLo = 400, bandHi = 6000, bandTaper = 150;     // analysis band (Hz)
    double minLagMs = 0, maxLagMs = 1000;                    // relative to pre-roll end
    double faRelDb = 12, faBackMs = 20;                      // first-arrival rule
    double regularization = 1e-3;                             // eps = reg * max|R|^2
    int    preRoll = 0;                                       // rx[0..preRoll) = background
};

struct SecondaryPeak { double deltaMs; double relDb; };

struct LatencyResult {
    bool   ok = false;
    std::string reason = "NO_SIGNAL";
    double firstArrivalSamples = -1, maxPeakSamples = -1;    // fractional, rel. to pre-roll end
    double firstArrivalMs = 0, maxPeakMs = 0, faMinusMaxMs = 0;
    double pnrDb = 0, uniquenessDb = 0, rho = 0, snrDb = 0;
    double clippedFraction = 0, rxPeakDbfs = -200, confidence = 0;
    std::vector<SecondaryPeak> secondary;
    std::vector<float> envelopeDb;   // decimated correlogram for the UI plot (optional)
};

inline double sat01(double x) { return x < 0 ? 0 : (x > 1 ? 1 : x); }

inline double bandWindow(double f, const AnalyzerParams& p) {
    const double a = p.bandLo - p.bandTaper, b = p.bandLo, c = p.bandHi, d = p.bandHi + p.bandTaper;
    if (f <= a || f >= d) return 0.0;
    if (f < b) return 0.5 - 0.5 * std::cos(kPi * (f - a) / (b - a));
    if (f > c) return 0.5 + 0.5 * std::cos(kPi * (f - c) / (d - c));
    return 1.0;
}

inline double parabolicOffset(double em, double e0, double ep) {
    const double den = em - 2.0 * e0 + ep;
    return (std::fabs(den) < 1e-20) ? 0.0 : 0.5 * (em - ep) / den;
}

// rx: recording (preRoll background samples, then the measurement window)
// ref: the exact TX chirp at the RX sample rate
inline LatencyResult analyzeRoundTrip(const std::vector<float>& rx, const std::vector<float>& ref,
                                      const AnalyzerParams& p) {
    LatencyResult r;
    const int Lr = int(rx.size()), Lt = int(ref.size());
    const double fs = p.fs;
    auto ms2n = [&](double ms) { return int(std::lround(ms * 1e-3 * fs)); };
    if (Lt < 16 || Lr < Lt + p.preRoll + 16) { r.reason = "RANGE"; return r; }

    // ---- level checks ----
    double pk = 0; int clipped = 0;
    for (float v : rx) { double a = std::fabs(v); pk = std::max(pk, a); if (a >= 0.98) ++clipped; }
    r.clippedFraction = double(clipped) / Lr;
    r.rxPeakDbfs = 20.0 * std::log10(pk + 1e-12);

    // ---- frequency-domain deconvolution -> analytic band-limited IR ----
    const int N = nextPow2(Lr + Lt - 1);
    Fft fft(N);                                   // production: cache per N
    std::vector<cpx> Y(N), R(N);
    for (int i = 0; i < Lr; ++i) Y[i] = cpx(rx[i], 0.f);
    for (int i = 0; i < Lt; ++i) R[i] = cpx(ref[i], 0.f);
    fft.forward(Y.data());
    fft.forward(R.data());                        // production: cache R
    double maxR2 = 0;
    for (int k = 0; k < N / 2; ++k) maxR2 = std::max(maxR2, double(std::norm(R[k])));
    const double eps = p.regularization * maxR2 + 1e-30;
    for (int k = 0; k < N; ++k) {
        if (k == 0 || k >= N / 2) { Y[k] = 0.f; continue; }   // analytic: drop DC/neg. freqs
        const double w = bandWindow(k * fs / N, p);
        if (w == 0.0) { Y[k] = 0.f; continue; }
        const cpx g = Y[k] * std::conj(R[k]);
        Y[k] = g * float(2.0 * w / (double(std::norm(R[k])) + eps));
    }
    fft.inverse(Y.data());                        // Y[l] = analytic IR at lag l

    const int lagMax = Lr - Lt;                   // full overlap
    std::vector<float> e(lagMax + 1);
    for (int l = 0; l <= lagMax; ++l) e[l] = std::abs(Y[l]);

    const int lo = std::max(0, p.preRoll + ms2n(p.minLagMs));
    const int hi = std::min(lagMax, p.preRoll + ms2n(p.maxLagMs));
    if (hi - lo < 8) { r.reason = "RANGE"; return r; }
    int lpk = lo; float P = 0;
    for (int l = lo; l <= hi; ++l) if (e[l] > P) { P = e[l]; lpk = l; }
    if (P <= 0) return r;

    // ---- noise floor outside [pk-120ms, pk+250ms] ----
    std::vector<float> noise;
    const int exA = lpk - ms2n(120), exB = lpk + ms2n(250);
    for (int l = 0; l <= lagMax; ++l) if (l < exA || l > exB) noise.push_back(e[l]);
    double nRms = 1e-30, nP99 = 1e-30;
    if (noise.size() > 64) {
        double s2 = 0; for (float v : noise) s2 += double(v) * v;
        nRms = std::sqrt(s2 / noise.size());
        size_t q = size_t(0.99 * (noise.size() - 1));
        std::nth_element(noise.begin(), noise.begin() + q, noise.end());
        nP99 = noise[q];
    }

    // ---- first arrival: earliest local max >= thr within faBackMs before the global peak ----
    const double thr = std::max(double(P) * std::pow(10.0, -p.faRelDb / 20.0), nP99 * std::pow(10.0, 6.0 / 20.0));
    int lfa = lpk;
    for (int l = std::max(lo, lpk - ms2n(p.faBackMs)); l <= lpk; ++l) {
        if (e[l] >= thr) {
            while (l + 1 <= lpk && e[l + 1] >= e[l]) ++l;   // climb to local max
            lfa = l; break;
        }
    }
    auto refine = [&](int l) {
        if (l <= 0 || l >= lagMax) return double(l);
        return l + parabolicOffset(e[l - 1], e[l], e[l + 1]);
    };
    r.firstArrivalSamples = refine(lfa) - p.preRoll;
    r.maxPeakSamples = refine(lpk) - p.preRoll;
    r.firstArrivalMs = 1e3 * r.firstArrivalSamples / fs;
    r.maxPeakMs = 1e3 * r.maxPeakSamples / fs;
    r.faMinusMaxMs = r.maxPeakMs - r.firstArrivalMs;

    // ---- uniqueness: strongest competitor outside near zone & harmonic masks ----
    const int nzA = lfa - ms2n(25), nzB = lfa + ms2n(80);
    float comp = 1e-30f;
    for (int l = 0; l <= lagMax; ++l) {
        if (l >= nzA && l <= nzB) continue;
        bool masked = false;
        for (int k = 2; k <= 5 && !masked; ++k) {
            const int hk = lpk + int(std::lround(harmonicOffsetSec(p.sweepT, p.sweepF1, p.sweepF2, k) * fs));
            if (std::abs(l - hk) <= ms2n(3)) masked = true;
        }
        if (!masked) comp = std::max(comp, e[l]);
    }
    r.pnrDb = 20.0 * std::log10(P / nRms);
    r.uniquenessDb = 20.0 * std::log10(P / comp);

    // ---- rho (OboeTester-like normalised correlation) & SNR at the first-arrival lag ----
    {
        double sxy = 0, sxx = 0, syy = 0;
        for (int k = 0; k < Lt; ++k) { double x = rx[lfa + k], y = ref[k]; sxy += x * y; sxx += x * x; syy += y * y; }
        r.rho = (sxx > 0 && syy > 0) ? sxy / std::sqrt(sxx * syy) : 0;
        double bg = 0; for (int i = 0; i < p.preRoll; ++i) bg += double(rx[i]) * rx[i];
        bg = p.preRoll > 0 ? bg / p.preRoll : 1e-20;
        r.snrDb = 10.0 * std::log10((sxx / Lt + 1e-30) / (bg + 1e-30));
    }

    // ---- secondary peaks (cabin fingerprint) ----
    {
        std::vector<std::pair<float, int>> cands;
        const int a = std::max(1, lfa - ms2n(25)), b = std::min(lagMax - 1, lfa + ms2n(300));
        for (int l = a; l <= b; ++l)
            if (e[l] > e[l - 1] && e[l] >= e[l + 1] && e[l] > thr * 0.5 && l != lfa) cands.push_back({e[l], l});
        std::sort(cands.begin(), cands.end(), [](auto& x, auto& y) { return x.first > y.first; });
        std::vector<int> kept;
        for (auto& c : cands) {
            bool nearKept = std::abs(c.second - lfa) < ms2n(1);
            for (int k : kept) if (std::abs(k - c.second) < ms2n(1)) nearKept = true;
            if (nearKept) continue;
            kept.push_back(c.second);
            r.secondary.push_back({1e3 * (c.second - lfa) / fs, 20.0 * std::log10(c.first / P)});
            if (kept.size() >= 6) break;
        }
    }

    // ---- envelope plot (dB re peak, 1 point per 0.5 ms over search range) ----
    for (int l = lo; l <= hi; l += std::max(1, ms2n(0.5))) {
        float m = 0; for (int j = l; j < std::min(hi + 1, l + ms2n(0.5)); ++j) m = std::max(m, e[j]);
        r.envelopeDb.push_back(float(20.0 * std::log10(m / P + 1e-9)));
    }

    // ---- confidence & reason ----
    r.confidence = sat01((r.pnrDb - 15.0) / 20.0) * sat01((r.uniquenessDb - 3.0) / 9.0)
                 * (r.clippedFraction > 1e-3 ? 0.5 : 1.0) * (r.rxPeakDbfs < -50 ? 0.0 : 1.0);
    if (r.rxPeakDbfs < -50) r.reason = "NO_SIGNAL";
    else if (lpk <= lo + 1 || lpk >= hi - 1) r.reason = "RANGE";
    else if (r.clippedFraction > 1e-3) r.reason = "CLIPPED";
    else if (r.pnrDb < 20) r.reason = "LOW_SNR";
    else if (r.uniquenessDb < 6) r.reason = "AMBIGUOUS";
    else r.reason = "OK";
    r.ok = (r.confidence >= 0.5) && (r.reason == "OK" || r.reason == "CLIPPED");
    return r;
}

// Median / IQR helpers for aggregating trials
inline double median(std::vector<double> v) {
    if (v.empty()) return NAN;
    std::sort(v.begin(), v.end());
    size_t n = v.size();
    return n % 2 ? v[n / 2] : 0.5 * (v[n / 2 - 1] + v[n / 2]);
}
inline double iqr(std::vector<double> v) {
    if (v.size() < 2) return 0;
    std::sort(v.begin(), v.end());
    auto q = [&](double f) { double i = f * (v.size() - 1); size_t a = size_t(i); double t = i - a;
                             return a + 1 < v.size() ? v[a] * (1 - t) + v[a + 1] * t : v[a]; };
    return q(0.75) - q(0.25);
}
} // namespace lat
```

### 1.8 Auto-level (run once per config, during the 300 ms warm-up)
1. Play a 100 ms, 1 kHz tone burst at −30 dBFS. Measure the RX peak in the expected window. Since the latency is still unknown, use the whole 1 s window and accept any arrival.
2. Gain step `g = clamp(−12 dBFS − rxPeak_dBFS, −20, +27) dB`. TX level = −30 + g, capped at −3 dBFS.
3. If RX is still < −50 dBFS at TX −3 dBFS, report `NO_SIGNAL` ("car volume too low, or mic muted/routed elsewhere").

Tell the user in the UI: set car volume to about 50%, turn off loudness/compressor if possible, and make sure no music is playing during the sweep. Music *can* stay on for the karaoke mode, but not for measurement.

### 1.9 Latency decomposition

Inputs per config: `RT_app` (or `RT_loop`), `L_out_rep`, `L_in_rep`, `air`, the karaoke ring wait `L_ring`, and the stream params.

```
air_ms         = d_spk→mic[m] / c,   c = 331.3 + 0.606·T_cabin[°C]  (m/s)   ≈ 2.92 ms per metre at 20 °C
U_ms           = RT_hw − air_ms   =  RT_app − L_out_rep − L_in_rep − air_ms        // unaccounted HAL / codec / AK7739 / MCU
SW_ms          = L_out_rep + L_in_rep                                                // software/framework-visible buffering
min_SW_ms      = 2·burst_out/fs + 2·burst_in/fs     (theoretical floor for double-buffered callback I/O)
SW_excess_ms   = SW_ms − min_SW_ms                                                   // what tuning could still remove
Loop_pred_ms   = RT_app − air_spk→mic + L_ring + air_mouth→mic + air_spk→ear  ≈  RT_app + L_ring
```
- `L_ring` is measured live in karaoke mode as the mean ring occupancy / fs. A single-callback full-duplex design has `L_ring = B/fs` (one burst).
- Optional sub-decomposition of `L_out_rep` (from `dumpsys media.audio_flinger`, when the app has `android.permission.DUMP` via `adb shell pm grant <pkg> android.permission.DUMP`, or pasted by the user):
  - client buffer = `bufferSizeInFrames/fs`
  - mixer period = `"Normal frame count"/fs`
  - HAL/ALSA = `"HAL frame count"·periods/fs`, plus the thread `"Latency"` field

**Interpretation (shown as a stacked bar: Software | Air | Unaccounted):**

| Pattern | Meaning | Action |
|---|---|---|
| U < 15 ms and SW_excess > 20 ms | software buffering dominates | FAST/MMAP/preset/buffer tuning will help |
| U 15–40 ms | DSP blocks / SRC / codec FIFO, partially fixable | test DSP-off (TA, surround, EQ off), 48 kHz native, other output usage |
| **U ≥ 40 ms** | latency lives *below* the HAL timestamp point (AK7739 or MCU path, BT-module mic, vendor HAL ring) | **software cannot fix it**; go to a hardware path (AK7739 analog mic/AUX mix, external mixer) |
| timestamps invalid | decomposition only approximate | use triangulation (below) |

**Triangulation (separates input from output without trusting timestamps):**
- Measure `RT(o, i)` for outputs o ∈ {CAR, USB} and inputs i ∈ {BUILTIN, USBMIC}, with the mics co-located (taped together, so air paths are equal within < 0.3 ms):
```
RT(o,i) = Lo + Li + air(o,i)
Δ_in   = RT(CAR,BUILTIN) − RT(CAR,USBMIC)   = L_in(BUILTIN) − L_in(USBMIC)
Δ_out  = RT(CAR,USBMIC)  − RT(USB,USBMIC)   = L_out(CAR) − L_out(USB) + [air(CAR)−air(USB)]
```
- USB audio paths are short and well-timestamped (typically 5–15 ms each way on Android, with no vendor DSP). So `L_in(BUILTIN) ≈ Δ_in + L_in_rep(USBMIC)` and `L_out(CAR) ≈ Δ_out + L_out_rep(USB)`, both to about ±2 ms.
- That answers *"is the 250 ms in the mic path or the speaker path?"* with no trust in vendor timestamps.
- A USB mic alone (no USB output) already gives Δ_in, which is the most likely culprit split.

**Hardware path probe ("AUX probe"):** if a USB audio interface is available, route its line out into the car's AUX input and measure `USB out → AUX → AK7739 → speakers → USB mic`. Subtracting the USB interface's own round trip (loopback cable) gives the AK7739 analog-input path latency. If it is a few ms, a **hardware mic preamp into AUX** is a verified sub-10 ms karaoke route, and the measurement proves it before anyone buys a mixer.

### 1.10 Driving the TX/RX from AAudio (illustrative)

```c++
// Output callback: exact chirp frame index (n0) bookkeeping + callback anchoring
aaudio_data_callback_result_t outCb(AAudioStream* s, void* ud, void* audio, int32_t nFrames) {
    auto* E = static_cast<Engine*>(ud);
    const int64_t tEntry = nowMonoNs();                    // FIRST instruction
    const int64_t N = E->txFrames;                         // frames written before this callback
    E->txStamps.push({N, nFrames, tEntry});                // preallocated SPSC ring, no alloc
    float* out = static_cast<float*>(audio);
    for (int i = 0; i < nFrames; ++i) {
        float v = 0.f;
        if (E->chirpArmed.load(std::memory_order_acquire) && E->chirpPos < E->chirpLen) {
            if (E->chirpPos == 0) E->n0 = N + i;           // <-- exact TX frame of chirp sample 0
            v = E->chirp[E->chirpPos++] * E->txGain;
        }
        for (int c = 0; c < E->outCh; ++c) out[i * E->outCh + c] = (c & E->chanMask) ? v : 0.f;
    }
    E->txFrames = N + nFrames;
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}
// Input callback: copy into a preallocated capture ring tagged with absolute RX frame index
aaudio_data_callback_result_t inCb(AAudioStream* s, void* ud, void* audio, int32_t nFrames) {
    auto* E = static_cast<Engine*>(ud);
    const int64_t tEntry = nowMonoNs();
    const int64_t N = E->rxFrames;
    E->rxStamps.push({N, nFrames, tEntry});
    E->capture.write(static_cast<const float*>(audio), nFrames, E->inCh, /*ch*/0, /*absFrame*/N);
    E->rxFrames = N + nFrames;
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}
// Telemetry thread (every 50 ms): AAudioStream_getTimestamp(out, CLOCK_MONOTONIC, &F, &T) -> txTs.push({F,T});
// same for input -> rxTs. Also poll AAudioStream_getXRunCount() for both streams; xrun delta in a window => GLITCH.
static inline int64_t nowMonoNs() { timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts); return ts.tv_sec * 1000000000LL + ts.tv_nsec; }
```

Stream knobs that must be **read back** after open and logged as "actual":
- `AAudioStream_getSampleRate`, `getFramesPerBurst`, `getBufferSizeInFrames`, `getBufferCapacityInFrames`
- `getPerformanceMode`, `getSharingMode`, `getDeviceId`, `getInputPreset`, `getUsage`, `getFormat`, `getChannelCount`
- `isMMapUsed`, from `AAudioStream_isMMapUsed` via `dlsym(libaaudio.so)` as Oboe's `AAudioExtensions` does
- `AAudio_setMMapPolicy(AAUDIO_POLICY_NEVER|AUTO|ALWAYS)` via dlsym, to force MMAP on or off per config
- Java path: `AudioTrack.getPerformanceMode()` (API 26) reveals whether a FAST track was really granted
- System props to record: `aaudio.mmap_policy`, `aaudio.mmap_exclusive_policy`, `aaudio.hw_burst_min_usec`

### 1.11 Speed-of-sound / geometry helper
The user enters speaker-to-mic distance (default 1.0 m; mic in the headliner to the door speaker is often 0.8–1.5 m). ±0.5 m → ±1.5 ms, which is irrelevant against 250 ms but matters at the < 20 ms target, so show the field. Cabin temperature is optional (default 22 °C, giving c = 344.6 m/s).

### 1.12 Validation of the reference code (synthetic car cabin, run on the dev Mac)

Test signal, produced by the test below:
- Loudspeaker non-linearity `tanh(1.5x)/1.5`, which creates harmonic pre-echoes.
- Direct sound at **250.30 ms**, gain 0.25.
- **Louder** reflection / second speaker at +1.7 ms, gain 0.55.
- Reflections at +3.1 ms (0.3) and +6.5 ms (0.2).
- Exponential diffuse tail with RT60 = 90 ms.
- Engine-like hum: 40 Hz and 80 Hz at amplitude 0.05, plus white noise at −46 dBFS.
- 200 ms pre-roll; search range 0–1000 ms.

```cpp
// ===== test_latency.cpp (concatenate after latency_dsp.h and vocal_dsp.h) =====
#include <chrono>
#include <cstdio>
#include <random>
int main() {
    using namespace lat;
    const double fs = 48000;
    AnalyzerParams p; p.fs = fs; p.preRoll = int(0.2 * fs);
    auto ref = makeLogSweep(fs, p.sweepF1, p.sweepF2, p.sweepT, 10.0, 0.5f);
    const int Lr = p.preRoll + int(1.0 * fs) + int(ref.size()) + int(0.15 * fs);
    std::vector<float> rx(Lr, 0.f);
    std::mt19937 rng(7); std::normal_distribution<float> gn(0.f, 1.f);
    std::vector<float> spk(ref.size());
    for (size_t i = 0; i < ref.size(); ++i) spk[i] = std::tanh(1.5f * ref[i]) / 1.5f;   // speaker distortion
    const double trueMs = 250.30;
    const int d0 = p.preRoll + int(std::lround(trueMs * 1e-3 * fs));
    struct Tap { double ms; float g; };
    std::vector<Tap> taps = {{0.0, 0.25f}, {1.7, 0.55f}, {3.1, 0.30f}, {6.5, 0.20f}};
    for (int k = 0; k < 2000; ++k) {                                // diffuse tail, RT60 = 90 ms
        double ms = 8.0 + 0.06 * k; taps.push_back({ms, float(0.12 * gn(rng) * std::pow(10.0, -3.0 * ms / 90.0))});
    }
    for (auto& t : taps) {
        int d = d0 + int(std::lround(t.ms * 1e-3 * fs));
        for (size_t i = 0; i < spk.size() && d + int(i) < Lr; ++i) rx[d + i] += t.g * spk[i];
    }
    for (int i = 0; i < Lr; ++i)
        rx[i] += 0.05f * float(std::sin(2 * kPi * 40 * i / fs) + std::sin(2 * kPi * 80 * i / fs)) + 0.005f * gn(rng);

    auto t0 = std::chrono::steady_clock::now();
    LatencyResult r = analyzeRoundTrip(rx, ref, p);
    auto t1 = std::chrono::steady_clock::now();
    std::printf("reason=%s ok=%d conf=%.2f\n", r.reason.c_str(), r.ok, r.confidence);
    std::printf("firstArrival=%.3f ms (true %.3f)  maxPeak=%.3f ms  faMinusMax=%.2f ms\n",
                r.firstArrivalMs, trueMs, r.maxPeakMs, r.faMinusMaxMs);
    std::printf("PNR=%.1f dB uniq=%.1f dB rho=%.2f snr=%.1f dB clip=%.4f analysis=%.1f ms\n",
                r.pnrDb, r.uniquenessDb, r.rho, r.snrDb, r.clippedFraction,
                std::chrono::duration<double, std::milli>(t1 - t0).count());
    for (auto& s : r.secondary) std::printf("  secondary %+7.2f ms %6.1f dB\n", s.deltaMs, s.relDb);
    // digital loopback self-test: exact integer delay
    std::vector<float> rx2(Lr, 0.f); const int K = p.preRoll + 12345;
    for (size_t i = 0; i < ref.size(); ++i) rx2[K + i] = ref[i];
    auto r2 = analyzeRoundTrip(rx2, ref, p);
    std::printf("self-test: expected %d got %.3f samples\n", 12345, r2.firstArrivalSamples);
    // vocal DSP smoke test
    vox::VocalChain chain; chain.prepare(fs);
    float worst = 0; for (int i = 0; i < 48000; ++i) { float x = 0.9f * float(std::sin(2 * kPi * 2500 * i / fs)); worst = std::max(worst, std::fabs(chain.process(x))); }
    std::printf("vocal chain: peak out %.3f (ceiling %.3f) howl=%d muted=%d\n", worst, chain.limiter.ceiling, chain.howl.howling, chain.muted());
    return 0;
}
```

**Result (macOS clang `-O2`, Apple Silicon):**

```
reason=OK ok=1 conf=1.00
firstArrival=250.298 ms (true 250.300)  maxPeak=252.001 ms  faMinusMax=1.70 ms
PNR=66.1 dB uniq=36.7 dB rho=0.26 snr=15.5 dB clip=0.0001 analysis=5.9 ms
  secondary   +1.71 ms    0.0 dB      <- the louder reflection (= global max)
  secondary   +3.10 ms   -5.4 dB
  secondary   +8.73 ms   -8.2 dB      <- diffuse tail
  secondary   +6.50 ms   -9.0 dB
  secondary  +12.48 ms  -10.8 dB
  secondary  +11.02 ms  -11.9 dB
self-test: expected 12345 got 12345.000 samples
vocal chain: peak out 0.454 (ceiling 0.891) howl=1 muted=1   <- a sustained 0.9 FS pure tone is (correctly) treated as howl
```

Additional howl-guard check (5 s per signal through `VocalChain`, reverb off):
- glottal-pulse + formant "voice": 0 howl samples, not muted
- 220 Hz sawtooth (synth bleed): 0, not muted
- 20 harmonics with random phases: 0, not muted
- pure 2.5 kHz sine at 0.3 FS: howl flagged, mute latched

Synthetic signals are not real singing. Validate the crest threshold (5 dB) on real vocals and on music bleed in the car. In Music-friendly mode, make the CF-only *hard mute* path require confirmation from the spectral detector (PHPR), and keep CF-only to ducking. The reason: sustained flute or sine-like synth notes in the music can have a crest factor near 3–4 dB.

The first arrival is found at the true direct-sound time even though a reflection 1.7 ms later is 6.8 dB louder. A plain `argmax` would be wrong by 1.7 ms. The UIS7870 A75 is roughly 3–5× slower per core than the dev machine for this scalar code, so expect analysis to take tens of ms per trial on the car.

---

## 2. Automated matrix sweep and diagnostic export

### 2.1 Test plan: adaptive one-factor-at-a-time

A full factorial (6 backends × 6 presets × 4 usages × 4 buffer/rate × 2 mics) would be about 1,150 configs, roughly 70 min. Instead, each stage varies one factor around the **best-so-far** configuration ("best" = lowest median RT_app with conf ≥ 0.5, 0 xruns, and ≥ 2 of 3 trials accepted). A stage that cannot open a config (e.g. exclusive MMAP refused) logs `OPEN_FAILED` with the error code in about 0.1 s and moves on.

Baseline B0: AAudio, PERFORMANCE_MODE_LOW_LATENCY, SHARED, MMAP=auto, built-in mic, preset VOICE_RECOGNITION, usage MEDIA, 48000 Hz, mono in / stereo out, float, bufferSize = 2 × burst, **Mode B dual callback** (Mode A full duplex as a stage-F variant).

| Stage | Configs (id: change vs best-so-far) | Count | Why |
|---|---|---|---|
| A Backend | A1 AAudio LL shared · A2 AAudio LL **exclusive** · A3 AAudio LL, MMAP **NEVER** (legacy) · A4 AAudio perf **NONE** (deep buffer; reference worst) · A5 **OpenSL ES** (Oboe, forced) · A6 **Java** AudioTrack(LOW_LATENCY)+AudioRecord | 6 | Which framework path is fast on this HAL; MMAP availability |
| B Input preset | VOICE_RECOGNITION · **VOICE_PERFORMANCE** · UNPROCESSED · GENERIC(MIC) · CAMCORDER · VOICE_COMMUNICATION *(negative control: AEC, possible car "phone mode")* | 6 (−1 dup) | Input effect chains and routing differ per preset |
| C Output usage | MEDIA · GAME · ASSISTANCE_NAVIGATION_GUIDANCE · ASSISTANCE_SONIFICATION | 4 (−1 dup) | Car HALs/DSPs route usages to different mixer channels (nav-mix path may skip processing) |
| D Buffers / rate | buffer = 1 × burst · 4 × burst · sample rate 44100 · rate = `PROPERTY_OUTPUT_SAMPLE_RATE` if ≠ 48000 | 3–4 | Underrun headroom vs latency; resampler penalty |
| E Devices (only if present) | USB mic in + car out · built-in in + USB out · USB in + USB out | 0–3 | **Triangulation** (§1.9) |
| F Mode / stability | best config in **Mode A full duplex** · best config **re-opened 3×** (1 trial each) | 2 (+2 opens) | RT_loop identity check; per-open latency variance ("re-roll" behaviour) |
| G Manual DSP steps *(prompted, optional)* | "Zero TA / Surround / EQ / Loudness via `com.syu.ms.sound`, re-test best" · "restore" | 1 | AK7739 processing cost |

**Timing:** open ≈ 0.4 s, warm-up and level 0.3 s, background 0.2 s, trial 1 ≈ 1.35 s, trials 2–3 ≈ 0.75 s each, close 0.05 s. That is ≈ **3.8 s per config**; 20–22 configs ≈ **75–85 s**.
- **Quick sweep** (A1, A2, A3, A6, B best two, C GAME): 8 configs ≈ 30 s.

Between configs, keep the mic stream *closed* for at least 50 ms so routing changes apply. Re-query `AudioManager.getDevices()` if a USB device appears or disappears mid-sweep (abort the stage cleanly).

**DSP manual step (G):**
- Use the existing `SyuDspClient` (`com.syu.ipc.IRemoteModule`, bound to `com.syu.ms` / `app.ModuleService` through action `com.syu.ms.sound`) to **snapshot all tracked U-codes**.
- Apply the "measurement-neutral" profile, i.e. TA = 0 on all channels, surround/sound field off, EQ flat, loudness off. Exact command IDs and units come from the companion `spec-dudu7.md` research.
- Re-run the best config, then **always restore the snapshot**, including from `onDestroy` and a crash handler.
- The JSON records both TA states, so per-channel TA delays can be checked against measured secondary-peak spacing.

### 2.2 Per-config result fields
`median_rt_app_ms, median_rt_loop_ms (Mode A), iqr_ms, stddev_ms, trials[] (each: rt_app_ms, rt_hw_ms, first_arrival vs max, conf, pnr, uniq, rho, snr, reason), conf_median, L_out_rep_ms, L_in_rep_ms, U_ms, air_ms, SW_excess_ms, loop_pred_ms (with L_ring = burst for full-duplex), requested{...} vs actual{sample_rate, burst_in/out, buffer_size, capacity, perf_mode, sharing, mmap_in/out, preset, usage, format, channels, device ids + names}, xruns_in/out (delta during trials), callback stats (period mean/max, duration max), timestamps_valid + source, drift_ppm, open_ms, error`.

### 2.3 Export: JSON + human summary

Write both files:
- with `MediaStore.Downloads` (API 29+, no permission needed) to `Download/dudu_karaoke_results_<yyyyMMdd_HHmmss>.json` and `…_summary.txt`. They appear at `/sdcard/Download/…` for `adb pull` and in the Files app.
- a mirror copy in `getExternalFilesDir("results")` (`/sdcard/Android/data/<pkg>/files/results/`, adb-pullable).

Also print a one-line summary per config to logcat under tag `DUDU_RESULT`, so `adb logcat -s DUDU_RESULT` works even if file export fails. A **Share** button uses a FileProvider and `ACTION_SEND` (e.g. to Telegram or e-mail from the car). An optional QR code of the deflated summary (≤ 2.5 kB) lets a phone camera grab results in the car without a laptop.

```json
{
  "schema": "dudu-karaoke-results/1",
  "app": {"version": "0.3.0", "build": 12, "abi": "arm64-v8a"},
  "device": {"manufacturer": "...", "model": "...", "board": "ums9620", "android": "13", "sdk": 33,
             "fingerprint": "...", "uptime_s": 1234},
  "session": {"started": "2026-12-16T18:04:11+01:00", "operator_notes": "engine idling, HVAC low",
              "speaker_mic_distance_m": 1.0, "cabin_temp_c": 22, "car_volume_note": "vol 18/40"},
  "signal": {"type": "ess", "f1": 300, "f2": 7000, "T_ms": 250, "band": [400, 6000],
             "pre_roll_ms": 200, "search_ms": [0, 1000], "trials_per_config": 3},
  "dsp_state": {"before": {"U": {"...": "raw snapshot"}}, "during_G": {"...": "..."}, "restored": true},
  "configs": [
    {
      "id": "A1", "stage": "A", "label": "AAudio LL shared",
      "requested": {"api": "aaudio", "perf": "low_latency", "sharing": "shared", "mmap_policy": "auto",
                    "in_device": "builtin", "preset": "voice_recognition", "usage": "media",
                    "sample_rate": 48000, "buffer_bursts": 2, "mode": "dual_callback"},
      "actual": {"sample_rate_in": 48000, "sample_rate_out": 48000, "burst_in": 960, "burst_out": 960,
                 "buffer_out": 1920, "capacity_out": 3840, "perf_in": "low_latency", "perf_out": "none",
                 "sharing_in": "shared", "sharing_out": "shared", "mmap_in": false, "mmap_out": false,
                 "in_device": {"id": 18, "type": "TYPE_BUILTIN_MIC", "name": "..."},
                 "out_device": {"id": 2, "type": "TYPE_BUILTIN_SPEAKER", "name": "..."},
                 "open_ms": 312},
      "timestamps": {"valid": true, "source_in": "server", "source_out": "hal", "fit_resid_ms": 0.08,
                     "drift_ppm": 3.1},
      "trials": [
        {"n": 1, "rt_app_ms": 251.42, "rt_hw_ms": 171.3, "first_arrival_ms": 251.42, "max_peak_ms": 253.10,
         "conf": 0.93, "pnr_db": 38.2, "uniq_db": 19.4, "rho": 0.41, "snr_db": 27.5, "clipped": 0.0,
         "xruns": 0, "reason": "OK",
         "secondary": [[1.68, -0.0], [3.1, -4.9], [6.4, -8.1]]}
      ],
      "summary": {"median_rt_app_ms": 251.4, "iqr_ms": 0.21, "stddev_ms": 0.15, "conf_median": 0.93,
                  "L_out_rep_ms": 52.1, "L_in_rep_ms": 28.0, "air_ms": 2.9, "U_ms": 168.4,
                  "SW_excess_ms": 40.1, "loop_pred_ms": 271.4, "verdict": "HARDWARE_PATH_DOMINATES"}
    }
  ],
  "triangulation": {"delta_in_builtin_minus_usb_ms": null, "delta_out_car_minus_usb_ms": null},
  "best": {"id": "B2", "median_rt_app_ms": 0.0, "loop_pred_ms": 0.0},
  "static_diagnostics": {"...": "see §2.4 (embedded verbatim)"},
  "warnings": ["FEATURE_AUDIO_LOW_LATENCY=false", "input timestamps are server-side (HAL lacks capture position)"]
}
```

Human summary (`…_summary.txt`), sized to fit on one screen:
```
DUDU7 latency sweep 2026-12-16 18:04  (22 configs, 81 s)  dist=1.0 m
BEST: B2 AAudio LL excl  VOICE_PERFORMANCE/GAME 48k b=2  RT 38.6 ms (±0.2)  loop≈43 ms  conf .91
                           RT_app  ±IQR  conf  Lout  Lin   U     mmap  xr  verdict
A1 AAudio LL shared         251.4  0.2   .93   52.1  28.0  168.4  -/-   0   HW
A3 AAudio legacy            ...
Triangulation: L_in(builtin) − L_in(USB) = +151.2 ms  → the input path (built-in mic) holds most of the delay
Verdict: U ≥ 40 ms on built-in mic paths → software-only karaoke NOT feasible with built-in mic; USB mic path RT 61 ms
```

### 2.4 Static audio hardware diagnostics (dump spec)

Run it on open, and before and after each sweep. Every item goes into the JSON, with `"error"` strings on failure (never crash).

1. **AudioManager devices:** for each `getDevices(GET_DEVICES_ALL)` entry, record `id`, `type` (with symbolic name), `productName`, `address` (API 28), `isSource/isSink`, `sampleRates[]`, `channelCounts[]`, `channelMasks[]`, `channelIndexMasks[]`, `encodings[]`, plus `getAudioProfiles()` and `getAudioDescriptors()` (API 31). An empty `sampleRates` array means "any".
2. **Routing per usage (API 33):** `getAudioDevicesForAttributes(AudioAttributes(usage=MEDIA|GAME|NAV_GUIDANCE|VOICE_COMMUNICATION|ASSISTANCE_SONIFICATION))`. This shows whether usages land on different sinks (head units often expose several buses).
3. **Microphones:** `getMicrophones()` (API 28), with `MicrophoneInfo`: description, id, type, address, location, position, orientation, sensitivity, max/min SPL, directionality, frequency response. Also `getActiveMicrophones()` from the live AudioRecord.
4. **Properties:**
   - `getProperty(PROPERTY_OUTPUT_SAMPLE_RATE)`, `PROPERTY_OUTPUT_FRAMES_PER_BUFFER`, `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED`, `PROPERTY_SUPPORT_MIC_NEAR_ULTRASOUND`, `PROPERTY_SUPPORT_SPEAKER_NEAR_ULTRASOUND`
   - `getMode()`, `isMusicActive()`, `isMicrophoneMute()`, `isSpeakerphoneOn()`
   - `getActivePlaybackConfigurations()` / `getActiveRecordingConfigurations()`: who else is playing or recording, and with which attributes. This catches Spotify, or a vendor voice service that holds the mic.
5. **PackageManager features:** `FEATURE_AUDIO_LOW_LATENCY`, `FEATURE_AUDIO_PRO`, `FEATURE_AUDIO_OUTPUT`, `FEATURE_MICROPHONE`, `FEATURE_USB_HOST`, `FEATURE_AUTOMOTIVE`.
6. **AAudio probe:** open and close a LL output and input stream with defaults, and record the actual burst, rate, MMAP, perf mode and sharing (≈ 0.3 s). Read system props via `android.os.SystemProperties` reflection, or `getprop` exec, with the prefixes `aaudio.`, `ro.audio.`, `ro.vendor.audio.`, `persist.vendor.audio.`, `vendor.audio.`, `af.`, `ro.af.`.
7. **USB:** `UsbManager.getDeviceList()`. Per device: VID/PID, manufacturer/product/serial (needs permission), class/subclass/protocol, and each interface (class 1 = Audio; subclass 1 = control, 2 = streaming, 3 = MIDI) with alt settings and endpoints (address, direction, attributes → iso sync type async/adaptive/sync, `maxPacketSize`, `interval`).
   - After `requestPermission`, run `openDevice()` and `getRawDescriptors()`, then make a hex dump and parse class-specific descriptors:
     - UAC1: `AS_GENERAL` and `FORMAT_TYPE_I` (`bNrChannels`, `bSubframeSize`, `bBitResolution`, discrete `tSamFreq[]`)
     - UAC2: `bcdADC = 0x0200`, plus the clock source ID. Sample-rate ranges need a GET RANGE control request (`bmRequestType 0xA1, bRequest 0x02 RANGE, wValue CS_SAM_FREQ_CONTROL<<8, wIndex clockId<<8 | ifaceNum`).
   - Mark it a UAC1 full-speed device (1 ms packets) or UAC2 high-speed (125 µs).
8. **ALSA visibility:** `File("/dev/snd").list()` readability and `canRead()` on each node; `/proc/asound/cards`, `/proc/asound/pcm`, `/proc/asound/card*/pcm*/sub0/hw_params` (read while a stream is active: `period_size` and `buffer_size` give the ALSA buffer latency directly). Expect SELinux denials for `untrusted_app`; record them as `"denied"`. The same files *are* usually readable through `adb shell`, so the UI offers a copyable command block:
   ```
   adb shell dumpsys media.audio_flinger      > af.txt   # run WHILE the app streams: thread latency, HAL/normal frame count, FAST track flags
   adb shell dumpsys media.audio_policy       > ap.txt   # routing, outputs/inputs, profiles
   adb shell dumpsys media.aaudio             > aa.txt
   adb shell cat /proc/asound/cards /proc/asound/pcm
   adb shell 'for f in /proc/asound/card*/pcm*/sub0/hw_params; do echo $f; cat $f; done'
   adb shell cat /vendor/etc/audio_policy_configuration.xml > apc.xml
   adb shell getprop | grep -iE 'audio|aaudio|af\.' > props.txt
   adb shell pm grant <pkg> android.permission.DUMP   # lets the app embed audio_flinger dumps itself
   ```
9. **AK7739 / `com.syu.ms` status:**
   - Is the package installed (`getPackageInfo("com.syu.ms")`, versionName/Code)? This needs a `<queries><package android:name="com.syu.ms"/></queries>` manifest entry on API 30+.
   - Is the `com.syu.ms.sound` bind OK?
   - **Raw dump of every U-code** the `SyuDspClient` receives (`U=<code> ints=[…]`), with known ones decoded (TA per channel, EQ bands, surround, loudness, volume) per `spec-dudu7.md`.
   - Show "TA spread (max − min)" next to the measured secondary-peak spread, so a cross-check is visible.
   - Buttons: "Open vendor sound settings" (explicit intent if found), "Snapshot", "Apply neutral", "Restore".
10. **Settings:** `Settings.System`/`Global` keys matching `/(audio|sound|mic|dsp|eq|ak|ta_|loud|bt)/i`. Apps targeting API ≥ 31 can't read non-`@Readable` hidden settings, so either build this experimental APK with `targetSdk 30` or ask the user to paste `adb shell settings list system`.
11. **Report actions:** "Copy full report" (clipboard), "Export JSON", "Share".

---

## 3. Zero-added-latency vocal DSP and car feedback safety

### 3.1 Perception thresholds (own voice, live monitoring)

| Mouth→ear loop latency | Perception (singer hearing self through speakers + own direct/bone-conducted voice) | Product behaviour |
|---|---|---|
| < 5 ms | inaudible as delay; comb-filter colouration with the direct voice ("phasey") | ideal |
| 5–12 ms | "thicker" voice, natural room-like; wedge-monitor users rarely object below about 10 ms (Lester & Boley, AES 2007) | green badge |
| 12–20 ms | noticeable doubling/slap for trained singers; most karaoke users fine, especially with reverb | green/yellow |
| 20–30 ms | clearly audible echo; usable with reverb masking and monitor level below the direct voice; hearing-aid own-voice studies find disturbance rising sharply from about 15–20 ms (Stone & Moore) | yellow; "echo-masking reverb" suggested |
| 30–60 ms | distinct slapback; timing drift for many singers | orange; monitor level auto-capped, reverb on |
| 60–120 ms | disruptive; rhythmic singing suffers | red; warn |
| **150–250 ms** | **maximal delayed-auditory-feedback disruption** (classic DAF finding: peak speech disfluency around 200 ms; Lee 1950, Yates 1963 review) | **refuse live monitor by default**; offer "record & playback" or the hardware path |

The DUDU7's current ~250 ms sits right at the worst DAF point. That explains why monitoring feels unusable, not merely late.

### 3.2 Chain (all IIR or memoryless; 0 samples of lookahead; mono, 48 kHz, float)

`in → DC blocker → HPF 90 Hz (Butterworth 2nd order) → Noise gate → EQ (low-mid cut, presence, air shelf) → [dry] ─┬─► Σ → Howl guard (notches + duck/mute) → Limiter + soft clip → Master gain → out (L=R)`
`                                                                                                   └─► Reverb/Slapback (parallel, wet only) ─┘`

- "Zero added latency" means no algorithmic delay: every block's output at sample n depends only on inputs ≤ n.
- IIR filters still have *phase/group delay*. A 90 Hz Butterworth HPF has < 0.5 ms group delay above 300 Hz, and peaking EQs a few hundred µs around their centre frequency. That is negligible and non-cumulative compared with buffers.
- The wet reverb path is *intentionally* delayed, but runs in parallel, so the dry path stays at 0 samples.

Formulas (RBJ Audio EQ Cookbook; `w0 = 2π f0/fs`, `α = sin w0 / (2Q)`, `A = 10^(G/40)`):
- **DC blocker:** `y[n] = x[n] − x[n−1] + R·y[n−1]`, R = 0.995 → fc ≈ (1−R)·fs/2π ≈ 38 Hz.
- **HPF** (Q = 0.7071): `b = [(1+cos)/2, −(1+cos), (1+cos)/2]`, `a = [1+α, −2cos, 1−α]`. Range 60–150 Hz, default 90 Hz (engine and road rumble).
- **Peaking:** `b = [1+αA, −2cos, 1−αA]`, `a = [1+α/A, −2cos, 1−α/A]`.
  - Low-mid "mud" cut: 250 Hz, −3 dB, Q 1.0
  - Presence: 3.2 kHz, +3 dB, Q 0.9
- **High shelf** (S = 1, `α = sin w0/2·√2`): `b0 = A[(A+1)+(A−1)c+2√Aα]`, `b1 = −2A[(A−1)+(A+1)c]`, `b2 = A[(A+1)+(A−1)c−2√Aα]`, `a0 = (A+1)−(A−1)c+2√Aα`, `a1 = 2[(A−1)−(A+1)c]`, `a2 = (A+1)−(A−1)c−2√Aα`. Air: 10 kHz, +2 dB.
- **Notch** (howl guard): `b = [1, −2cos, 1]`, `a = [1+α, −2cos, 1−α]`. Use peaking with G = −12…−18 dB and Q = 12–25 for gentler cuts.

**Noise gate** (envelope follower + hysteresis + hold + smooth gain):
- Detector: peak follower with 1 ms attack and 60 ms release on the HPF'd signal.
- Open when env > `T_open` (default −42 dBFS). Close only when env < `T_close = T_open − 6 dB` *and* the hold time (120 ms) has expired.
- Gain smoothing: 2 ms opening, 80 ms closing, to a floor of `range` = −30 dB rather than −∞ (less choppy, keeps breaths natural).
- Between lines the gate is the main protection against cabin hiss and slow feedback build-up.

**Reverb (parallel):** mono Freeverb (Jezar, public domain).
- 8 lowpass-feedback combs, delays {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617} × fs/44100.
- 4 series allpasses {556, 441, 341, 225} × fs/44100, allpass g = 0.5.
- Comb feedback = 0.70 + 0.28·room, damping 0.2–0.5.
- Wet path: pre-delay 15 ms, HPF 200 Hz, LPF 6 kHz (keeps the car from booming and reduces howl risk). Wet default −14 dB.
- **Slapback alternative:** single delay 80–110 ms, feedback ≤ 0.15, LPF 3 kHz. At 30–60 ms monitor latency, a slapback *disguises* the latency as an intentional effect.

**Limiter:** feed-forward, no lookahead, instantaneous attack.
- `env = max(|x|, env·relCoef)` with 80 ms release; `g = env > thr ? thr/env : 1`; `y = x·g`.
- Instant attack guarantees |y| ≤ thr at the cost of slight distortion on transients.
- Then a soft clipper `y = c·tanh(y/c)` with ceiling c = −1 dBFS (0.891). Default threshold −6 dBFS.

### 3.3 Automatic feedback / howl guard

Two detectors at different speeds plus a three-stage response.

**(a) In-callback runaway/tonality detector (cheap, about 10 ops per sample):**
- Track output fast RMS (τ = 10 ms), peak (instant attack, 50 ms release) and **crest factor** `CF_dB = 20·log10(peak/RMS)`.
- Voice runs about 9–15 dB. A sustained near-pure sine (howl) is about 3 dB.
- **Howl suspected** when `CF_dB < 5 dB` *and* RMS > −30 dBFS, continuously for **150 ms**. Response: duck −12 dB.
- **Runaway** when either:
  - RMS rose > 12 dB above its 2 s average *and* stays > −12 dBFS for 250 ms, or
  - CF < 5 dB holds for 400 ms.
  - Response: **hard mute** (20 ms ramp), set `muted=true`, raise the UI banner. **Only a one-tap reset unmutes**, and it ramps back over 500 ms at −6 dB master.

**(b) Spectral detector on a low-priority thread** (FFT 2048 @ 48 kHz, hop 512 ≈ 10.7 ms, Hann; input = lock-free copy of the output). Features after van Waterschoot & Moonen, "Fifty years of acoustic feedback control" (Proc. IEEE 2011). For each spectral peak bin k (top 5 local maxima, 200 Hz–8 kHz):
- **PAPR** (peak to average power of the frame) > 10 dB
- **PHPR** (peak to harmonic: power at 2f and 3f relative to f) > 10 dB. Voices have harmonics; howl usually doesn't.
- **PNPR** (peak to neighbour bins at ±2–4 bins) > 15 dB
- **IPMP** persistence: the same bin ±1 is a peak in ≥ 12 of the last 16 frames (≈ 170 ms)
- *or* **IMSD**: magnitude rising consistently over the last 8 frames (growth > 0.5 dB/frame)

If all hold, the frequency is a howl candidate:
- Install an **adaptive notch** (peaking −15 dB, Q 18; one of 6 slots, coefficients swapped at a buffer boundary through an atomic flag; parabolic peak interpolation for frequency accuracy).
- If the candidate persists 300 ms after notching, deepen to −24 dB and duck master −6 dB.
- Notches release after 30 s without re-trigger, in 3 dB steps.

Loop growth rate is `G_excess_dB / loop_latency`. At 20 ms loop latency, 1 dB of excess gain grows at 50 dB/s, so the 150 ms in-callback detector matters more than the FFT detector. At 250 ms latency, howl builds slowly (4 dB/s) but the echo is unusable anyway.

**"Ring-out" wizard (optional, 15 s):** mic in place, music off. Ramp monitor gain +1 dB every 0.5 s until (b) flags a candidate. Store the notch frequencies, then set the max monitor gain to (trigger gain − 6 dB). This is the classic live-sound procedure and gives the car a measured 6 dB feedback margin.

Car-specific rules:
- Mono output to both front channels.
- Remind the user to keep the mic away from the door speakers and the dash tweeter.
- Do not use VOICE_COMMUNICATION (AEC would fight the monitor and may flip the head unit into call mode).

### 3.4 Reference C++ for the vocal chain (lock-free, allocation-free per sample)

```cpp
// ===== vocal_dsp.h — portable C++17 =====
#pragma once
#include <atomic>
#include <cmath>
#include <vector>

namespace vox {
static constexpr double kPi = 3.14159265358979323846;

struct Biquad {                 // transposed direct form II
    float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0;
    inline float process(float x) {
        const float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
    void set(double B0, double B1, double B2, double A0, double A1, double A2) {
        b0 = float(B0 / A0); b1 = float(B1 / A0); b2 = float(B2 / A0); a1 = float(A1 / A0); a2 = float(A2 / A0);
    }
    void highpass(double fs, double f0, double Q = 0.70710678) {
        const double w = 2 * kPi * f0 / fs, c = std::cos(w), al = std::sin(w) / (2 * Q);
        set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
    }
    void lowpass(double fs, double f0, double Q = 0.70710678) {
        const double w = 2 * kPi * f0 / fs, c = std::cos(w), al = std::sin(w) / (2 * Q);
        set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
    }
    void peaking(double fs, double f0, double gainDb, double Q) {
        const double A = std::pow(10.0, gainDb / 40), w = 2 * kPi * f0 / fs, c = std::cos(w), al = std::sin(w) / (2 * Q);
        set(1 + al * A, -2 * c, 1 - al * A, 1 + al / A, -2 * c, 1 - al / A);
    }
    void highShelf(double fs, double f0, double gainDb) {
        const double A = std::pow(10.0, gainDb / 40), w = 2 * kPi * f0 / fs, c = std::cos(w);
        const double al = std::sin(w) / 2 * std::sqrt(2.0), sA = 2 * std::sqrt(A) * al;
        set(A * ((A + 1) + (A - 1) * c + sA), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - sA),
            (A + 1) - (A - 1) * c + sA, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - sA);
    }
};

struct DcBlocker {
    float R = 0.995f, x1 = 0, y1 = 0;
    inline float process(float x) { const float y = x - x1 + R * y1; x1 = x; y1 = y; return y; }
};

inline float coefForMs(double ms, double fs) { return float(std::exp(-1.0 / (ms * 1e-3 * fs))); }
inline float dbToLin(double db) { return float(std::pow(10.0, db / 20.0)); }

struct NoiseGate {
    float openThr = dbToLin(-42), closeThr = dbToLin(-48), floorGain = dbToLin(-30);
    float atk = 0, rel = 0, gOpen = 0, gClose = 0, env = 0, g = 1;
    int holdSamples = 0, holdLeft = 0; bool open = false;
    void prepare(double fs) {
        atk = coefForMs(1, fs); rel = coefForMs(60, fs);
        gOpen = coefForMs(2, fs); gClose = coefForMs(80, fs); holdSamples = int(0.12 * fs);
    }
    inline float process(float x) {
        const float a = std::fabs(x);
        env = a > env ? atk * env + (1 - atk) * a : rel * env + (1 - rel) * a;
        if (env > openThr) { open = true; holdLeft = holdSamples; }
        else if (env < closeThr) { if (holdLeft > 0) --holdLeft; else open = false; }
        else if (open) holdLeft = holdSamples;                    // hysteresis band keeps it open
        const float target = open ? 1.0f : floorGain;
        const float k = target > g ? gOpen : gClose;
        g = k * g + (1 - k) * target;
        return x * g;
    }
};

// Mono Freeverb-style reverb (wet only; runs in parallel to the dry path)
struct Comb {
    std::vector<float> buf; int idx = 0; float fb = 0.84f, damp = 0.2f, lp = 0;
    inline float process(float x) {
        const float y = buf[idx];
        lp = y * (1 - damp) + lp * damp;
        buf[idx] = x + lp * fb;
        if (++idx >= int(buf.size())) idx = 0;
        return y;
    }
};
struct Allpass {
    std::vector<float> buf; int idx = 0;
    inline float process(float x) {
        const float b = buf[idx], y = -x + b;
        buf[idx] = x + b * 0.5f;
        if (++idx >= int(buf.size())) idx = 0;
        return y;
    }
};
struct Reverb {
    Comb c[8]; Allpass ap[4]; std::vector<float> pre; int preIdx = 0; Biquad hp, lp; float wet = dbToLin(-14);
    void prepare(double fs, double room = 0.5, double damp = 0.35, double preDelayMs = 15) {
        const int cl[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617}, al[4] = {556, 441, 341, 225};
        for (int i = 0; i < 8; ++i) { c[i].buf.assign(size_t(cl[i] * fs / 44100.0), 0.f); c[i].fb = float(0.70 + 0.28 * room); c[i].damp = float(damp); }
        for (int i = 0; i < 4; ++i) ap[i].buf.assign(size_t(al[i] * fs / 44100.0), 0.f);
        pre.assign(size_t(std::max(1.0, preDelayMs * 1e-3 * fs)), 0.f);
        hp.highpass(fs, 200); lp.lowpass(fs, 6000);
    }
    inline float process(float x) {
        const float d = pre[preIdx]; pre[preIdx] = x; if (++preIdx >= int(pre.size())) preIdx = 0;
        const float in = lp.process(hp.process(d)) * 0.015f;
        float s = 0; for (auto& cb : c) s += cb.process(in);
        for (auto& a : ap) s = a.process(s);
        return s * wet;
    }
};

// Time-domain howl / runaway detector (crest factor + RMS jump), sample-accurate, ~10 ops/sample
struct HowlGuard {
    float rmsCoef = 0, slowCoef = 0, pkRel = 0, ms2 = 0, slow2 = 0, pk = 0;
    int susHowl = 0, susRun = 0, howlN = 0, runN = 0, cfRunN = 0;
    bool howling = false;
    std::atomic<bool> muteLatched{false};
    float duck = 1, duckTarget = 1, duckCoef = 0;
    void prepare(double fs) {
        rmsCoef = coefForMs(10, fs); slowCoef = coefForMs(2000, fs); pkRel = coefForMs(50, fs);
        howlN = int(0.15 * fs); runN = int(0.25 * fs); cfRunN = int(0.40 * fs); duckCoef = coefForMs(20, fs);
    }
    inline float process(float x) {
        const float x2 = x * x;
        ms2 = rmsCoef * ms2 + (1 - rmsCoef) * x2;
        slow2 = slowCoef * slow2 + (1 - slowCoef) * x2;
        const float a = std::fabs(x); pk = a > pk ? a : pk * pkRel;
        const float rms = std::sqrt(ms2) + 1e-9f;
        const float cfDb = 20.f * std::log10(pk / rms + 1e-9f);
        const bool tonal = cfDb < 5.f && rms > dbToLin(-30);
        susHowl = tonal ? susHowl + 1 : 0;
        const bool jump = ms2 > 15.85f * slow2 && rms > dbToLin(-12);       // +12 dB over 2 s mean
        susRun = jump ? susRun + 1 : 0;
        howling = susHowl > howlN;
        if (susRun > runN || susHowl > cfRunN) muteLatched.store(true, std::memory_order_relaxed);
        duckTarget = muteLatched.load(std::memory_order_relaxed) ? 0.f : (howling ? dbToLin(-12) : 1.f);
        duck = duckCoef * duck + (1 - duckCoef) * duckTarget;
        return x * duck;
    }
    void reset() { muteLatched.store(false); susHowl = susRun = 0; }   // UI one-tap reset (then ramp master)
};

struct Limiter {
    float thr = dbToLin(-6), ceiling = dbToLin(-1), env = 0, rel = 0;
    void prepare(double fs) { rel = coefForMs(80, fs); }
    inline float process(float x) {
        const float a = std::fabs(x);
        env = a > env ? a : env * rel;                    // instant attack, no lookahead
        const float g = env > thr ? thr / env : 1.f;
        return ceiling * std::tanh(x * g / ceiling);      // soft clip at ceiling
    }
};

struct VocalChain {
    DcBlocker dc; Biquad hpf, eqLow, eqPres, eqAir; NoiseGate gate; Reverb rev; HowlGuard howl; Limiter limiter;
    Biquad notch[6]; std::atomic<int> notchCount{0};
    float inGain = 1, master = 1; bool reverbOn = true;
    void prepare(double fs) {
        hpf.highpass(fs, 90); eqLow.peaking(fs, 250, -3, 1.0); eqPres.peaking(fs, 3200, 3, 0.9); eqAir.highShelf(fs, 10000, 2);
        gate.prepare(fs); rev.prepare(fs); howl.prepare(fs); limiter.prepare(fs);
    }
    bool muted() const { return howl.muteLatched.load(); }
    inline float process(float x) {
        float d = gate.process(hpf.process(dc.process(x * inGain)));
        d = eqAir.process(eqPres.process(eqLow.process(d)));
        float y = d + (reverbOn ? rev.process(d) : 0.f);          // dry path: 0 samples delay
        const int nn = notchCount.load(std::memory_order_acquire);
        for (int i = 0; i < nn; ++i) y = notch[i].process(y);
        return limiter.process(howl.process(y) * master);
    }
};
} // namespace vox
```

Thread and parameter rules:
- The UI writes target parameters into `std::atomic<float>`. The audio thread recomputes biquad coefficients **at most once per buffer** when a "dirty" counter changes, and smooths gains with a one-pole of about 20 ms to avoid zipper noise.
- Notch slots are filled by the spectral thread into a *shadow* array, then published with `notchCount` (release/acquire).
- No allocation, no locks and no logging in the callback.
- CPU: well under 2% of one core at 48 kHz.

### 3.5 Karaoke engine topology
- **Preferred:** full-duplex single callback (Mode A). Input is read non-blocking inside the output callback, which gives `L_ring = 1 burst`. Drain the input on start. If `n_rx − n_tx` drifts by ≥ 1 burst, drop or duplicate one burst at a zero crossing (log it as a resync).
- **Fallback** (USB in ≠ output device or rate): dual callback with an SPSC ring buffer.
  - Target occupancy = 1 burst + 0.5 ms safety.
  - Adaptive: raise by 0.25 burst on each underrun; decay back slowly after 30 s clean.
  - Drift correction by ±1 sample insert/drop at low-energy points when occupancy leaves the band. A real ASRC is a later improvement.
- **Music-friendly mode:**
  - Do **not** request audio focus, so Spotify/YouTube keep playing.
  - Output usage `GAME` or `MEDIA` (whichever the sweep found faster).
  - Never `MODE_IN_COMMUNICATION`.
  - HPF at 120 Hz.
  - Gate threshold 6 dB higher (the music bleeding into the mic otherwise opens it).
- **Latency gate:** if the last measured loop for the active config is > 80 ms (red), the ON button asks "Latency is 250 ms (it will sound like a delayed echo). Enable anyway?" Default to *Record & Playback* mode instead.

---

## 4. Car-friendly landscape UI (plain Android Views + custom Canvas, no Compose)

### 4.1 Principles
- **Theme:** dark, high contrast.
  - Background `#0B0F14`, panels `#151B23`, text `#E6EDF3`, secondary `#8B98A5`
  - Accent cyan `#00C2FF`, OK `#30D158`, warn `#FFB020`, danger `#FF453A`
  - Never use colour alone: every state also has a word or icon.
- **Targets:** ≥ 72 dp touch targets (≥ 96 dp for primary actions), 16 dp gaps, no swipe-only gestures.
- **Type:** values ≥ 28 sp, labels ≥ 18 sp, big latency badge 56–72 sp. Monospace digits (`fontFeatureSettings="tnum"`) so numbers don't jitter.
- **Layout:** landscape only (`screenOrientation="sensorLandscape"`). Layout in dp with `ConstraintLayout`/`LinearLayout` weights; no fixed pixels, so it adapts to the actual DUDU7 resolution.
- **Global header (every tab):** app state, active engine, live latency badge, and a **PANIC MUTE** button that is *always* visible in the top-right (red, 96 dp). Panic sets master = 0 within 1 buffer, stops reverb tails, and latches the howl guard's mute.
- **Navigation:** left **navigation rail** (130 dp wide, 4 big icon+label buttons). This uses the wide screen better than a top tab bar and is reachable from the driver/passenger side.
- **Rendering:** custom Views draw from a native snapshot. One JNI call per frame (`Choreographer.FrameCallback`, capped at 30 fps) fills a preallocated `float[]` with meters, telemetry and state, so the UI never blocks audio. Stop the meter refresh when the tab is hidden.
- **Driver-safety note:** show "Passenger use / when parked" on first launch. No text entry is required to use karaoke.

### 4.2 Tab 1: Karaoke Live
```
┌────────┬───────────────────────────────────────────────────────────────────────────────────────┐
│  🎤    │ KARAOKE ● ON   AAudio·Excl·VOICE_PERF·GAME·48k·b2      [ 38 ms  ●YELLOW ]   [ PANIC ] │
│ LIVE   ├──────────────────────────────┬──────────────────────────────┬────────────────────────┤
│        │                              │  IN  ▮▮▮▮▮▮▮▯▯▯ −18 dB        │  Mic gain   [–] 12dB [+]│
│  🧪    │      ┌──────────────┐        │  OUT ▮▮▮▮▮▯▯▯▯▯ −22 dB        │  Monitor    ━━━━●━━━━  │
│ ENGINE │      │   ON / OFF   │        │  GATE ● open   HOWL ● ok      │  Reverb     ━━●━━━━━━  │
│        │      │  (200dp ⌀)   │        │  [ Music-friendly: ON ]       │  HPF  90Hz  ━━●━━━━━━  │
│  ⏱    │      └──────────────┘        │  Engine: [Best▼] [USB mic▼]   │  Gate −42  ━━━●━━━━━  │
│LATENCY │   Last test: 38.6 ms ±0.2    │  [ Re-test latency (5 s) ]    │  EQ  Pres +3  Air +2   │
│        │                              │                              │  [ Reset howl guard ]  │
│  🩺    │                              │                              │                        │
│ DIAG   │                              │                              │                        │
└────────┴──────────────────────────────┴──────────────────────────────┴────────────────────────┘
```
- The latency badge shows `loop_pred_ms` for the active config, coloured per §3.1. Tapping it runs a 5 s single test of the current config.
- Sliders are custom `BigSliderView`s (72 dp thumb) with ± step buttons for gloves or bumpy roads.
- **Quick Engine Switcher:** a dropdown of the top 5 sweep results, so a single tap applies them.

### 4.3 Tab 2: Engine Lab
Left half: big segmented selectors.
- Backend [AAudio | OpenSL | Java | USB-direct]
- Input device [Built-in | USB | 3.5 mm | Direct UAC]
- Preset [VR | VOICE_PERF | UNPROC | MIC | CAM | VCOMM]
- Usage [MEDIA | GAME | NAV | SONIF]
- Rate [48k | 44.1k | native]
- Buffer [×1 | ×2 | ×4]
- Sharing [Shared | Exclusive], MMAP [Auto | Never | Always]
- Topology [Full-duplex | Dual]
- AK7739 [Normal | Neutral (TA/EQ/Surround off)]
- **Apply** (re-opens the streams)

Right half: **telemetry table, Requested vs Actual**, mismatches highlighted amber.
```
                   Requested      Actual (in / out)
Sample rate        48000          48000 / 48000
Burst              —              960 / 240   ← burst mismatch = HAL period
Buffer             2×burst        1920 / 480
Perf mode          LOW_LATENCY    LL / NONE   ⚠ FAST denied
Sharing / MMAP     EXCL / auto    SHARED/no / SHARED/no
Device             Built-in       "mic" id18 / "speaker" id2
XRuns              —              0 / 3 (+3 last 10 s)
Reported latency   —              in 28.0 ms / out 52.1 ms (timestamps: server/hal)
Callback period    —              20.0 ms mean, 23.4 max ; duration 0.3 ms max
```

### 4.4 Tab 3: Latency Tester
- **Top bar:** [ ▶ Single test ] [ ▶▶ Quick sweep 30 s ] [ ▶▶▶ Full sweep ≈80 s ] [ ⤓ Export JSON ] [ ⇪ Share ], and distance stepper "spk→mic 1.0 m [−][+]".
- **Left: `CorrelogramView`.**
  - Envelope in dB versus lag (0–1000 ms).
  - Zoomed inset of ±15 ms around the first arrival, with vertical markers **FA** (green) and **MAX** (white). Secondary peaks are labelled with Δms and dB.
  - Below it, an RX waveform strip with the chirp window shaded.
- **Right: `DecompositionBarView`.** A horizontal stacked bar: `Out (reported) | Air | In (reported) | UNACCOUNTED`.
  - The unaccounted segment is red when ≥ 40 ms.
  - Verdict line: "Software-fixable: 40 ms · Hardware/DSP: 168 ms → software alone cannot reach < 30 ms".
- **Bottom: sweep results table** (RecyclerView, 56 dp rows, sortable): `ID | Config | RT ms | ±IQR | conf | Lout | Lin | U | MMAP | XR | verdict`.
  - The best row is pinned and highlighted. Tap a row to show its correlogram; long-press to make it the active karaoke engine.
- **During a sweep:** progress "Stage B · config 9/22 · trial 2/3". A big **Cancel** button cancels cleanly (always restores the DSP snapshot). Prompts for manual steps are full-screen cards with two 120 dp buttons.

### 4.5 Tab 4: Diagnostics
Accordion sections (each header 72 dp, collapsed by default):
1. Summary chips: LOW_LATENCY ✗/✓, PRO ✗/✓, UNPROCESSED ✓/✗, native 48000/960, MMAP policy, USB host ✓
2. Output devices
3. Input devices (+ MicrophoneInfo)
4. Routing per usage
5. USB devices + UAC descriptor parse (hex view toggle)
6. `/dev/snd` and `/proc/asound` readability
7. AK7739 / `com.syu.ms` live U-codes (TA per channel, EQ, surround, loudness), with Snapshot / Neutral / Restore
8. Active playback and recording configs
9. System props
10. adb helper commands (copy button)

Footer: **[Copy full report] [Export JSON] [Share]**.

### 4.6 Code structure (lean)
- `app/` (Java or Kotlin, Views only)
  - `MainActivity` (nav rail + 4 Fragment-free `ViewFlipper` pages)
  - custom views: `VuMeterView`, `BigSliderView`, `SegmentedView`, `CorrelogramView`, `DecompositionBarView`, `ResultsTableAdapter`
  - `Exporter`, `Diagnostics`, `SyuDspClient` (reuse)
- `cpp/`: `engine_aaudio.cpp`, `engine_opensl.cpp` (or Oboe as a prebuilt prefab dependency, which gives AAudio, OpenSL and `AAudioExtensions` MMAP control for free), `latency_dsp.h` (§1.7), `vocal_dsp.h` (§3.4), `sweep.cpp` (state machine), `jni_bridge.cpp` (≈ 15 JNI entry points: open/close/apply config, startTest, getSnapshot(float[]), getResultJson(), setParam(id, value), panic(), resetHowl())
- Java `AudioTrack`/`AudioRecord` engine in Java with a direct `ByteBuffer`/`float[]` handed to the same analyzer through JNI. This lets the analyzer and timestamps be shared across all backends.

---

## 5. What to bring back from the car (Round 2 inputs)
1. `dudu_karaoke_results_*.json` (full sweep with engine idling *and* off, plus the triangulation stage if a USB mic is available).
2. `af.txt`, captured **while** the app's karaoke engine runs on the best config, plus `ap.txt`, `apc.xml`, `props.txt` and the `hw_params` output.
3. The `com.syu.ms` U-code snapshot before and after "neutral", and the RT difference between them.
4. Expected branches:
   - **U ≥ 40 ms on every built-in path, but the USB-mic path is much lower:** build karaoke around a USB mic.
   - **U large on the output side too** (from Δ_out or a high U with a USB mic): only a hardware mix (AUX probe §1.9, AK7739 analog mic input if `com.syu.ms` exposes one, or an external mixer) can meet < 30 ms.
   - **U small and SW large:** iterate on FAST/MMAP/preset/usage and buffer tuning in software.
