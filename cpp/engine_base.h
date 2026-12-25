#pragma once
#include "audio_common.h"
#include "latency_dsp.h"
#include "vocal_dsp.h"
#include <chrono>
#include <mutex>
#include <thread>

namespace kl {

struct SharedEngineState {
    // JNI lifecycle operations hold lifecycleMutex. Trials release it while
    // waiting and must validate the generation before touching the engine again.
    std::mutex lifecycleMutex, trialMutex;
    uint64_t generation = 0;
    EngineConfig cfg{};
    EngineTelemetry tel{};
    std::mutex telMutex{};

    vox::VocalParams vocalParams{};
    vox::VocalChain vocalChain{};
    ChannelMixer inputMixer{};
    ChannelMixer inputMixer2{};

    SpscRing<float> liveRing{65536};
    DriftResampler resampler{};
    SpscRing<float> liveRing2{65536};
    DriftResampler resampler2{};
    TaggedCaptureRing captureRing{262144};

    LockFreeLog<CbStamp, 4096> txCbLog{};
    LockFreeLog<CbStamp, 4096> rxCbLog{};
    LockFreeLog<HwStamp, 512> txHwLog{};
    LockFreeLog<HwStamp, 512> rxHwLog{};

    std::atomic<int64_t> txFrames{0};
    std::atomic<int64_t> rxFrames{0};

    // Chirp injection state
    std::vector<float> chirpBuf;
    std::atomic<bool> testActive{false};
    std::atomic<bool> chirpArmed{false};
    std::atomic<bool> chirpDone{false};
    std::atomic<int32_t> chirpPos{0};
    std::atomic<int64_t> chirpN0{-1};
    std::atomic<int64_t> chirpRxFrameAtN0{-1};
    std::atomic<int32_t> chirpChanMask{3};
    std::atomic<float> chirpGain{0.35f};

    // Live meters & RT-safe atomic error flags (zero string alloc on RT thread!)
    std::atomic<float> inPeak{0.f};
    std::atomic<float> inRms{0.f};
    std::atomic<float> outPeak{0.f};
    std::atomic<float> outRms{0.f};
    std::atomic<float> cbMaxWorkMs{0.f};
    std::atomic<int64_t> usbPktsOk{0};
    std::atomic<int64_t> usbPktsErr{0};
    std::atomic<bool> fullDuplexGlitch{false};
    std::atomic<int32_t> rtErrorCode{0};       // non-zero on AAudio disconnect / USB ENODEV
    std::atomic<int32_t> inputChannelMode{0};  // 0=AUTO, 1=L, 2=R, 3=SUM

    // Extra USB error accounting (RT-safe atomics)
    std::atomic<int64_t> usbOutPktsOk{0};
    std::atomic<int64_t> usbOutPktsErr{0};
    std::atomic<int64_t> usbInUrbErr{0};
    std::atomic<int64_t> usbOutUrbErr{0};
    std::atomic<int64_t> usbSubmitErrIn{0};
    std::atomic<int64_t> usbSubmitErrOut{0};
    // Secondary USB mic meters & counters
    std::atomic<float> in2Peak{0.f};
    std::atomic<float> in2Rms{0.f};
    std::atomic<bool> mic2Active{false};
    std::atomic<int64_t> usb2PktsOk{0};
    std::atomic<int64_t> usb2PktsErr{0};

    // ---- E3 AudioPlaybackCapture stereo music FIFO ----
    // Interleaved int16 L/R. Producer = PlaybackCaptureBridge reader thread (JNI push),
    // consumer = E3 USB OUT fill. Never blocks the vocal path; outlives backend open/close.
    static constexpr int kMusicRingFrames = 4096;     // capacity (85 ms @ 48 kHz)
    static constexpr int kMusicTrimHighFrames = 2400; // > 50 ms backlog -> trim
    static constexpr int kMusicTrimToFrames = 1440;   // trim target (30 ms)
    static constexpr int kMusicPrimeFrames = 480;     // (re)start mixing once 10 ms is buffered
    SpscRing<int16_t> musicRing{size_t(kMusicRingFrames) * 2};
    std::atomic<float> musicGain{1.0f};
    std::atomic<bool> musicClearReq{false};
    std::atomic<int64_t> musicPushedFrames{0};
    std::atomic<int64_t> musicDroppedFrames{0};
    std::atomic<int64_t> musicUnderruns{0};
    std::atomic<int64_t> musicTrims{0};
    bool musicPrimed = false; // consumer-thread only

    // Producer side (single JNI pusher thread). Returns frames accepted.
    inline int pushMusicPcm(const int16_t* interleavedStereo, int frames) {
        if (!interleavedStereo || frames <= 0) return 0;
        const int freeFrames = int(musicRing.availableToWrite() / 2);
        const int n = std::min(frames, freeFrames);
        if (n > 0) musicRing.write(interleavedStereo, size_t(n) * 2);
        musicPushedFrames.fetch_add(n, std::memory_order_relaxed);
        if (n < frames) musicDroppedFrames.fetch_add(frames - n, std::memory_order_relaxed);
        return n;
    }

    // Consumer side (USB OUT thread): pulls up to nFrames stereo float frames into dst (L/R interleaved).
    // Returns frames written; never blocks. Missing frames are left for the caller to treat as silence.
    inline int pullMusicStereo(float* dst, int nFrames) {
        if (musicClearReq.exchange(false, std::memory_order_acq_rel)) {
            musicRing.skip(musicRing.availableToRead());
            musicPrimed = false;
        }
        int avail = int(musicRing.availableToRead() / 2);
        if (avail > kMusicTrimHighFrames) {
            musicRing.skip(size_t(avail - kMusicTrimToFrames) * 2);
            avail = kMusicTrimToFrames;
            musicTrims.fetch_add(1, std::memory_order_relaxed);
        }
        if (!musicPrimed) {
            if (avail < kMusicPrimeFrames) return 0;
            musicPrimed = true;
        }
        const int take = std::min(avail, nFrames);
        int16_t tmp[256];
        int done = 0;
        while (done < take) {
            const int chunk = std::min(take - done, 128);
            musicRing.read(tmp, size_t(chunk) * 2);
            for (int i = 0; i < chunk * 2; ++i) dst[size_t(done) * 2 + size_t(i)] = float(tmp[i]) * (1.0f / 32768.0f);
            done += chunk;
        }
        if (take < nFrames) {
            musicPrimed = false; // underrun: re-prime to avoid chattering on every packet
            musicUnderruns.fetch_add(1, std::memory_order_relaxed);
        }
        return take;
    }

    // ---- Chirp test vs live vocal FIFO (liveRing) ----
    // While a chirp test runs, OUT renders the chirp instead of consuming liveRing, so the IN side
    // must NOT keep filling it (it would overflow to 65,536 frames = 1.37 s and corrupt loop_pred_ms).
    inline bool liveRingPausedForTest() const { return testActive.load(std::memory_order_acquire); }

    // Consumer-side (OUT thread) re-prime after a test: drop whatever arrived and let the resampler
    // re-prime from a clean margin. Only the consumer may move the read index, so this is SPSC-safe.
    inline void resumeLiveAfterTest() {
        liveRing.skip(liveRing.availableToRead());
        resampler.primed = false;
        liveRing2.skip(liveRing2.availableToRead());
        resampler2.primed = false;
    }

    void invalidateTrials() {
        ++generation;
        chirpArmed.store(false, std::memory_order_release);
        testActive.store(false, std::memory_order_release);
    }

    // Caller holds lifecycleMutex. OpenSL has no stream telemetry thread.
    EngineTelemetry telemetrySnapshot() {
        std::lock_guard<std::mutex> lk(telMutex);
        if (cfg.backend == BACKEND_OPENSL && tel.running) {
            const double msPerFrame = 1000.0 / std::max(1, tel.actualRateIn);
            tel.ringFillMs = msPerFrame * liveRing.availableToRead();
            tel.ringMarginMs = msPerFrame * resampler.margin.load(std::memory_order_relaxed);
            tel.cbMaxWorkMs = cbMaxWorkMs.load(std::memory_order_relaxed);
        }
        return tel;
    }

    void resetRuntime(double fsIn, double fsOut, double marginFrames, double inBurstFrames) {
        liveRing.reset();
        resampler.reset(fsIn, fsOut, marginFrames, inBurstFrames);
        captureRing.reset();
        inputMixer.reset();
        txCbLog.reset();
        rxCbLog.reset();
        txHwLog.reset();
        rxHwLog.reset();
        txFrames.store(0, std::memory_order_relaxed);
        rxFrames.store(0, std::memory_order_relaxed);
        testActive.store(false, std::memory_order_relaxed);
        chirpArmed.store(false, std::memory_order_relaxed);
        chirpDone.store(false, std::memory_order_relaxed);
        chirpPos.store(0, std::memory_order_relaxed);
        chirpN0.store(-1, std::memory_order_relaxed);
        chirpRxFrameAtN0.store(-1, std::memory_order_relaxed);
        inPeak.store(0.f, std::memory_order_relaxed);
        inRms.store(0.f, std::memory_order_relaxed);
        outPeak.store(0.f, std::memory_order_relaxed);
        outRms.store(0.f, std::memory_order_relaxed);
        cbMaxWorkMs.store(0.f, std::memory_order_relaxed);
        usbPktsOk.store(0, std::memory_order_relaxed);
        usbPktsErr.store(0, std::memory_order_relaxed);
        fullDuplexGlitch.store(false, std::memory_order_relaxed);
        rtErrorCode.store(0, std::memory_order_relaxed);
        usbOutPktsOk.store(0, std::memory_order_relaxed);
        usbOutPktsErr.store(0, std::memory_order_relaxed);
        usbInUrbErr.store(0, std::memory_order_relaxed);
        usbOutUrbErr.store(0, std::memory_order_relaxed);
        usbSubmitErrIn.store(0, std::memory_order_relaxed);
        usbSubmitErrOut.store(0, std::memory_order_relaxed);
        in2Peak.store(0.f, std::memory_order_relaxed);
        in2Rms.store(0.f, std::memory_order_relaxed);
        mic2Active.store(false, std::memory_order_relaxed);
        usb2PktsOk.store(0, std::memory_order_relaxed);
        usb2PktsErr.store(0, std::memory_order_relaxed);
        liveRing2.reset();
        inputMixer2.reset();
        musicUnderruns.store(0, std::memory_order_relaxed);
        musicTrims.store(0, std::memory_order_relaxed);
        // musicRing itself is NOT reset here (producer may be pushing concurrently); the consumer
        // trims/re-primes it on its own thread. Request a clean start instead:
        musicClearReq.store(true, std::memory_order_release);
        inputChannelMode.store(cfg.inputChannelMode, std::memory_order_relaxed);
        vocalChain.prepare(fsOut > 0.0 ? fsOut : 48000.0);
    }

    void resetMic2Runtime(double fsIn2, double fsOut, double marginFrames2, double in2BurstFrames) {
        liveRing2.reset();
        resampler2.reset(fsIn2, fsOut, marginFrames2, in2BurstFrames);
        inputMixer2.reset();
        in2Peak.store(0.f, std::memory_order_relaxed);
        in2Rms.store(0.f, std::memory_order_relaxed);
        usb2PktsOk.store(0, std::memory_order_relaxed);
        usb2PktsErr.store(0, std::memory_order_relaxed);
        mic2Active.store(true, std::memory_order_relaxed);
    }

    // ---- AFS (automatic feedback suppressor) analysis thread lifecycle ----
    // Called from JNI control threads only (never from the audio thread). stop() wakes and joins the
    // worker immediately; the worker never takes gMutex/telMutex, so this cannot deadlock.
    bool startAfs() { return vocalChain.afs.start(vocalChain.sampleRate()); }
    void stopAfs() { vocalChain.afs.stop(); }

    // "0 notches" or "2 notches: 215Hz(-9dB), 3180Hz(-12dB)" (+ " [AFS off]" when disabled)
    static std::string afsStatusString(const vox::AfsDetector& afs, bool enabled) {
        const int n = afs.activeNotchCount();
        std::string s = std::to_string(n) + (n == 1 ? " notch" : " notches");
        if (n > 0) s += ": " + afs.getActiveNotchesSummary();
        if (!enabled) s += " [AFS off]";
        return s;
    }

    inline void updateInMeters(const float* mono, int n) {
        float pk = 0.f, s2 = 0.f;
        for (int i = 0; i < n; ++i) {
            float a = std::fabs(mono[i]);
            if (a > pk) pk = a;
            s2 += mono[i] * mono[i];
        }
        float prevPk = inPeak.load(std::memory_order_relaxed);
        inPeak.store(std::max(pk, prevPk * 0.85f), std::memory_order_relaxed);
        inRms.store(std::sqrt(s2 / std::max(1, n)), std::memory_order_relaxed);
    }

    inline void updateIn2Meters(const float* mono, int n) {
        float pk = 0.f, s2 = 0.f;
        for (int i = 0; i < n; ++i) {
            float a = std::fabs(mono[i]);
            if (a > pk) pk = a;
            s2 += mono[i] * mono[i];
        }
        float prevPk = in2Peak.load(std::memory_order_relaxed);
        in2Peak.store(std::max(pk, prevPk * 0.85f), std::memory_order_relaxed);
        in2Rms.store(std::sqrt(s2 / std::max(1, n)), std::memory_order_relaxed);
    }

    inline void updateOutMeters(const float* mono, int n) {
        float pk = 0.f, s2 = 0.f;
        for (int i = 0; i < n; ++i) {
            float a = std::fabs(mono[i]);
            if (a > pk) pk = a;
            s2 += mono[i] * mono[i];
        }
        float prevPk = outPeak.load(std::memory_order_relaxed);
        outPeak.store(std::max(pk, prevPk * 0.85f), std::memory_order_relaxed);
        outRms.store(std::sqrt(s2 / std::max(1, n)), std::memory_order_relaxed);
    }

    inline void renderChirpMono(float* dst, int nFrames, int64_t txFirstFrame, int64_t rxFirstFrameForLoop) {
        std::memset(dst, 0, sizeof(float) * size_t(nFrames));
        if (!chirpArmed.load(std::memory_order_acquire)) return;
        const int total = int(chirpBuf.size());
        int pos = chirpPos.load(std::memory_order_relaxed);
        if (pos >= total) {
            chirpArmed.store(false, std::memory_order_release);
            chirpDone.store(true, std::memory_order_release);
            return;
        }
        if (pos == 0) {
            chirpN0.store(txFirstFrame, std::memory_order_release);
            chirpRxFrameAtN0.store(rxFirstFrameForLoop, std::memory_order_release);
        }
        const float g = chirpGain.load(std::memory_order_relaxed);
        const int take = std::min(nFrames, total - pos);
        for (int i = 0; i < take; ++i) {
            dst[i] = chirpBuf[size_t(pos + i)] * g;
        }
        pos += take;
        chirpPos.store(pos, std::memory_order_relaxed);
        if (pos >= total) {
            chirpArmed.store(false, std::memory_order_release);
            chirpDone.store(true, std::memory_order_release);
        }
    }
};

class IAudioBackend {
public:
    virtual ~IAudioBackend() = default;
    virtual bool open(const EngineConfig& cfg, SharedEngineState& st) = 0;
    virtual bool start() = 0;
    virtual void stop() = 0;
    virtual void close() = 0;
protected:
    virtual void pollTelemetry(SharedEngineState& st) {}
};

inline std::string telemetryToJson(const EngineTelemetry& t, const EngineConfig& req, int32_t rtErr) {
    std::ostringstream o;
    o.precision(3);
    o << std::fixed;
    o << "{";
    o << "\"open\":" << (t.open ? "true" : "false") << ",";
    o << "\"running\":" << (t.running ? "true" : "false") << ",";
    o << "\"backend\":\"" << jsonEscape(t.backendName) << "\",";
    o << "\"error\":\"" << jsonEscape(t.errorMsg) << "\",";
    o << "\"rt_error_code\":" << rtErr << ",";
    o << "\"open_ms\":" << t.openMs << ",";
    o << "\"requested\":{";
    o << "\"backend\":" << req.backend << ",\"topology\":" << req.topology
      << ",\"perf\":" << req.perfMode << ",\"sharing\":" << req.sharingMode
      << ",\"mmap_policy\":" << req.mmapPolicy << ",\"preset\":" << req.inputPreset
      << ",\"usage\":" << req.outputUsage << ",\"sample_rate\":" << req.sampleRate
      << ",\"opensl_stream\":" << req.openSlStreamType
      << ",\"format\":" << req.format << ",\"in_ch\":" << req.inChannels
      << ",\"out_ch\":" << req.outChannels << ",\"buffer_bursts\":" << req.bufferBursts
      << ",\"buffer_frames\":" << req.bufferFrames << ",\"exact_bursts\":" << (req.exactBufferBursts ? "true" : "false")
      << ",\"in_device\":" << req.inDeviceId << ",\"out_device\":" << req.outDeviceId;
    o << "},";
    o << "\"actual\":{";
    o << "\"rate_in\":" << t.actualRateIn << ",\"rate_out\":" << t.actualRateOut
      << ",\"burst_in\":" << t.actualBurstIn << ",\"burst_out\":" << t.actualBurstOut
      << ",\"buf_in\":" << t.actualBufIn << ",\"buf_out\":" << t.actualBufOut
      << ",\"cap_in\":" << t.actualCapIn << ",\"cap_out\":" << t.actualCapOut
      << ",\"perf_in\":" << t.actualPerfIn << ",\"perf_out\":" << t.actualPerfOut
      << ",\"sharing_in\":" << t.actualSharingIn << ",\"sharing_out\":" << t.actualSharingOut
      << ",\"format_in\":" << t.actualFormatIn << ",\"format_out\":" << t.actualFormatOut
      << ",\"ch_in\":" << t.actualChIn << ",\"ch_out\":" << t.actualChOut
      << ",\"device_in\":" << t.actualDeviceIn << ",\"device_out\":" << t.actualDeviceOut
      << ",\"preset\":" << t.actualPreset << ",\"usage\":" << t.actualUsage
      << ",\"mmap_in\":" << (t.mmapIn ? "true" : "false")
      << ",\"mmap_out\":" << (t.mmapOut ? "true" : "false")
      << ",\"mmap_api_avail\":" << (t.mmapApiAvailable ? "true" : "false")
      << ",\"adpf_active\":" << (t.adpfActive ? "true" : "false")
      << ",\"usb_speed\":" << t.usbSpeed
      << ",\"usb_period_us\":" << t.usbServicePeriodUs
      << ",\"usb_pkts_per_urb\":" << t.usbPktsPerUrb
      << ",\"usb_num_urbs\":" << t.usbNumUrbs
      << ",\"usb_reap_in_cb\":" << (t.usbReapInCbActual ? "true" : "false");
    o << "},";
    o << "\"runtime\":{";
    o << "\"xruns_in\":" << t.xrunsIn << ",\"xruns_out\":" << t.xrunsOut
      << ",\"usb_pkts_ok\":" << t.usbPacketsOk << ",\"usb_pkts_err\":" << t.usbPacketsErr
      << ",\"usb_out_pkts_ok\":" << t.usbOutPacketsOk << ",\"usb_out_pkts_err\":" << t.usbOutPacketsErr
      << ",\"usb_in_urb_err\":" << t.usbInUrbErr << ",\"usb_out_urb_err\":" << t.usbOutUrbErr
      << ",\"usb_submit_err_in\":" << t.usbSubmitErrIn << ",\"usb_submit_err_out\":" << t.usbSubmitErrOut
      << ",\"usb_poll_reap_errors\":" << t.usbPollReapErrors
      << ",\"live_underruns\":" << t.liveUnderruns
      << ",\"music_fill_ms\":" << t.musicFillMs << ",\"music_underruns\":" << t.musicUnderruns
      << ",\"music_trims\":" << t.musicTrims << ",\"music_dropped\":" << t.musicDroppedFrames
      << ",\"music_pushed\":" << t.musicPushedFrames
      << ",\"rep_in_ms\":" << t.repInMs << ",\"rep_out_ms\":" << t.repOutMs
      << ",\"ring_fill_ms\":" << t.ringFillMs << ",\"ring_margin_ms\":" << t.ringMarginMs
      << ",\"drift_ppm\":" << t.driftPpm
      << ",\"cb_mean_ms\":" << t.cbMeanPeriodMs << ",\"cb_max_ms\":" << t.cbMaxPeriodMs
      << ",\"cb_work_max_ms\":" << t.cbMaxWorkMs
      << ",\"ts_source_in\":\"" << jsonEscape(t.tsSourceIn) << "\""
      << ",\"ts_source_out\":\"" << jsonEscape(t.tsSourceOut) << "\""
      << ",\"mic2_active\":" << (t.mic2Active ? "true" : "false")
      << ",\"rate_in2\":" << t.actualRateIn2
      << ",\"usb2_pkts_ok\":" << t.usb2PacketsOk
      << ",\"usb2_pkts_err\":" << t.usb2PacketsErr
      << ",\"ring2_fill_ms\":" << t.ring2FillMs;
    o << "}}";
    return o.str();
}

struct TrialDecomposition {
    bool isLoopDomain = false;
    double rtAppMs = 0.0;
    double rtLoopMs = -1.0;
    double rtHwMs = -1.0;
    double lOutRepMs = -1.0;
    double lInRepMs = -1.0;
    double airMs = 2.92;
    double uMs = -1.0;
    double swExcessMs = -1.0;
    double loopPredMs = 0.0;
    bool tsValid = false;
    double tsFitResidMs = 0.0;
    double driftPpm = 0.0;
    int xrunDelta = 0;
    std::string verdict = "ESTIMATED";
};

inline std::string computeVerdict(const TrialDecomposition& d, bool ok) {
    if (!ok) return "FAILED";
    if (d.tsValid && d.uMs >= 0.0) {
        if (d.uMs >= 40.0) return "HARDWARE_PATH_DOMINATES";
        if (d.uMs >= 15.0) return "DSP_OR_HAL_OVERHEAD";
        if (d.swExcessMs > 20.0) return "SOFTWARE_FIXABLE";
        return "OPTIMAL";
    }
    if (d.rtAppMs < 25.0) return "USABLE_LOW_LATENCY";
    if (d.rtAppMs < 45.0) return "BORDERLINE_KARAOKE";
    return "HIGH_LATENCY_EST";
}

inline std::string trialResultToJson(const lat::LatencyResult& r, const TrialDecomposition& d) {
    std::ostringstream o;
    o.precision(3);
    o << std::fixed;
    o << "{";
    o << "\"ok\":" << (r.ok ? "true" : "false") << ",";
    o << "\"reason\":\"" << jsonEscape(r.reason) << "\",";
    o << "\"is_loop_domain\":" << (d.isLoopDomain ? "true" : "false") << ",";
    o << "\"rt_app_ms\":" << d.rtAppMs << ",";
    o << "\"rt_loop_ms\":" << d.rtLoopMs << ",";
    o << "\"rt_hw_ms\":" << d.rtHwMs << ",";
    o << "\"first_arrival_ms\":" << r.firstArrivalMs << ",";
    o << "\"max_peak_ms\":" << r.maxPeakMs << ",";
    o << "\"fa_minus_max_ms\":" << r.faMinusMaxMs << ",";
    o << "\"conf\":" << r.confidence << ",";
    o << "\"pnr_db\":" << r.pnrDb << ",";
    o << "\"uniq_db\":" << r.uniquenessDb << ",";
    o << "\"rho\":" << r.rho << ",";
    o << "\"snr_db\":" << r.snrDb << ",";
    o << "\"clipped\":" << r.clippedFraction << ",";
    o << "\"rx_peak_dbfs\":" << r.rxPeakDbfs << ",";
    o << "\"l_out_rep_ms\":" << d.lOutRepMs << ",";
    o << "\"l_in_rep_ms\":" << d.lInRepMs << ",";
    o << "\"air_ms\":" << d.airMs << ",";
    o << "\"u_ms\":" << d.uMs << ",";
    o << "\"sw_excess_ms\":" << d.swExcessMs << ",";
    o << "\"loop_pred_ms\":" << d.loopPredMs << ",";
    o << "\"ts_valid\":" << (d.tsValid ? "true" : "false") << ",";
    o << "\"ts_fit_resid_ms\":" << d.tsFitResidMs << ",";
    o << "\"drift_ppm\":" << d.driftPpm << ",";
    o << "\"xrun_delta\":" << d.xrunDelta << ",";
    o << "\"verdict\":\"" << jsonEscape(d.verdict) << "\",";

    o << "\"secondary\":[";
    for (size_t i = 0; i < r.secondary.size(); ++i) {
        if (i) o << ",";
        o << "[" << r.secondary[i].deltaMs << "," << r.secondary[i].relDb << "]";
    }
    o << "],";

    o << "\"zoom_start_ms\":" << r.zoomStartMs << ",";
    o << "\"zoom_env_db\":[";
    o.precision(1);
    for (size_t i = 0; i < r.zoomEnvDb.size(); ++i) {
        if (i) o << ",";
        o << r.zoomEnvDb[i];
    }
    o << "],";

    o << "\"envelope_db\":[";
    for (size_t i = 0; i < r.envelopeDb.size(); ++i) {
        if (i) o << ",";
        o << r.envelopeDb[i];
    }
    o << "]}";
    return o.str();
}

inline std::string runAcousticTrial(SharedEngineState& st,
                                    int signalType, double distMeters, double cabinTempC,
                                    int chanMask, float txGainDb, double maxLagMs) {
    lat::LatencyResult errRes;
    TrialDecomposition d;
    const double speedOfSound = 331.3 + 0.606 * cabinTempC;
    d.airMs = (distMeters / speedOfSound) * 1000.0;

    std::lock_guard<std::mutex> trial(st.trialMutex);
    std::unique_lock<std::mutex> lifecycle(st.lifecycleMutex);
    const auto generation = st.generation;
    const auto cfg = st.cfg;
    auto waitForAudio = [&](int ms) {
        lifecycle.unlock();
        std::this_thread::sleep_for(std::chrono::milliseconds(ms));
        lifecycle.lock();
        return st.generation == generation;
    };
    auto canceled = [&] {
        errRes.reason = "ENGINE_CHANGED";
        d.verdict = "FAILED";
        return trialResultToJson(errRes, d);
    };
    // Capture live occupancy before the chirp pauses the FIFO.
    EngineTelemetry snapTel = st.telemetrySnapshot();
    const double preTestRingFillMs = snapTel.ringFillMs;
    if (!snapTel.running || snapTel.actualRateOut <= 0 || snapTel.actualRateIn <= 0) {
        errRes.reason = "ENGINE_NOT_RUNNING";
        d.verdict = "FAILED";
        return trialResultToJson(errRes, d);
    }

    const double fsOut = double(snapTel.actualRateOut);
    const double fsIn = double(snapTel.actualRateIn);
    const double sweepT = (signalType == SIG_CLICK_TRAIN) ? 0.004
                        : ((signalType == SIG_GATED_NOISE) ? 0.30 : 0.25);
    const float txLin = std::min(0.85f, vox::dbToLin(txGainDb));

    std::vector<float> txSig, rxRef;
    if (signalType == SIG_GATED_NOISE) {
        txSig = lat::makeGatedNoise(fsOut, 0.30, 1.0f);
        if (snapTel.actualRateIn == snapTel.actualRateOut) {
            rxRef = txSig;
        } else {
            // Linearly resample txSig from fsOut -> fsIn so gated noise stays waveform-aligned!
            const size_t nIn = size_t(std::lround(double(txSig.size()) * fsIn / fsOut));
            rxRef.resize(nIn, 0.f);
            const double step = fsOut / fsIn;
            for (size_t i = 0; i < nIn; ++i) {
                double p = double(i) * step;
                size_t k = size_t(p);
                float frac = float(p - double(k));
                float a = (k < txSig.size()) ? txSig[k] : 0.f;
                float b = (k + 1 < txSig.size()) ? txSig[k + 1] : a;
                rxRef[i] = a + frac * (b - a);
            }
        }
    } else if (signalType == SIG_CLICK_TRAIN) {
        txSig = lat::makeClickPulse(fsOut, 1.0f);
        rxRef = lat::makeClickPulse(fsIn, 1.0f);
    } else {
        txSig = lat::makeLogSweep(fsOut, 300.0, 7000.0, 0.25, 10.0, 1.0f);
        rxRef = lat::makeLogSweep(fsIn, 300.0, 7000.0, 0.25, 10.0, 1.0f);
    }

    const int preRollMs = 200;
    const int tailMs = 150;
    const int preRollIn = int(std::lround(preRollMs * 1e-3 * fsIn));

    st.testActive.store(true, std::memory_order_release);
    st.chirpBuf = txSig;
    st.chirpPos.store(0, std::memory_order_relaxed);
    st.chirpN0.store(-1, std::memory_order_relaxed);
    st.chirpRxFrameAtN0.store(-1, std::memory_order_relaxed);
    st.chirpDone.store(false, std::memory_order_relaxed);
    st.chirpChanMask.store(chanMask, std::memory_order_relaxed);
    st.chirpGain.store(txLin, std::memory_order_relaxed);
    st.fullDuplexGlitch.store(false, std::memory_order_relaxed);

    if (!waitForAudio(240)) return canceled();
    const int64_t tTrialStart = nowMonoNs();
    int xrunsBefore = 0;
    {
        std::lock_guard<std::mutex> lk(st.telMutex);
        xrunsBefore = st.tel.xrunsIn + st.tel.xrunsOut;
    }

    st.chirpArmed.store(true, std::memory_order_release);

    const int waitMs = int(std::ceil(sweepT * 1000.0 + maxLagMs + tailMs + 80.0));
    for (int elapsed = 0; elapsed < waitMs; elapsed += 40) {
        if (!waitForAudio(40)) return canceled();
    }
    const int64_t tTrialEnd = nowMonoNs();
    {
        std::lock_guard<std::mutex> lk(st.telMutex);
        snapTel = st.tel;
    }
    d.xrunDelta = std::max(0, (snapTel.xrunsIn + snapTel.xrunsOut) - xrunsBefore);

    st.chirpArmed.store(false, std::memory_order_release);
    st.testActive.store(false, std::memory_order_release);

    const int64_t n0 = st.chirpN0.load(std::memory_order_acquire);
    const int64_t rxAtN0 = st.chirpRxFrameAtN0.load(std::memory_order_acquire);
    if (n0 < 0) {
        errRes.reason = "CHIRP_NOT_SENT";
        d.verdict = "FAILED";
        return trialResultToJson(errRes, d);
    }

    const bool isModeA = (cfg.backend == BACKEND_AAUDIO && cfg.topology == TOPO_FULL_DUPLEX && rxAtN0 >= 0);
    d.isLoopDomain = isModeA;

    const int64_t winStart = tTrialStart - 1000000000LL;
    const int64_t winEnd = tTrialEnd + 200000000LL;
    auto txCbs = st.txCbLog.snapshot();
    auto rxCbs = st.rxCbLog.snapshot();
    auto txHws = st.txHwLog.snapshot();
    auto rxHws = st.rxHwLog.snapshot();

    AnchorFit txCbFit = fitCallbackAnchor(txCbs, fsOut, false, winStart, winEnd);
    AnchorFit rxCbFit = fitCallbackAnchor(rxCbs, fsIn, true, winStart, winEnd);
    AnchorFit txHwFit = fitHwTimestampAnchor(txHws, fsOut, winStart, winEnd);
    AnchorFit rxHwFit = fitHwTimestampAnchor(rxHws, fsIn, winStart, winEnd);

    if (txCbFit.valid) {
        std::lock_guard<std::mutex> lk(st.telMutex);
        st.tel.cbMeanPeriodMs = txCbFit.meanPeriodMs;
        st.tel.cbMaxPeriodMs = txCbFit.maxPeriodMs;
    }
    d.driftPpm = rxCbFit.driftPpm - txCbFit.driftPpm;

    int64_t m0 = 0;
    double tTxN0Ns = 0.0;
    if (isModeA) {
        m0 = rxAtN0 - preRollIn;
    } else {
        if (!txCbFit.valid || !rxCbFit.valid) {
            errRes.reason = "ANCHOR_FAILED";
            d.verdict = "FAILED";
            return trialResultToJson(errRes, d);
        }
        tTxN0Ns = txCbFit.anchorNs + double(n0) * (1e9 / fsOut);
        const double rxFrameAtTxN0 = (tTxN0Ns - rxCbFit.anchorNs) * (fsIn / 1e9);
        m0 = int64_t(std::llround(rxFrameAtTxN0)) - preRollIn;
    }

    const int totalRxSamples = preRollIn + int(std::lround((maxLagMs + sweepT * 1000.0 + tailMs) * 1e-3 * fsIn));
    if (m0 < 0) {
        errRes.reason = "PREROLL_SHORT";
        d.verdict = "FAILED";
        return trialResultToJson(errRes, d);
    }

    std::vector<float> rxSlice;
    if (!st.captureRing.copyRange(m0, totalRxSamples, rxSlice)) {
        errRes.reason = "CAPTURE_UNDERFLOW";
        d.verdict = "FAILED";
        return trialResultToJson(errRes, d);
    }

    const bool glitch = st.fullDuplexGlitch.load(std::memory_order_relaxed);
    lifecycle.unlock();

    lat::AnalyzerParams ap;
    ap.fs = fsIn;
    ap.sweepF1 = 300.0;
    ap.sweepF2 = 7000.0;
    ap.sweepT = sweepT;
    ap.bandLo = 400.0;
    ap.bandHi = std::min(6000.0, fsIn * 0.44);
    ap.bandTaper = 150.0;
    ap.minLagMs = 0.0;
    ap.maxLagMs = maxLagMs;
    ap.preRoll = preRollIn;
    ap.maskHarmonics = (signalType == SIG_LOG_SWEEP);

    lat::LatencyResult r = lat::analyzeRoundTrip(rxSlice, rxRef, ap);
    if (d.xrunDelta > 0 || glitch) {
        if (r.ok) r.reason = "GLITCH";
    }

    const double burstOutMs = (snapTel.actualBurstOut > 0) ? (1000.0 * snapTel.actualBurstOut / fsOut) : 5.0;
    const double burstInMs = (snapTel.actualBurstIn > 0) ? (1000.0 * snapTel.actualBurstIn / fsIn) : 5.0;

    if (isModeA) {
        d.rtLoopMs = r.firstArrivalMs;
        d.rtAppMs = std::max(0.0, r.firstArrivalMs - burstOutMs);
        d.loopPredMs = d.rtLoopMs;
    } else {
        const double nEcho = double(m0 + preRollIn) + r.firstArrivalSamples;
        const double tRxEchoNs = rxCbFit.anchorNs + nEcho * (1e9 / fsIn);
        double usbBiasMs = (cfg.backend == BACKEND_USB_UAC_TO_AAUDIO || cfg.backend == BACKEND_USB_UAC_DUPLEX)
            ? std::max(0.25, snapTel.usbServicePeriodUs * 1e-3) : 0.0;
        d.rtAppMs = (tRxEchoNs - tTxN0Ns) * 1e-6 + usbBiasMs;
        d.loopPredMs = d.rtAppMs + std::max(burstOutMs, preTestRingFillMs);
    }

    if (txHwFit.valid && txCbFit.valid) {
        double lo = (txHwFit.anchorNs - txCbFit.anchorNs) * 1e-6;
        if (lo > 0.0 && lo < 500.0) d.lOutRepMs = lo;
    }
    if (rxHwFit.valid && rxCbFit.valid) {
        double li = (rxCbFit.anchorNs - rxHwFit.anchorNs) * 1e-6;
        if (li > 0.0 && li < 500.0) d.lInRepMs = li;
    }
    if (cfg.backend == BACKEND_USB_UAC_TO_AAUDIO || cfg.backend == BACKEND_USB_UAC_DUPLEX) {
        d.lInRepMs = (snapTel.repInMs > 0.0) ? snapTel.repInMs : 2.0;
    }
    if (cfg.backend == BACKEND_USB_UAC_DUPLEX && snapTel.repOutMs > 0.0) {
        d.lOutRepMs = snapTel.repOutMs;
    }

    if (d.lOutRepMs > 0.0 && d.lInRepMs > 0.0) {
        d.tsValid = true;
        d.tsFitResidMs = std::max(txHwFit.residStdMs, rxHwFit.residStdMs);
        d.rtHwMs = d.rtAppMs - d.lOutRepMs - d.lInRepMs;
        d.uMs = d.rtHwMs - d.airMs;
        double minSwMs = 2.0 * burstOutMs + 2.0 * burstInMs;
        d.swExcessMs = (d.lOutRepMs + d.lInRepMs) - minSwMs;
    } else {
        if (d.lOutRepMs <= 0.0 && snapTel.actualBufOut > 0) {
            d.lOutRepMs = 1000.0 * double(snapTel.actualBufOut) / fsOut;
        }
        if (d.lInRepMs <= 0.0 && snapTel.actualBurstIn > 0) {
            d.lInRepMs = 1000.0 * double(snapTel.actualBurstIn) / fsIn;
        }
        d.uMs = d.rtAppMs - std::max(0.0, d.lOutRepMs) - std::max(0.0, d.lInRepMs) - d.airMs;
    }

    d.verdict = computeVerdict(d, r.ok);
    return trialResultToJson(r, d);
}

} // namespace kl
