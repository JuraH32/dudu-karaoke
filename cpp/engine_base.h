#pragma once
#include "audio_common.h"
#include "latency_dsp.h"
#include "vocal_dsp.h"
#include <chrono>
#include <mutex>
#include <thread>

namespace kl {

// Shared audio context + chirp latency test controller used by all native backends
struct SharedEngineState {
    EngineConfig cfg{};
    EngineTelemetry tel{};
    vox::VocalParams vocalParams{};
    vox::VocalChain vocalChain{};

    SpscRing<float> liveRing{65536};
    DriftResampler resampler{};
    TaggedCaptureRing captureRing{262144}; // ~5.4 s @ 48 kHz

    LockFreeLog<CbStamp, 4096> txCbLog{};
    LockFreeLog<CbStamp, 4096> rxCbLog{};
    LockFreeLog<HwStamp, 512> txHwLog{};
    LockFreeLog<HwStamp, 512> rxHwLog{};

    // Monotonic frame counters (updated only on respective audio thread)
    std::atomic<int64_t> txFrames{0};
    std::atomic<int64_t> rxFrames{0};

    // Chirp injection state
    std::vector<float> chirpBuf;
    std::atomic<bool> testActive{false};
    std::atomic<bool> chirpArmed{false};
    std::atomic<bool> chirpDone{false};
    std::atomic<int32_t> chirpPos{0};
    std::atomic<int64_t> chirpN0{-1};
    std::atomic<int64_t> chirpRxFrameAtN0{-1}; // for Mode A full-duplex loop domain
    std::atomic<int32_t> chirpChanMask{3};     // bit0=L, bit1=R
    std::atomic<float> chirpGain{0.35f};

    // Live meters (updated on audio thread, read on UI thread at 30 fps)
    std::atomic<float> inPeak{0.f};
    std::atomic<float> inRms{0.f};
    std::atomic<float> outPeak{0.f};
    std::atomic<float> outRms{0.f};
    std::atomic<float> cbMaxWorkMs{0.f};
    std::atomic<int64_t> usbPktsOk{0};
    std::atomic<int64_t> usbPktsErr{0};
    std::atomic<bool> fullDuplexGlitch{false};

    void resetRuntime(double fsIn, double fsOut, double targetFillFrames) {
        liveRing.reset();
        resampler.reset(fsIn, fsOut, targetFillFrames);
        captureRing.reset();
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
        vocalChain.prepare(fsOut > 0.0 ? fsOut : 48000.0);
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

    // Inject chirp samples into mono buffer when testActive & chirpArmed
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
    virtual void pollTelemetry(SharedEngineState& st) {}
};

// ---------- Build JSON for Telemetry ----------
inline std::string telemetryToJson(const EngineTelemetry& t, const EngineConfig& req) {
    std::ostringstream o;
    o.precision(3);
    o << std::fixed;
    o << "{";
    o << "\"open\":" << (t.open ? "true" : "false") << ",";
    o << "\"running\":" << (t.running ? "true" : "false") << ",";
    o << "\"backend\":\"" << jsonEscape(t.backendName) << "\",";
    o << "\"error\":\"" << jsonEscape(t.errorMsg) << "\",";
    o << "\"open_ms\":" << t.openMs << ",";
    o << "\"requested\":{";
    o << "\"backend\":" << req.backend << ",\"topology\":" << req.topology
      << ",\"perf\":" << req.perfMode << ",\"sharing\":" << req.sharingMode
      << ",\"mmap_policy\":" << req.mmapPolicy << ",\"preset\":" << req.inputPreset
      << ",\"usage\":" << req.outputUsage << ",\"sample_rate\":" << req.sampleRate
      << ",\"format\":" << req.format << ",\"in_ch\":" << req.inChannels
      << ",\"out_ch\":" << req.outChannels << ",\"buffer_bursts\":" << req.bufferBursts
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
      << ",\"adpf_active\":" << (t.adpfActive ? "true" : "false");
    o << "},";
    o << "\"runtime\":{";
    o << "\"xruns_in\":" << t.xrunsIn << ",\"xruns_out\":" << t.xrunsOut
      << ",\"usb_pkts_ok\":" << t.usbPacketsOk << ",\"usb_pkts_err\":" << t.usbPacketsErr
      << ",\"rep_in_ms\":" << t.repInMs << ",\"rep_out_ms\":" << t.repOutMs
      << ",\"ring_fill_ms\":" << t.ringFillMs << ",\"drift_ppm\":" << t.driftPpm
      << ",\"cb_mean_ms\":" << t.cbMeanPeriodMs << ",\"cb_max_ms\":" << t.cbMaxPeriodMs
      << ",\"cb_work_max_ms\":" << t.cbMaxWorkMs
      << ",\"ts_source_in\":\"" << jsonEscape(t.tsSourceIn) << "\""
      << ",\"ts_source_out\":\"" << jsonEscape(t.tsSourceOut) << "\"";
    o << "}}";
    return o.str();
}

// ---------- Build JSON for Latency Analysis Result + Decomposition ----------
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

// ---------- Execute one acoustic trial against active native backend ----------
inline std::string runAcousticTrial(SharedEngineState& st, IAudioBackend* backend,
                                    int signalType, double distMeters, double cabinTempC,
                                    int chanMask, float txGainDb, double maxLagMs) {
    lat::LatencyResult errRes;
    TrialDecomposition d;
    const double speedOfSound = 331.3 + 0.606 * cabinTempC;
    d.airMs = (distMeters / speedOfSound) * 1000.0;

    if (!st.tel.running || st.tel.actualRateOut <= 0 || st.tel.actualRateIn <= 0) {
        errRes.reason = "ENGINE_NOT_RUNNING";
        d.verdict = "FAILED";
        return trialResultToJson(errRes, d);
    }

    const double fsOut = double(st.tel.actualRateOut);
    const double fsIn = double(st.tel.actualRateIn);
    const double sweepT = (signalType == SIG_CLICK_TRAIN) ? 0.004 : 0.25;
    const float txLin = std::min(0.85f, vox::dbToLin(txGainDb));

    // Build TX signal at fsOut and RX reference analytically at fsIn
    std::vector<float> txSig, rxRef;
    if (signalType == SIG_GATED_NOISE) {
        txSig = lat::makeGatedNoise(fsOut, 0.30, 1.0f);
        rxRef = (st.tel.actualRateIn == st.tel.actualRateOut) ? txSig : lat::makeGatedNoise(fsIn, 0.30, 1.0f);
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

    // Pause karaoke monitor during chirp so voice doesn't contaminate measurement
    st.testActive.store(true, std::memory_order_release);
    st.chirpBuf = txSig;
    st.chirpPos.store(0, std::memory_order_relaxed);
    st.chirpN0.store(-1, std::memory_order_relaxed);
    st.chirpRxFrameAtN0.store(-1, std::memory_order_relaxed);
    st.chirpDone.store(false, std::memory_order_relaxed);
    st.chirpChanMask.store(chanMask, std::memory_order_relaxed);
    st.chirpGain.store(txLin, std::memory_order_relaxed);
    st.fullDuplexGlitch.store(false, std::memory_order_relaxed);

    // Wait 240 ms for clean pre-roll silence & callback anchors
    std::this_thread::sleep_for(std::chrono::milliseconds(240));
    const int64_t tTrialStart = nowMonoNs();
    if (backend) backend->pollTelemetry(st);
    const int xrunsBefore = st.tel.xrunsIn + st.tel.xrunsOut;

    // Fire chirp!
    st.chirpArmed.store(true, std::memory_order_release);

    // Wait for chirp + maxLagMs + tailMs
    const int waitMs = int(std::ceil(sweepT * 1000.0 + maxLagMs + tailMs + 80.0));
    const int stepMs = 40;
    for (int elapsed = 0; elapsed < waitMs; elapsed += stepMs) {
        std::this_thread::sleep_for(std::chrono::milliseconds(stepMs));
        if (backend) backend->pollTelemetry(st);
    }
    const int64_t tTrialEnd = nowMonoNs();
    const int xrunsAfter = st.tel.xrunsIn + st.tel.xrunsOut;
    d.xrunDelta = std::max(0, xrunsAfter - xrunsBefore);

    st.chirpArmed.store(false, std::memory_order_release);
    st.testActive.store(false, std::memory_order_release);

    const int64_t n0 = st.chirpN0.load(std::memory_order_acquire);
    const int64_t rxAtN0 = st.chirpRxFrameAtN0.load(std::memory_order_acquire);
    if (n0 < 0) {
        errRes.reason = "CHIRP_NOT_SENT";
        d.verdict = "FAILED";
        return trialResultToJson(errRes, d);
    }

    const bool isModeA = (st.cfg.backend == BACKEND_AAUDIO && st.cfg.topology == TOPO_FULL_DUPLEX && rxAtN0 >= 0);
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
        st.tel.cbMeanPeriodMs = txCbFit.meanPeriodMs;
        st.tel.cbMaxPeriodMs = txCbFit.maxPeriodMs;
    }
    d.driftPpm = rxCbFit.driftPpm - txCbFit.driftPpm;

    // Choose RX recording slice [m0, m0 + totalSamples)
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
    if (d.xrunDelta > 0 || st.fullDuplexGlitch.load(std::memory_order_relaxed)) {
        if (r.ok) r.reason = "GLITCH";
    }

    const double burstOutMs = (st.tel.actualBurstOut > 0) ? (1000.0 * st.tel.actualBurstOut / fsOut) : 5.0;
    const double burstInMs = (st.tel.actualBurstIn > 0) ? (1000.0 * st.tel.actualBurstIn / fsIn) : 5.0;

    if (isModeA) {
        d.rtLoopMs = r.firstArrivalMs;
        d.rtAppMs = std::max(0.0, r.firstArrivalMs - burstOutMs);
        d.loopPredMs = d.rtLoopMs;
    } else {
        const double nEcho = double(m0 + preRollIn) + r.firstArrivalSamples;
        const double tRxEchoNs = rxCbFit.anchorNs + nEcho * (1e9 / fsIn);
        double usbBiasMs = (st.cfg.backend == BACKEND_USB_UAC_TO_AAUDIO || st.cfg.backend == BACKEND_USB_UAC_DUPLEX) ? 1.0 : 0.0;
        d.rtAppMs = (tRxEchoNs - tTxN0Ns) * 1e-6 + usbBiasMs;
        d.loopPredMs = d.rtAppMs + std::max(burstOutMs, st.tel.ringFillMs);
    }

    // Hardware timestamp decomposition
    if (txHwFit.valid && txCbFit.valid) {
        double lo = (txHwFit.anchorNs - txCbFit.anchorNs) * 1e-6;
        if (lo > 0.0 && lo < 500.0) d.lOutRepMs = lo;
    }
    if (rxHwFit.valid && rxCbFit.valid) {
        double li = (rxCbFit.anchorNs - rxHwFit.anchorNs) * 1e-6;
        if (li > 0.0 && li < 500.0) d.lInRepMs = li;
    }
    // For Direct USB IN, reported input latency is known (~pktsPerUrb * 1 ms + 1 ms bias)
    if (st.cfg.backend == BACKEND_USB_UAC_TO_AAUDIO || st.cfg.backend == BACKEND_USB_UAC_DUPLEX) {
        d.lInRepMs = double(st.cfg.usbInPktsPerUrb) * 1.0 + 1.0;
    }
    if (st.cfg.backend == BACKEND_USB_UAC_DUPLEX) {
        d.lOutRepMs = double(st.cfg.usbOutNumUrbs * st.cfg.usbOutPktsPerUrb) * 1.0;
    }

    if (d.lOutRepMs > 0.0 && d.lInRepMs > 0.0) {
        d.tsValid = true;
        d.tsFitResidMs = std::max(txHwFit.residStdMs, rxHwFit.residStdMs);
        d.rtHwMs = d.rtAppMs - d.lOutRepMs - d.lInRepMs;
        d.uMs = d.rtHwMs - d.airMs;
        double minSwMs = 2.0 * burstOutMs + 2.0 * burstInMs;
        d.swExcessMs = (d.lOutRepMs + d.lInRepMs) - minSwMs;
    } else {
        // Fallback estimate from stream buffers
        if (d.lOutRepMs <= 0.0 && st.tel.actualBufOut > 0) {
            d.lOutRepMs = 1000.0 * double(st.tel.actualBufOut) / fsOut;
        }
        if (d.lInRepMs <= 0.0 && st.tel.actualBurstIn > 0) {
            d.lInRepMs = 1000.0 * double(st.tel.actualBurstIn) / fsIn;
        }
        d.uMs = d.rtAppMs - std::max(0.0, d.lOutRepMs) - std::max(0.0, d.lInRepMs) - d.airMs;
    }

    d.verdict = computeVerdict(d, r.ok);
    return trialResultToJson(r, d);
}

} // namespace kl
