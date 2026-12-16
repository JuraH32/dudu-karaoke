#include "engine_base.h"
#include <jni.h>
#include <memory>
#include <mutex>

namespace kl {
std::unique_ptr<IAudioBackend> createAAudioBackend();
std::unique_ptr<IAudioBackend> createOpenSLBackend();
std::unique_ptr<IAudioBackend> createUsbUacBackend();
int reattachUsbKernelDriver(int fd, int ifaceNum);
} // namespace kl

namespace {
std::mutex gMutex;
kl::SharedEngineState gState;
std::unique_ptr<kl::IAudioBackend> gBackend;
vox::VocalChain gJavaVocalChain;
double gJavaVocalFs = 48000.0;
} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeOpen(
    JNIEnv* env, jclass,
    jint backend, jint topology, jint perfMode, jint sharingMode, jint mmapPolicy,
    jint inputPreset, jint outputUsage, jint sampleRate, jint format,
    jint inChannels, jint outChannels, jint bufferBursts,
    jint inDeviceId, jint outDeviceId, jboolean autoTuneXruns,
    jint usbFd, jint usbInEp, jint usbInMaxPkt, jint usbInCh, jint usbInSubframe,
    jint usbInRate, jint usbInPktsPerUrb, jint usbInNumUrbs, jboolean usbReapInCb,
    jint usbOutEp, jint usbOutMaxPkt, jint usbOutCh, jint usbOutSubframe, jint usbOutRate) {

    std::lock_guard<std::mutex> lock(gMutex);
    if (gBackend) {
        gBackend->close();
        gBackend.reset();
    }

    kl::EngineConfig cfg{};
    cfg.backend = backend;
    cfg.topology = topology;
    cfg.perfMode = perfMode;
    cfg.sharingMode = sharingMode;
    cfg.mmapPolicy = mmapPolicy;
    cfg.inputPreset = inputPreset;
    cfg.outputUsage = outputUsage;
    cfg.sampleRate = sampleRate;
    cfg.format = format;
    cfg.inChannels = inChannels;
    cfg.outChannels = outChannels;
    cfg.bufferBursts = bufferBursts;
    cfg.inDeviceId = inDeviceId;
    cfg.outDeviceId = outDeviceId;
    cfg.autoTuneXruns = (autoTuneXruns == JNI_TRUE);
    cfg.usbFd = usbFd;
    cfg.usbInEp = usbInEp;
    cfg.usbInMaxPkt = usbInMaxPkt;
    cfg.usbInChannels = usbInCh;
    cfg.usbInSubframeBytes = usbInSubframe;
    cfg.usbInSampleRate = usbInRate;
    cfg.usbInPktsPerUrb = usbInPktsPerUrb;
    cfg.usbInNumUrbs = usbInNumUrbs;
    cfg.usbReapInCallback = (usbReapInCb == JNI_TRUE);
    cfg.usbOutEp = usbOutEp;
    cfg.usbOutMaxPkt = usbOutMaxPkt;
    cfg.usbOutChannels = usbOutCh;
    cfg.usbOutSubframeBytes = usbOutSubframe;
    cfg.usbOutSampleRate = usbOutRate;
    gState.cfg = cfg;

    if (backend == kl::BACKEND_OPENSL) {
        gBackend = kl::createOpenSLBackend();
    } else if (backend == kl::BACKEND_USB_UAC_TO_AAUDIO || backend == kl::BACKEND_USB_UAC_DUPLEX) {
        gBackend = kl::createUsbUacBackend();
    } else {
        gBackend = kl::createAAudioBackend();
    }

    bool ok = gBackend->open(cfg, gState);
    if (!ok) {
        KLOGE("nativeOpen failed: %s", gState.tel.errorMsg.c_str());
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeStart(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gMutex);
    if (!gBackend) return JNI_FALSE;
    return gBackend->start() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeStop(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gMutex);
    if (gBackend) gBackend->stop();
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeClose(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gMutex);
    if (gBackend) {
        gBackend->close();
        gBackend.reset();
    }
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeSetKaraokeEnabled(JNIEnv*, jclass, jboolean enabled) {
    gState.vocalParams.enabled.store(enabled == JNI_TRUE, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeSetVocalParams(
    JNIEnv*, jclass,
    jboolean bypassDsp, jfloat micGainDb, jfloat masterGainDb,
    jfloat reverbWet, jfloat slapbackWet, jfloat hpfHz,
    jfloat gateThrDb, jboolean gateEnabled,
    jfloat eqPresDb, jfloat eqAirDb,
    jboolean musicFriendly, jboolean howlGuardOn) {
    auto& p = gState.vocalParams;
    p.bypassDsp.store(bypassDsp == JNI_TRUE, std::memory_order_relaxed);
    p.micGainDb.store(micGainDb, std::memory_order_relaxed);
    p.masterGainDb.store(masterGainDb, std::memory_order_relaxed);
    p.reverbWet.store(reverbWet, std::memory_order_relaxed);
    p.slapbackWet.store(slapbackWet, std::memory_order_relaxed);
    p.hpfHz.store(hpfHz, std::memory_order_relaxed);
    p.gateThrDb.store(gateThrDb, std::memory_order_relaxed);
    p.gateEnabled.store(gateEnabled == JNI_TRUE, std::memory_order_relaxed);
    p.eqPresDb.store(eqPresDb, std::memory_order_relaxed);
    p.eqAirDb.store(eqAirDb, std::memory_order_relaxed);
    p.musicFriendly.store(musicFriendly == JNI_TRUE, std::memory_order_relaxed);
    p.howlGuardOn.store(howlGuardOn == JNI_TRUE, std::memory_order_relaxed);
    p.dirtySeq.fetch_add(1, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativePanicMute(JNIEnv*, jclass) {
    gState.vocalParams.enabled.store(false, std::memory_order_release);
    gState.vocalChain.panicMute();
    gJavaVocalChain.panicMute();
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeResetHowl(JNIEnv*, jclass) {
    gState.vocalChain.resetHowl();
    gJavaVocalChain.resetHowl();
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeGetMeters(JNIEnv* env, jclass, jfloatArray outArr) {
    if (!outArr) return;
    jsize len = env->GetArrayLength(outArr);
    if (len < 16) return;
    float m[16]{};
    m[0] = gState.inPeak.load(std::memory_order_relaxed);
    m[1] = gState.inRms.load(std::memory_order_relaxed);
    m[2] = gState.outPeak.load(std::memory_order_relaxed);
    m[3] = gState.outRms.load(std::memory_order_relaxed);
    m[4] = gState.vocalChain.isGateOpen() ? 1.f : 0.f;
    m[5] = gState.vocalChain.isHowling() ? 1.f : 0.f;
    m[6] = gState.vocalChain.isMuted() ? 1.f : 0.f;
    m[7] = float(gState.tel.xrunsIn);
    m[8] = float(gState.tel.xrunsOut);
    m[9] = float(gState.tel.ringFillMs);
    m[10] = float(gState.tel.driftPpm);
    m[11] = float(gState.tel.repInMs);
    m[12] = float(gState.tel.repOutMs);
    m[13] = gState.tel.running ? 1.f : 0.f;
    m[14] = float(gState.usbPktsOk.load(std::memory_order_relaxed));
    m[15] = float(gState.usbPktsErr.load(std::memory_order_relaxed));
    env->SetFloatArrayRegion(outArr, 0, 16, m);
}

JNIEXPORT jstring JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeGetTelemetryJson(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(gMutex);
    if (gBackend) gBackend->pollTelemetry(gState);
    std::string js = kl::telemetryToJson(gState.tel, gState.cfg);
    return env->NewStringUTF(js.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeRunSingleLatencyTest(
    JNIEnv* env, jclass,
    jint signalType, jdouble distMeters, jdouble cabinTempC,
    jint chanMask, jfloat txGainDb, jdouble maxLagMs) {
    // Runs on a Java worker thread; does NOT hold gMutex during sleep so meters/panic stay responsive
    kl::IAudioBackend* b = nullptr;
    {
        std::lock_guard<std::mutex> lock(gMutex);
        b = gBackend.get();
    }
    std::string js = kl::runAcousticTrial(gState, b, signalType, distMeters, cabinTempC,
                                          chanMask, txGainDb, maxLagMs);
    return env->NewStringUTF(js.c_str());
}

// Helper for JavaAudioEngine: generate chirp signal at sample rate fs
JNIEXPORT jfloatArray JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeGenerateSignal(
    JNIEnv* env, jclass, jint signalType, jdouble fs) {
    std::vector<float> sig;
    if (signalType == kl::SIG_GATED_NOISE) sig = lat::makeGatedNoise(fs, 0.30, 1.0f);
    else if (signalType == kl::SIG_CLICK_TRAIN) sig = lat::makeClickPulse(fs, 1.0f);
    else sig = lat::makeLogSweep(fs, 300.0, 7000.0, 0.25, 10.0, 1.0f);
    jfloatArray out = env->NewFloatArray(jsize(sig.size()));
    if (out) env->SetFloatArrayRegion(out, 0, jsize(sig.size()), sig.data());
    return out;
}

// Helper for JavaAudioEngine: analyze captured float[] using exact same FFT deconvolution analyzer!
JNIEXPORT jstring JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeAnalyzeExternalCapture(
    JNIEnv* env, jclass,
    jfloatArray rxArr, jfloatArray refArr, jdouble fs, jint preRoll,
    jint signalType, jdouble maxLagMs, jdouble rtOffsetMs,
    jdouble lOutRepMs, jdouble lInRepMs, jdouble distMeters, jdouble cabinTempC,
    jdouble burstMs, jint xrunDelta) {

    jsize rxLen = env->GetArrayLength(rxArr);
    jsize refLen = env->GetArrayLength(refArr);
    std::vector<float> rx(static_cast<size_t>(rxLen));
    std::vector<float> ref(static_cast<size_t>(refLen));
    env->GetFloatArrayRegion(rxArr, 0, rxLen, rx.data());
    env->GetFloatArrayRegion(refArr, 0, refLen, ref.data());

    lat::AnalyzerParams ap;
    ap.fs = fs;
    ap.sweepF1 = 300.0;
    ap.sweepF2 = 7000.0;
    ap.sweepT = double(refLen) / std::max(1.0, fs);
    ap.bandLo = 400.0;
    ap.bandHi = std::min(6000.0, fs * 0.44);
    ap.bandTaper = 150.0;
    ap.minLagMs = 0.0;
    ap.maxLagMs = maxLagMs;
    ap.preRoll = preRoll;
    ap.maskHarmonics = (signalType == kl::SIG_LOG_SWEEP);

    lat::LatencyResult r = lat::analyzeRoundTrip(rx, ref, ap);
    kl::TrialDecomposition d;
    const double speed = 331.3 + 0.606 * cabinTempC;
    d.airMs = (distMeters / speed) * 1000.0;
    d.rtAppMs = r.firstArrivalMs + rtOffsetMs;
    d.loopPredMs = d.rtAppMs + burstMs;
    d.lOutRepMs = lOutRepMs;
    d.lInRepMs = lInRepMs;
    d.xrunDelta = xrunDelta;
    if (lOutRepMs > 0.0 && lInRepMs > 0.0) {
        d.tsValid = true;
        d.rtHwMs = d.rtAppMs - lOutRepMs - lInRepMs;
        d.uMs = d.rtHwMs - d.airMs;
        d.swExcessMs = (lOutRepMs + lInRepMs) - 4.0 * burstMs;
    } else {
        d.uMs = d.rtAppMs - std::max(0.0, lOutRepMs) - std::max(0.0, lInRepMs) - d.airMs;
    }
    d.verdict = kl::computeVerdict(d, r.ok);
    std::string js = kl::trialResultToJson(r, d);
    return env->NewStringUTF(js.c_str());
}

// Helper for JavaAudioEngine: process mono audio block through exact same C++ VocalChain
JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativePrepareJavaVocal(JNIEnv*, jclass, jdouble fs) {
    gJavaVocalFs = fs;
    gJavaVocalChain.prepare(fs);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeProcessJavaVocal(
    JNIEnv* env, jclass, jfloatArray bufArr, jint count) {
    if (!bufArr || count <= 0) return;
    float* ptr = env->GetFloatArrayElements(bufArr, nullptr);
    if (!ptr) return;
    gState.updateInMeters(ptr, count);
    gJavaVocalChain.syncParams(gState.vocalParams);
    for (int i = 0; i < count; ++i) {
        ptr[i] = gJavaVocalChain.process(ptr[i]);
    }
    gState.updateOutMeters(ptr, count);
    env->ReleaseFloatArrayElements(bufArr, ptr, 0);
}

JNIEXPORT jstring JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeRunDigitalSelfTest(JNIEnv* env, jclass) {
    auto st = lat::runDigitalSelfTest();
    std::ostringstream o;
    o.precision(3);
    o << std::fixed;
    o << "{\"passed\":" << (st.passed ? "true" : "false")
      << ",\"digital_expected\":" << st.digitalExpectedSamples
      << ",\"digital_measured\":" << st.digitalMeasuredSamples
      << ",\"cabin_true_ms\":" << st.cabinTrueMs
      << ",\"cabin_fa_ms\":" << st.cabinMeasuredFaMs
      << ",\"cabin_max_ms\":" << st.cabinMeasuredMaxMs
      << ",\"cabin_conf\":" << st.cabinConfidence
      << ",\"analysis_ms\":" << st.analysisMs << "}";
    return env->NewStringUTF(o.str().c_str());
}

JNIEXPORT jint JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeReattachUsbDriver(JNIEnv*, jclass, jint fd, jint ifaceNum) {
    return kl::reattachUsbKernelDriver(fd, ifaceNum);
}

JNIEXPORT jboolean JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeHasMMapApi(JNIEnv*, jclass) {
    return kl::AAudioTestingApi::get().isMMapUsed != nullptr ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"
