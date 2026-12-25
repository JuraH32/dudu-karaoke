#include "engine_base.h"
#include "vocal_remover.h"
#include <jni.h>
#include <memory>
#include <mutex>

namespace kl {
std::shared_ptr<IAudioBackend> createAAudioBackend();
std::shared_ptr<IAudioBackend> createOpenSLBackend();
std::shared_ptr<IAudioBackend> createUsbUacBackend();
int reattachUsbKernelDriver(int fd, int ifaceNum);
} // namespace kl

namespace {
kl::SharedEngineState gState;
std::shared_ptr<kl::IAudioBackend> gBackend;
vox::VocalChain gJavaVocalChain;
std::atomic<bool> gUsingJavaVocal{false};

// Live vocal remover for the separate 48 kHz replay path (VocalRemoverSession worker thread).
// Never touched by any F1 / mic callback. gVrMutex serializes process() vs reset().
std::mutex gVrMutex;
std::vector<int16_t> gVrInScratch;
std::vector<int16_t> gVrOutScratch;
vr::VocalRemover& vocalRemover() {
    static vr::VocalRemover* inst = new vr::VocalRemover(); // allocated once, never freed
    return *inst;
}

// Stops every AFS analysis thread (engine chain + Java-path chain). Control threads only.
void stopAllAfs() {
    gState.stopAfs();
    gJavaVocalChain.afs.stop();
}
} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeOpen(
    JNIEnv*, jclass,
    jint backend, jint topology, jint perfMode, jint sharingMode, jint mmapPolicy,
    jint inputPreset, jint outputUsage, jint sampleRate,
    jint nativeRate, jint nativeBurst, jint openSlStreamType,
    jint format, jint inChannels, jint outChannels, jint inputChannelMode,
    jint bufferBursts, jint inDeviceId, jint outDeviceId,
    jfloat ringMarginMs, jboolean autoTuneXruns,
    jint usbFd, jint usbInEp, jint usbInMaxPkt, jint usbInCh, jint usbInSubframe,
    jint usbInRate, jint usbInBInterval, jboolean usbIsUac2, jboolean usbReapInCb,
    jint usbOutEp, jint usbOutMaxPkt, jint usbOutCh, jint usbOutSubframe, jint usbOutRate, jint usbOutBInterval,
    jint bufferFrames, jboolean exactBufferBursts,
    jint usb2Fd, jint usb2InEp, jint usb2InMaxPkt, jint usb2InCh, jint usb2InSubframe,
    jint usb2InRate, jint usb2InBInterval, jboolean usb2IsUac2) {

    std::lock_guard<std::mutex> lock(gState.lifecycleMutex);
    gState.invalidateTrials();
    stopAllAfs();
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
    cfg.nativeRate = nativeRate;
    cfg.nativeBurst = nativeBurst;
    cfg.openSlStreamType = openSlStreamType;
    cfg.format = format;
    cfg.inChannels = inChannels;
    cfg.outChannels = outChannels;
    cfg.inputChannelMode = inputChannelMode;
    cfg.bufferBursts = bufferBursts;
    cfg.bufferFrames = bufferFrames;
    cfg.exactBufferBursts = (exactBufferBursts == JNI_TRUE);
    cfg.inDeviceId = inDeviceId;
    cfg.outDeviceId = outDeviceId;
    cfg.ringMarginMs = ringMarginMs;
    cfg.autoTuneXruns = (autoTuneXruns == JNI_TRUE);
    cfg.usbFd = usbFd;
    cfg.usbInEp = usbInEp;
    cfg.usbInMaxPkt = usbInMaxPkt;
    cfg.usbInChannels = usbInCh;
    cfg.usbInSubframeBytes = usbInSubframe;
    cfg.usbInSampleRate = usbInRate;
    cfg.usbInBInterval = usbInBInterval;
    cfg.usbIsUac2 = (usbIsUac2 == JNI_TRUE);
    cfg.usbReapInCallback = (usbReapInCb == JNI_TRUE);
    cfg.usbOutEp = usbOutEp;
    cfg.usbOutMaxPkt = usbOutMaxPkt;
    cfg.usbOutChannels = usbOutCh;
    cfg.usbOutSubframeBytes = usbOutSubframe;
    cfg.usbOutSampleRate = usbOutRate;
    cfg.usbOutBInterval = usbOutBInterval;
    cfg.usb2Fd = usb2Fd;
    cfg.usb2InEp = usb2InEp;
    cfg.usb2InMaxPkt = usb2InMaxPkt;
    cfg.usb2InChannels = usb2InCh;
    cfg.usb2InSubframeBytes = usb2InSubframe;
    cfg.usb2InSampleRate = usb2InRate;
    cfg.usb2InBInterval = usb2InBInterval;
    cfg.usb2IsUac2 = (usb2IsUac2 == JNI_TRUE);
    gState.cfg = cfg;

    gUsingJavaVocal.store(false, std::memory_order_relaxed);
    if (backend == kl::BACKEND_OPENSL) {
        gBackend = kl::createOpenSLBackend();
    } else if (backend == kl::BACKEND_USB_UAC_TO_AAUDIO || backend == kl::BACKEND_USB_UAC_DUPLEX) {
        gBackend = kl::createUsbUacBackend();
    } else {
        gBackend = kl::createAAudioBackend();
    }

    bool ok = gBackend->open(cfg, gState);
    if (!ok) {
        std::lock_guard<std::mutex> lk(gState.telMutex);
        KLOGE("nativeOpen failed: %s", gState.tel.errorMsg.c_str());
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

// ---- E3 AudioPlaybackCapture stereo music FIFO (lock-free; never takes lifecycleMutex) ----
JNIEXPORT jint JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativePushMusicPcm(JNIEnv* env, jclass, jshortArray pcm, jint frames) {
    if (!pcm || frames <= 0) return 0;
    const jsize len = env->GetArrayLength(pcm);
    const int n = std::min<int>(frames, int(len / 2));
    if (n <= 0) return 0;
    void* p = env->GetPrimitiveArrayCritical(pcm, nullptr);
    if (!p) return 0;
    const int pushed = gState.pushMusicPcm(static_cast<const int16_t*>(p), n);
    env->ReleasePrimitiveArrayCritical(pcm, p, JNI_ABORT);
    return pushed;
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeSetMusicMixGain(JNIEnv*, jclass, jfloat linearGain) {
    float g = std::isfinite(linearGain) ? linearGain : 1.0f;
    gState.musicGain.store(std::clamp(g, 0.0f, 4.0f), std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeClearMusicPcm(JNIEnv*, jclass) {
    // Consumer-side clear (SPSC-safe): the USB OUT thread drops the backlog on its next URB.
    gState.musicClearReq.store(true, std::memory_order_release);
}

JNIEXPORT jboolean JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeStart(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gState.lifecycleMutex);
    if (!gBackend) return JNI_FALSE;
    const bool ok = gBackend->start();
    if (ok && !gState.startAfs()) KLOGE("AFS analysis thread failed to start (notches disabled)");
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeStop(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gState.lifecycleMutex);
    gState.invalidateTrials();
    stopAllAfs();
    if (gBackend) gBackend->stop();
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeClose(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gState.lifecycleMutex);
    gState.invalidateTrials();
    stopAllAfs();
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
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeSetInputChannelMode(JNIEnv*, jclass, jint mode) {
    gState.inputChannelMode.store(mode, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeSetMic2AndPan(
    JNIEnv*, jclass, jboolean mic2Enabled, jfloat mic2GainDb, jfloat outputPan) {
    const float g2 = std::isfinite(mic2GainDb) ? std::clamp(float(mic2GainDb), -40.f, 48.f) : 0.f;
    const float pan = std::isfinite(outputPan) ? std::clamp(float(outputPan), -1.f, 1.f) : 0.f;
    gState.vocalParams.mic2Enabled.store(mic2Enabled == JNI_TRUE, std::memory_order_relaxed);
    gState.vocalParams.mic2GainDb.store(g2, std::memory_order_relaxed);
    gState.vocalParams.outputPan.store(pan, std::memory_order_relaxed);
    gState.vocalParams.dirtySeq.fetch_add(1, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeGetMic2Meters(JNIEnv* env, jclass, jfloatArray outArr) {
    if (!outArr || env->GetArrayLength(outArr) < 4) return;
    float m[4]{
        gState.in2Peak.load(std::memory_order_relaxed),
        gState.in2Rms.load(std::memory_order_relaxed),
        gState.vocalChain.isGate2Open() ? 1.f : 0.f,
        gState.mic2Active.load(std::memory_order_relaxed) ? 1.f : 0.f
    };
    env->SetFloatArrayRegion(outArr, 0, 4, m);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeSetVocalParams(
    JNIEnv*, jclass,
    jboolean bypassDsp, jfloat micGainDb, jfloat masterGainDb, jfloat dryGainDb,
    jfloat reverbWet, jfloat reverbRoom,
    jfloat slapbackWet, jfloat slapDelayMs, jfloat slapFeedback,
    jfloat hpfHz, jfloat gateThrDb, jboolean gateEnabled,
    jfloat eqPresDb, jfloat eqAirDb,
    jboolean compEnabled, jfloat compThrDb, jfloat compRatio, jfloat compMakeupDb,
    jboolean musicFriendly, jboolean howlGuardOn) {
    auto finiteClamp = [](float v, float lo, float hi, float def) -> float {
        return std::isfinite(v) ? std::clamp(v, lo, hi) : def;
    };
    auto& p = gState.vocalParams;
    p.bypassDsp.store(bypassDsp == JNI_TRUE, std::memory_order_relaxed);
    p.micGainDb.store(finiteClamp(micGainDb, -40.f, 48.f, 6.f), std::memory_order_relaxed);
    p.masterGainDb.store(finiteClamp(masterGainDb, -60.f, 24.f, 0.f), std::memory_order_relaxed);
    p.dryGainDb.store(finiteClamp(dryGainDb, -60.f, 24.f, 0.f), std::memory_order_relaxed);
    p.reverbWet.store(finiteClamp(reverbWet, 0.f, 1.f, 0.f), std::memory_order_relaxed);
    p.reverbRoom.store(finiteClamp(reverbRoom, 0.f, 0.98f, 0.25f), std::memory_order_relaxed);
    p.slapbackWet.store(finiteClamp(slapbackWet, 0.f, 1.f, 0.f), std::memory_order_relaxed);
    p.slapDelayMs.store(finiteClamp(slapDelayMs, 10.f, 290.f, 95.f), std::memory_order_relaxed);
    p.slapFeedback.store(finiteClamp(slapFeedback, 0.f, 0.75f, 0.18f), std::memory_order_relaxed);
    p.hpfHz.store(finiteClamp(hpfHz, 20.f, 600.f, 120.f), std::memory_order_relaxed);
    p.gateThrDb.store(finiteClamp(gateThrDb, -80.f, 0.f, -30.f), std::memory_order_relaxed);
    p.gateEnabled.store(gateEnabled == JNI_TRUE, std::memory_order_relaxed);
    p.eqPresDb.store(finiteClamp(eqPresDb, -18.f, 18.f, 0.f), std::memory_order_relaxed);
    p.eqAirDb.store(finiteClamp(eqAirDb, -18.f, 18.f, 0.f), std::memory_order_relaxed);
    p.compEnabled.store(compEnabled == JNI_TRUE, std::memory_order_relaxed);
    p.compThrDb.store(finiteClamp(compThrDb, -60.f, 0.f, -22.f), std::memory_order_relaxed);
    p.compRatio.store(finiteClamp(compRatio, 1.f, 20.f, 3.2f), std::memory_order_relaxed);
    p.compMakeupDb.store(finiteClamp(compMakeupDb, -12.f, 24.f, 1.5f), std::memory_order_relaxed);
    p.musicFriendly.store(musicFriendly == JNI_TRUE, std::memory_order_relaxed);
    p.howlGuardOn.store(howlGuardOn == JNI_TRUE, std::memory_order_relaxed);
    p.dirtySeq.fetch_add(1, std::memory_order_release);
}

// Car-cabin anti-feedback A/B controls (all 0-latency). Applied on the audio thread at its next callback.
JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeSetAntiFeedbackParams(
    JNIEnv*, jclass,
    jint freqShiftMode, jfloat freqShiftHz, jboolean afsEnabled,
    jboolean cabinLpfOn, jfloat cabinLpfHz, jboolean polarityInvert) {
    auto& p = gState.vocalParams;
    const float shiftHz = std::isfinite(freqShiftHz) ? std::clamp(float(freqShiftHz), 0.5f, 12.0f) : 4.0f;
    const float lpfHz = std::isfinite(cabinLpfHz) ? std::clamp(float(cabinLpfHz), 2000.0f, 18000.0f) : 7000.0f;
    p.freqShiftMode.store(std::clamp(int(freqShiftMode), 0, 2), std::memory_order_relaxed);
    p.freqShiftHz.store(shiftHz, std::memory_order_relaxed);
    p.afsEnabled.store(afsEnabled == JNI_TRUE, std::memory_order_relaxed);
    p.cabinLpfOn.store(cabinLpfOn == JNI_TRUE, std::memory_order_relaxed);
    p.cabinLpfHz.store(lpfHz, std::memory_order_relaxed);
    p.polarityInvert.store(polarityInvert == JNI_TRUE, std::memory_order_relaxed);
    p.dirtySeq.fetch_add(1, std::memory_order_release);
}

// Clears all AFS notches (static + dynamic) on both chains; lock-free, safe while running.
JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeResetAfsNotches(JNIEnv*, jclass) {
    gState.vocalChain.afs.resetNotches();
    gJavaVocalChain.afs.resetNotches();
}

JNIEXPORT jstring JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeGetAfsStatus(JNIEnv* env, jclass) {
    const auto& vc = gUsingJavaVocal.load(std::memory_order_relaxed) ? gJavaVocalChain : gState.vocalChain;
    const std::string s = kl::SharedEngineState::afsStatusString(
        vc.afs, gState.vocalParams.afsEnabled.load(std::memory_order_relaxed));
    return env->NewStringUTF(s.c_str());
}

// P1-7: Lock-free, race-free panic mute (audio thread consumes panicPending & clears reverb safely!)
JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativePanicMute(JNIEnv*, jclass) {
    gState.vocalParams.enabled.store(false, std::memory_order_release);
    gState.vocalParams.panicPending.store(true, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeResetHowl(JNIEnv*, jclass) {
    gState.vocalParams.panicPending.store(false, std::memory_order_relaxed);
    gState.vocalParams.resetHowlPending.store(true, std::memory_order_release);
    gState.vocalChain.howl.muteLatched.store(false, std::memory_order_relaxed);
    gJavaVocalChain.howl.muteLatched.store(false, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeGetMeters(JNIEnv* env, jclass, jfloatArray outArr) {
    if (!outArr) return;
    jsize len = env->GetArrayLength(outArr);
    if (len < 20) return;
    float m[20]{};
    kl::EngineTelemetry t;
    {
        std::lock_guard<std::mutex> lk(gState.telMutex);
        t = gState.tel;
    }
    m[0] = gState.inPeak.load(std::memory_order_relaxed);
    m[1] = gState.inRms.load(std::memory_order_relaxed);
    m[2] = gState.outPeak.load(std::memory_order_relaxed);
    m[3] = gState.outRms.load(std::memory_order_relaxed);
    const auto& vc = gUsingJavaVocal.load(std::memory_order_relaxed) ? gJavaVocalChain : gState.vocalChain;
    m[4] = vc.isGateOpen() ? 1.f : 0.f;
    m[5] = vc.isHowling() ? 1.f : 0.f;
    m[6] = vc.isMuted() ? 1.f : 0.f;
    m[7] = float(t.xrunsIn);
    m[8] = float(t.xrunsOut);
    m[9] = float(t.ringFillMs);
    m[10] = float(t.driftPpm);
    m[11] = float(t.repInMs);
    m[12] = float(t.repOutMs);
    m[13] = t.running ? 1.f : 0.f;
    m[14] = float(gState.usbPktsOk.load(std::memory_order_relaxed));
    m[15] = float(gState.usbPktsErr.load(std::memory_order_relaxed));
    m[16] = gState.inputMixer.chRmsL.load(std::memory_order_relaxed);
    m[17] = gState.inputMixer.chRmsR.load(std::memory_order_relaxed);
    m[18] = float(gState.rtErrorCode.load(std::memory_order_relaxed));
    m[19] = float(t.ringMarginMs);
    env->SetFloatArrayRegion(outArr, 0, 20, m);
}

JNIEXPORT jstring JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeGetTelemetryJson(JNIEnv* env, jclass) {
    kl::EngineTelemetry t;
    kl::EngineConfig cfg;
    int32_t rtError;
    {
        std::lock_guard<std::mutex> lock(gState.lifecycleMutex);
        t = gState.telemetrySnapshot();
        cfg = gState.cfg;
        rtError = gState.rtErrorCode.load(std::memory_order_relaxed);
    }
    std::string js = kl::telemetryToJson(t, cfg, rtError);
    return env->NewStringUTF(js.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeRunSingleLatencyTest(
    JNIEnv* env, jclass,
    jint signalType, jdouble distMeters, jdouble cabinTempC,
    jint chanMask, jfloat txGainDb, jdouble maxLagMs) {
    std::string js = kl::runAcousticTrial(gState, signalType, distMeters, cabinTempC,
                                          chanMask, txGainDb, maxLagMs);
    return env->NewStringUTF(js.c_str());
}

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

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativePrepareJavaVocal(JNIEnv*, jclass, jdouble fs) {
    gUsingJavaVocal.store(true, std::memory_order_relaxed);
    gJavaVocalChain.afs.stop();
    gJavaVocalChain.prepare(fs);
    if (!gJavaVocalChain.afs.start(gJavaVocalChain.sampleRate()))
        KLOGE("AFS analysis thread (Java path) failed to start");
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeProcessJavaVocal(
    JNIEnv* env, jclass, jfloatArray bufArr, jint count) {
    if (!bufArr || count <= 0 || count > env->GetArrayLength(bufArr)) return;
    float* ptr = env->GetFloatArrayElements(bufArr, nullptr);
    if (!ptr) return;
    gState.updateInMeters(ptr, count);
    gJavaVocalChain.syncParams(gState.vocalParams);
    for (int i = 0; i < count; ++i) ptr[i] = gJavaVocalChain.process(ptr[i]);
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

// ---------------- Live vocal remover (separate 48 kHz replay path; 0 ms on F1) ----------------

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeVocalRemoverReset(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gVrMutex);
    vocalRemover().reset();
}

JNIEXPORT void JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeVocalRemoverSetPct(JNIEnv*, jclass, jfloat pct) {
    vocalRemover().setPct(pct); // lock-free
}

JNIEXPORT jint JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeVocalRemoverProcess(
    JNIEnv* env, jclass, jshortArray inStereo, jint inFrames, jshortArray outStereo) {
    if (!inStereo || !outStereo || inFrames <= 0) return 0;
    const jsize inLen = env->GetArrayLength(inStereo);
    const jsize outLen = env->GetArrayLength(outStereo);
    const int frames = std::min<int>(inFrames, int(inLen / 2));
    const int outCap = int(outLen / 2);
    if (frames <= 0 || outCap <= 0) return 0;

    // Use GetShortArrayRegion / SetShortArrayRegion into preallocated buffers under gVrMutex
    // so ART garbage collection is NEVER pinned across 2048-pt FFTs!
    std::lock_guard<std::mutex> lock(gVrMutex);
    const size_t inSamples = size_t(frames) * 2;
    const size_t outCapSamples = size_t(outCap) * 2;
    if (gVrInScratch.size() < inSamples) gVrInScratch.resize(inSamples);
    if (gVrOutScratch.size() < outCapSamples) gVrOutScratch.resize(outCapSamples);

    env->GetShortArrayRegion(inStereo, 0, jsize(inSamples), reinterpret_cast<jshort*>(gVrInScratch.data()));
    if (env->ExceptionCheck()) return 0;

    const int n = vocalRemover().processInterleavedI16(
        gVrInScratch.data(), frames, gVrOutScratch.data(), outCap);
    if (n > 0) {
        env->SetShortArrayRegion(outStereo, 0, jsize(n * 2), reinterpret_cast<const jshort*>(gVrOutScratch.data()));
    }
    return n;
}

JNIEXPORT jboolean JNICALL
Java_com_dudu_karaokelab_audio_NativeAudioEngine_nativeVocalRemoverIsMonoBypassed(JNIEnv*, jclass) {
    return vocalRemover().isMonoBypassed() ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"
