#include "engine_base.h"
#include <aaudio/AAudio.h>
#include <memory>
#include <sys/syscall.h>
#include <unistd.h>

namespace kl {

class AAudioBackend : public IAudioBackend {
public:
    ~AAudioBackend() override { close(); }

    bool open(const EngineConfig& cfg, SharedEngineState& st) override {
        close();
        st_ = &st;
        cfg_ = cfg;
        const int64_t t0 = nowMonoNs();

        auto& testApi = AAudioTestingApi::get();
        {
            std::lock_guard<std::mutex> lk(st.telMutex);
            st.tel = EngineTelemetry{};
            st.tel.backendName = (cfg.topology == TOPO_FULL_DUPLEX) ? "AAudio (Full-Duplex)" : "AAudio (Dual-CB)";
            st.tel.mmapApiAvailable = (testApi.isMMapUsed != nullptr);
        }

        int effectiveMmap = cfg.mmapPolicy;
        if (testApi.mmapServiceDead.load(std::memory_order_relaxed) && effectiveMmap == 2) {
            effectiveMmap = 1; // NEVER — avoid 25s media.aaudio binder timeout!
        }
        if (testApi.setMMapPolicy && effectiveMmap >= 1 && effectiveMmap <= 3) {
            testApi.setMMapPolicy(effectiveMmap);
        }

        const int64_t tOut0 = nowMonoNs();
        outStream_ = openOneStream(AAUDIO_DIRECTION_OUTPUT, cfg.outDeviceId, cfg.sampleRate,
                                   cfg.outChannels, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                   cfg.perfMode, cfg.sharingMode, false,
                                   &AAudioBackend::outCallback, this);
        if (outStream_ && effectiveMmap == 2 && (nowMonoNs() - tOut0) > 3000000000LL) {
            if (!testApi.isMMapUsed || !testApi.isMMapUsed(outStream_)) {
                KLOGW("media.aaudio binder timed out -> latching MMAP_NEVER for instant opens!");
                testApi.mmapServiceDead.store(true, std::memory_order_relaxed);
                if (testApi.setMMapPolicy) testApi.setMMapPolicy(1);
            }
        }
        // DUDU7 / Unisoc FAST unlock: if LOW_LATENCY was downgraded to NONE because HAL lacks RAW (0x100),
        // retry with AAUDIO_SESSION_ID_ALLOCATE so AAudio drops RAW and requests pure AUDIO_OUTPUT_FLAG_FAST (0x4)!
        if (outStream_ && cfg.perfMode == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY
            && AAudioStream_getPerformanceMode(outStream_) != AAUDIO_PERFORMANCE_MODE_LOW_LATENCY) {
            KLOGI("AAudio OUT denied FAST (likely RAW mismatch) -> retrying with SESSION_ID_ALLOCATE (pure FAST)...");
            AAudioStream* fastOut = openOneStream(AAUDIO_DIRECTION_OUTPUT, cfg.outDeviceId, cfg.sampleRate,
                                                  cfg.outChannels, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                                  cfg.perfMode, cfg.sharingMode, true,
                                                  &AAudioBackend::outCallback, this);
            if (fastOut) {
                if (AAudioStream_getPerformanceMode(fastOut) == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY
                    || AAudioStream_getFramesPerBurst(fastOut) < AAudioStream_getFramesPerBurst(outStream_)) {
                    KLOGI("AAudio OUT pure-FAST succeeded! perf=%d burst=%d",
                          AAudioStream_getPerformanceMode(fastOut), AAudioStream_getFramesPerBurst(fastOut));
                    AAudioStream_close(outStream_);
                    outStream_ = fastOut;
                } else {
                    AAudioStream_close(fastOut);
                }
            }
        }
        if (!outStream_) {
            std::lock_guard<std::mutex> lk(st.telMutex);
            st.tel.errorMsg = "AAudio output open failed: " + lastErr_;
            return false;
        }

        const int outRate = AAudioStream_getSampleRate(outStream_);
        const int outBurst = AAudioStream_getFramesPerBurst(outStream_);
        const int outCap = AAudioStream_getBufferCapacityInFrames(outStream_);
        if (cfg.bufferBursts > 0 && outBurst > 0) {
            int reqBuf = std::min(outCap, cfg.bufferBursts * outBurst);
            AAudioStream_setBufferSizeInFrames(outStream_, reqBuf);
        }

        // Allow explicit input-only rate via negative sampleRate (e.g. -32000 => native output + 32k input to test Unisoc NR off!)
        const int reqOutRate = (cfg.sampleRate > 0) ? cfg.sampleRate : 0;
        const int inRateReq = (cfg.sampleRate < 0) ? (-cfg.sampleRate)
            : ((cfg.sampleRate == 0 && cfg.topology == TOPO_FULL_DUPLEX) ? outRate : reqOutRate);
        AAudioStream_dataCallback inCb = (cfg.topology == TOPO_FULL_DUPLEX) ? nullptr : &AAudioBackend::inCallback;
        inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, inRateReq,
                                  cfg.inChannels, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                  cfg.perfMode, cfg.sharingMode, false,
                                  inCb, this);
        if (!inStream_) {
            inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, AAUDIO_UNSPECIFIED,
                                      AAUDIO_UNSPECIFIED, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                      cfg.perfMode, cfg.sharingMode, false,
                                      inCb, this);
        }
        // DUDU7 / Unisoc FAST-IN unlock: if LOW_LATENCY was denied because HAL recognition input has FAST (0x1)
        // without RAW (0x4) and PCM_16_BIT only, CLOSE inStream_ first (prevents maxOpenCount=1 preemption / -899!),
        // then retry with SESSION_ID_ALLOCATE + PCM_I16 + 48kHz (or inRateReq)!
        if (inStream_ && cfg.perfMode == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY
            && AAudioStream_getPerformanceMode(inStream_) != AAUDIO_PERFORMANCE_MODE_LOW_LATENCY) {
            int tryInRate = (inRateReq > 0) ? inRateReq : 48000;
            KLOGI("AAudio IN denied FAST (likely RAW mismatch) -> closing & retrying with SESSION_ID_ALLOCATE + I16 @ %d Hz...", tryInRate);
            AAudioStream_close(inStream_);
            inStream_ = nullptr;
            inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, tryInRate,
                                      cfg.inChannels, AAUDIO_FORMAT_PCM_I16, cfg.inputPreset, cfg.outputUsage,
                                      cfg.perfMode, cfg.sharingMode, true,
                                      inCb, this);
            if (inStream_) {
                KLOGI("AAudio IN pure-FAST reopen: perf=%d rate=%d burst=%d",
                      AAudioStream_getPerformanceMode(inStream_), AAudioStream_getSampleRate(inStream_),
                      AAudioStream_getFramesPerBurst(inStream_));
            } else {
                // Fallback to original request if I16 reopen failed
                inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, inRateReq,
                                          cfg.inChannels, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                          cfg.perfMode, cfg.sharingMode, false,
                                          inCb, this);
            }
        }
        if (!inStream_) {
            std::lock_guard<std::mutex> lk(st.telMutex);
            st.tel.errorMsg = "AAudio input open failed: " + lastErr_;
            close();
            return false;
        }

        outRate_ = outRate;
        inRate_ = AAudioStream_getSampleRate(inStream_);
        outCh_ = AAudioStream_getChannelCount(outStream_);
        inCh_ = AAudioStream_getChannelCount(inStream_);
        outFmt_ = AAudioStream_getFormat(outStream_);
        inFmt_ = AAudioStream_getFormat(inStream_);
        outBurst_ = outBurst;
        inBurst_ = AAudioStream_getFramesPerBurst(inStream_);

        // P1-6: Mode A requires matching rate AND burst; fallback cleanly to Mode B otherwise!
        if (cfg_.topology == TOPO_FULL_DUPLEX && (outRate_ != inRate_ || inBurst_ != outBurst_)) {
            KLOGW("AAudio Mode A mismatch (rate %d/%d burst %d/%d) -> Mode B", inRate_, outRate_, inBurst_, outBurst_);
            AAudioStream_close(inStream_);
            inStream_ = nullptr;
            cfg_.topology = TOPO_DUAL_CALLBACK;
            st.cfg.topology = TOPO_DUAL_CALLBACK;
            {
                std::lock_guard<std::mutex> lk(st.telMutex);
                st.tel.backendName = "AAudio (Dual-CB, auto-fallback)";
            }
            inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, (inRateReq > 0 ? inRateReq : 48000),
                                      cfg.inChannels, AAUDIO_FORMAT_PCM_I16, cfg.inputPreset, cfg.outputUsage,
                                      cfg.perfMode, cfg.sharingMode, true,
                                      &AAudioBackend::inCallback, this);
            if (!inStream_) {
                inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, AAUDIO_UNSPECIFIED,
                                          AAUDIO_UNSPECIFIED, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                          cfg.perfMode, cfg.sharingMode, false,
                                          &AAudioBackend::inCallback, this);
            }
            if (!inStream_) {
                std::lock_guard<std::mutex> lk(st.telMutex);
                st.tel.errorMsg = "AAudio input reopen failed";
                close();
                return false;
            }
            inRate_ = AAudioStream_getSampleRate(inStream_);
            inCh_ = AAudioStream_getChannelCount(inStream_);
            inFmt_ = AAudioStream_getFormat(inStream_);
            inBurst_ = AAudioStream_getFramesPerBurst(inStream_);
        }

        maxFrames_ = std::max({outBurst_ * 8, inBurst_ * 8, 4096});
        inFloatInterleaved_.assign(size_t(maxFrames_ * std::max(inCh_, 2)), 0.f);
        inMonoScratch_.assign(size_t(maxFrames_), 0.f);
        outMonoScratch_.assign(size_t(maxFrames_), 0.f);
        inRawScratch_.assign(size_t(maxFrames_ * std::max(inCh_, 2) * 4), 0);

        {
            std::lock_guard<std::mutex> lk(st.telMutex);
            st.tel.open = true;
            st.tel.openMs = double(nowMonoNs() - t0) * 1e-6;
            st.tel.actualRateIn = inRate_;
            st.tel.actualRateOut = outRate_;
            st.tel.actualBurstIn = inBurst_;
            st.tel.actualBurstOut = outBurst_;
            st.tel.actualBufIn = AAudioStream_getBufferSizeInFrames(inStream_);
            st.tel.actualBufOut = AAudioStream_getBufferSizeInFrames(outStream_);
            st.tel.actualCapIn = AAudioStream_getBufferCapacityInFrames(inStream_);
            st.tel.actualCapOut = outCap;
            st.tel.actualPerfIn = AAudioStream_getPerformanceMode(inStream_);
            st.tel.actualPerfOut = AAudioStream_getPerformanceMode(outStream_);
            st.tel.actualSharingIn = AAudioStream_getSharingMode(inStream_);
            st.tel.actualSharingOut = AAudioStream_getSharingMode(outStream_);
            st.tel.actualFormatIn = inFmt_;
            st.tel.actualFormatOut = outFmt_;
            st.tel.actualChIn = inCh_;
            st.tel.actualChOut = outCh_;
            st.tel.actualDeviceIn = AAudioStream_getDeviceId(inStream_);
            st.tel.actualDeviceOut = AAudioStream_getDeviceId(outStream_);
            st.tel.actualPreset = AAudioStream_getInputPreset(inStream_);
            st.tel.actualUsage = AAudioStream_getUsage(outStream_);
            if (testApi.isMMapUsed) {
                st.tel.mmapIn = testApi.isMMapUsed(inStream_);
                st.tel.mmapOut = testApi.isMMapUsed(outStream_);
            } else {
                st.tel.mmapIn = (st.tel.actualSharingIn == AAUDIO_SHARING_MODE_EXCLUSIVE);
                st.tel.mmapOut = (st.tel.actualSharingOut == AAUDIO_SHARING_MODE_EXCLUSIVE);
            }
        }

        // P0-3: Min-fill servo uses a tight margin (~1 ms), NOT max(in,out)+48!
        const double marginFrames = std::max(24.0, double(cfg.ringMarginMs) * 1e-3 * double(inRate_));
        st.resetRuntime(double(inRate_), double(outRate_), marginFrames, double(inBurst_));
        fdDrained_ = false;
        fdWarmupCbs_ = 0;
        tunerK_ = std::max(1, cfg.bufferBursts);
        tunerLastXruns_ = 0;
        tunerStableTicks_ = 0;
        return true;
    }

    bool start() override {
        if (!inStream_ || !outStream_ || !st_) return false;
        adpfTidCaptured_.store(false, std::memory_order_relaxed);
        outTid_.store(0, std::memory_order_relaxed);

        aaudio_result_t r1 = AAudioStream_requestStart(inStream_);
        if (r1 != AAUDIO_OK) {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.errorMsg = std::string("AAudio in start failed: ") + AAudio_convertResultToText(r1);
            return false;
        }
        aaudio_result_t r2 = AAudioStream_requestStart(outStream_);
        if (r2 != AAUDIO_OK) {
            AAudioStream_requestStop(inStream_);
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.errorMsg = std::string("AAudio out start failed: ") + AAudio_convertResultToText(r2);
            return false;
        }
        running_.store(true, std::memory_order_release);
        {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.running = true;
        }
        telemStop_.store(false, std::memory_order_relaxed);
        telemThread_ = std::thread(&AAudioBackend::telemetryLoop, this);
        return true;
    }

    void stop() override {
        running_.store(false, std::memory_order_release);
        telemStop_.store(true, std::memory_order_release);
        if (telemThread_.joinable()) telemThread_.join();
        if (outStream_) AAudioStream_requestStop(outStream_);
        if (inStream_) AAudioStream_requestStop(inStream_);
        if (st_) {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.running = false;
        }
    }

    void close() override {
        stop();
        if (outStream_) { AAudioStream_close(outStream_); outStream_ = nullptr; }
        if (inStream_) { AAudioStream_close(inStream_); inStream_ = nullptr; }
        adpf_.close(); // Close ADPF only AFTER streams are closed so callback cannot race!
        if (st_) {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.open = false;
        }
    }

    void pollTelemetry(SharedEngineState& st) override {
        if (!outStream_ || !inStream_ || !running_.load(std::memory_order_acquire)) return;
        const int64_t now = nowMonoNs();
        int64_t pos = 0, tNs = 0;
        double repOut = -1.0, repIn = -1.0;
        bool hasOutTs = false, hasInTs = false;

        if (AAudioStream_getTimestamp(outStream_, CLOCK_MONOTONIC, &pos, &tNs) == AAUDIO_OK && tNs > 0) {
            st.txHwLog.push({pos, tNs});
            double hwNow = double(pos) + double(now - tNs) * double(outRate_) * 1e-9;
            double rep = (double(AAudioStream_getFramesWritten(outStream_)) - hwNow) * 1000.0 / double(outRate_);
            if (rep > 0.0 && rep < 500.0) { repOut = rep; hasOutTs = true; }
        }
        if (AAudioStream_getTimestamp(inStream_, CLOCK_MONOTONIC, &pos, &tNs) == AAUDIO_OK && tNs > 0) {
            st.rxHwLog.push({pos, tNs});
            double capNow = double(pos) + double(now - tNs) * double(inRate_) * 1e-9;
            double rep = (capNow - double(AAudioStream_getFramesRead(inStream_))) * 1000.0 / double(inRate_);
            if (rep >= 0.0 && rep < 500.0) { repIn = rep; hasInTs = true; }
        }

        std::lock_guard<std::mutex> lk(st.telMutex);
        if (hasOutTs) { st.tel.repOutMs = repOut; st.tel.tsSourceOut = "hal"; }
        if (hasInTs) { st.tel.repInMs = repIn; st.tel.tsSourceIn = "hal"; }
        st.tel.xrunsOut = AAudioStream_getXRunCount(outStream_);
        st.tel.xrunsIn = AAudioStream_getXRunCount(inStream_);
        st.tel.actualBufOut = AAudioStream_getBufferSizeInFrames(outStream_);
        st.tel.ringFillMs = 1000.0 * double(st.liveRing.availableToRead()) / std::max(1, inRate_);
        st.tel.ringMarginMs = 1000.0 * st.resampler.margin / std::max(1, inRate_);
        st.tel.driftPpm = (st.resampler.lastRatio / std::max(1e-9, st.resampler.baseRatio) - 1.0) * 1e6;
        st.tel.cbMaxWorkMs = st.cbMaxWorkMs.load(std::memory_order_relaxed);
        st.tel.adpfActive = (adpf_.session != nullptr);
    }

private:
    AAudioStream* openOneStream(aaudio_direction_t dir, int deviceId, int rate, int ch,
                                int fmt, int preset, int usage, int perfMode, int sharingMode,
                                bool allocSessionId, AAudioStream_dataCallback cb, void* user) {
        AAudioStreamBuilder* b = nullptr;
        aaudio_result_t r = AAudio_createStreamBuilder(&b);
        if (r != AAUDIO_OK || !b) {
            lastErr_ = AAudio_convertResultToText(r);
            return nullptr;
        }
        AAudioStreamBuilder_setDirection(b, dir);
        if (deviceId > 0) AAudioStreamBuilder_setDeviceId(b, deviceId);
        AAudioStreamBuilder_setPerformanceMode(b, perfMode);
        AAudioStreamBuilder_setSharingMode(b, sharingMode);
        AAudioStreamBuilder_setFormat(b, fmt);
        if (ch > 0) AAudioStreamBuilder_setChannelCount(b, ch);
        if (rate > 0) AAudioStreamBuilder_setSampleRate(b, rate);
        // When HAL declares FAST without RAW (like DUDU7/Unisoc!), SESSION_ID_ALLOCATE drops RAW so FAST is granted!
        if (allocSessionId) {
            AAudioStreamBuilder_setSessionId(b, AAUDIO_SESSION_ID_ALLOCATE);
        }
        if (dir == AAUDIO_DIRECTION_OUTPUT) {
            AAudioStreamBuilder_setUsage(b, usage);
            AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MUSIC);
            AAudioStreamBuilder_setAllowedCapturePolicy(b, AAUDIO_ALLOW_CAPTURE_BY_NONE);
        } else {
            AAudioStreamBuilder_setInputPreset(b, preset);
        }
        if (cb) AAudioStreamBuilder_setDataCallback(b, cb, user);
        AAudioStreamBuilder_setErrorCallback(b, &AAudioBackend::onError, user);

        AAudioStream* s = nullptr;
        r = AAudioStreamBuilder_openStream(b, &s);
        AAudioStreamBuilder_delete(b);
        if (r != AAUDIO_OK) {
            lastErr_ = AAudio_convertResultToText(r);
            return nullptr;
        }
        return s;
    }

    // P0-7 & P1-7: Lock-free atomic disconnect signal (never mutate std::string on error callback!)
    static void onError(AAudioStream* s, void* user, aaudio_result_t err) {
        auto* self = static_cast<AAudioBackend*>(user);
        KLOGW("AAudio error callback: %s (%d)", AAudio_convertResultToText(err), err);
        if (self && self->st_) {
            self->st_->rtErrorCode.store(int32_t(err), std::memory_order_release);
        }
    }

    inline void convertInputToMono(const void* src, int fmt, int ch, float* dst, int n) {
        const int mode = st_->inputChannelMode.load(std::memory_order_relaxed);
        if (fmt == AAUDIO_FORMAT_PCM_FLOAT) {
            st_->inputMixer.mixInterleavedFloat(static_cast<const float*>(src), n, ch, mode, dst);
        } else {
            const int16_t* s = static_cast<const int16_t*>(src);
            constexpr float inv = 1.0f / 32768.0f;
            const int total = n * ch;
            for (int i = 0; i < total; ++i) inFloatInterleaved_[size_t(i)] = float(s[i]) * inv;
            st_->inputMixer.mixInterleavedFloat(inFloatInterleaved_.data(), n, ch, mode, dst);
        }
    }

    static inline void writeMonoToOut(const float* mono, void* dst, int fmt, int ch, int n, int chanMask) {
        if (fmt == AAUDIO_FORMAT_PCM_FLOAT) {
            float* out = static_cast<float*>(dst);
            for (int i = 0; i < n; ++i) {
                const float v = mono[i];
                for (int c = 0; c < ch; ++c) out[i * ch + c] = (chanMask & (1 << std::min(c, 1))) ? v : 0.f;
            }
        } else {
            int16_t* out = static_cast<int16_t*>(dst);
            for (int i = 0; i < n; ++i) {
                float v = std::clamp(mono[i], -1.f, 1.f);
                int16_t s = int16_t(std::lrintf(v * 32767.f));
                for (int c = 0; c < ch; ++c) out[i * ch + c] = (chanMask & (1 << std::min(c, 1))) ? s : 0;
            }
        }
    }

    static aaudio_data_callback_result_t inCallback(AAudioStream* s, void* user, void* audioData, int32_t numFrames) {
        auto* self = static_cast<AAudioBackend*>(user);
        auto* st = self->st_;
        const int64_t tEntry = nowMonoNs();
        const int n = std::min(numFrames, self->maxFrames_);
        const int64_t N = st->rxFrames.load(std::memory_order_relaxed);
        st->rxCbLog.push({N, n, tEntry});

        self->convertInputToMono(audioData, self->inFmt_, self->inCh_, self->inMonoScratch_.data(), n);
        st->captureRing.writeMono(self->inMonoScratch_.data(), n, N);
        st->liveRing.write(self->inMonoScratch_.data(), size_t(n));
        st->updateInMeters(self->inMonoScratch_.data(), n);
        st->rxFrames.store(N + n, std::memory_order_relaxed);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    static aaudio_data_callback_result_t outCallback(AAudioStream* s, void* user, void* audioData, int32_t numFrames) {
        auto* self = static_cast<AAudioBackend*>(user);
        auto* st = self->st_;
        const int64_t tEntry = nowMonoNs();
        if (!self->adpfTidCaptured_.exchange(true, std::memory_order_relaxed)) {
            self->outTid_.store(int32_t(syscall(SYS_gettid)), std::memory_order_release);
        }

        const int n = std::min(numFrames, self->maxFrames_);
        const int64_t N = st->txFrames.load(std::memory_order_relaxed);
        st->txCbLog.push({N, n, tEntry});

        float* monoOut = self->outMonoScratch_.data();
        const bool testing = st->testActive.load(std::memory_order_acquire);

        if (self->cfg_.topology == TOPO_FULL_DUPLEX) {
            const int64_t rxN = st->rxFrames.load(std::memory_order_relaxed);
            if (!self->fdDrained_) {
                int loops = 0;
                while (loops++ < 16) {
                    aaudio_result_t rd = AAudioStream_read(self->inStream_, self->inRawScratch_.data(), n, 0);
                    if (rd <= 0) break;
                }
                if (++self->fdWarmupCbs_ >= 4) self->fdDrained_ = true;
                std::memset(monoOut, 0, sizeof(float) * size_t(n));
                writeMonoToOut(monoOut, audioData, self->outFmt_, self->outCh_, n, 3);
                st->txFrames.store(N + n, std::memory_order_relaxed);
                return AAUDIO_CALLBACK_RESULT_CONTINUE;
            }

            // Keep input backlog tight (<= n + inBurst)
            int64_t avail = AAudioStream_getFramesWritten(self->inStream_) - AAudioStream_getFramesRead(self->inStream_);
            if (avail > int64_t(n) + int64_t(self->inBurst_)) {
                int drop = std::min(int(avail - n), self->maxFrames_);
                if (drop > 0) AAudioStream_read(self->inStream_, self->inRawScratch_.data(), drop, 0);
            }

            aaudio_result_t rd = AAudioStream_read(self->inStream_, self->inRawScratch_.data(), n, 0);
            if (rd > 0) {
                self->convertInputToMono(self->inRawScratch_.data(), self->inFmt_, self->inCh_, self->inMonoScratch_.data(), int(rd));
                if (rd < n) {
                    std::memset(self->inMonoScratch_.data() + rd, 0, sizeof(float) * size_t(n - rd));
                    st->fullDuplexGlitch.store(true, std::memory_order_relaxed);
                }
            } else {
                std::memset(self->inMonoScratch_.data(), 0, sizeof(float) * size_t(n));
                st->fullDuplexGlitch.store(true, std::memory_order_relaxed);
            }

            st->rxCbLog.push({rxN, n, tEntry});
            st->captureRing.writeMono(self->inMonoScratch_.data(), n, rxN);
            st->updateInMeters(self->inMonoScratch_.data(), n);
            st->rxFrames.store(rxN + n, std::memory_order_relaxed);

            if (testing) {
                st->renderChirpMono(monoOut, n, N, rxN);
            } else {
                st->vocalChain.syncParams(st->vocalParams);
                for (int i = 0; i < n; ++i) monoOut[i] = st->vocalChain.process(self->inMonoScratch_[size_t(i)]);
            }
        } else {
            if (testing) {
                st->renderChirpMono(monoOut, n, N, -1);
            } else {
                st->resampler.process(st->liveRing, monoOut, n, double(self->outRate_));
                st->vocalChain.syncParams(st->vocalParams);
                for (int i = 0; i < n; ++i) monoOut[i] = st->vocalChain.process(monoOut[i]);
            }
        }

        const int mask = testing ? st->chirpChanMask.load(std::memory_order_relaxed) : 3;
        writeMonoToOut(monoOut, audioData, self->outFmt_, self->outCh_, n, mask);
        st->updateOutMeters(monoOut, n);
        st->txFrames.store(N + n, std::memory_order_relaxed);

        const int64_t workNs = nowMonoNs() - tEntry;
        self->adpf_.reportWork(workNs);
        float workMs = float(workNs) * 1e-6f;
        float prevMax = st->cbMaxWorkMs.load(std::memory_order_relaxed);
        if (workMs > prevMax) st->cbMaxWorkMs.store(workMs, std::memory_order_relaxed);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    void telemetryLoop() {
        while (!telemStop_.load(std::memory_order_acquire)) {
            int32_t tid = outTid_.load(std::memory_order_acquire);
            if (tid > 0 && !adpf_.created.load(std::memory_order_relaxed) && outBurst_ > 0 && outRate_ > 0) {
                int64_t targetNs = int64_t(1e9 * double(outBurst_) / double(outRate_));
                adpf_.initForThread(tid, targetNs);
            }
            if (st_) {
                pollTelemetry(*st_);
                if (cfg_.autoTuneXruns && outStream_ && outBurst_ > 0) {
                    int32_t xr = AAudioStream_getXRunCount(outStream_);
                    int kMax = std::max(1, AAudioStream_getBufferCapacityInFrames(outStream_) / outBurst_);
                    if (xr > tunerLastXruns_) {
                        tunerK_ = std::min(tunerK_ + 1, kMax);
                        AAudioStream_setBufferSizeInFrames(outStream_, tunerK_ * outBurst_);
                        tunerLastXruns_ = xr;
                        tunerStableTicks_ = 0;
                    } else if (++tunerStableTicks_ >= 600 && tunerK_ > 1) { // 30s clean -> decay back -1 burst
                        tunerK_--;
                        AAudioStream_setBufferSizeInFrames(outStream_, tunerK_ * outBurst_);
                        tunerStableTicks_ = 0;
                    }
                }
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }
    }

    SharedEngineState* st_ = nullptr;
    EngineConfig cfg_{};
    AAudioStream* inStream_ = nullptr;
    AAudioStream* outStream_ = nullptr;
    int inRate_ = 48000, outRate_ = 48000;
    int inCh_ = 1, outCh_ = 2;
    int inFmt_ = AAUDIO_FORMAT_PCM_FLOAT, outFmt_ = AAUDIO_FORMAT_PCM_FLOAT;
    int inBurst_ = 192, outBurst_ = 192;
    int maxFrames_ = 4096;
    std::string lastErr_;
    std::vector<float> inFloatInterleaved_;
    std::vector<float> inMonoScratch_;
    std::vector<float> outMonoScratch_;
    std::vector<uint8_t> inRawScratch_;
    bool fdDrained_ = false;
    int fdWarmupCbs_ = 0;
    int tunerK_ = 2;
    int32_t tunerLastXruns_ = 0;
    int tunerStableTicks_ = 0;

    std::atomic<bool> running_{false};
    std::atomic<bool> telemStop_{false};
    std::atomic<bool> adpfTidCaptured_{false};
    std::atomic<int32_t> outTid_{0};
    AdpfHelper adpf_{};
    std::thread telemThread_;
};

std::shared_ptr<IAudioBackend> createAAudioBackend() {
    return std::make_shared<AAudioBackend>();
}

} // namespace kl
