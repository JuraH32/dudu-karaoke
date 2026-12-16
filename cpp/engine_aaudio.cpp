#include "engine_base.h"
#include <aaudio/AAudio.h>
#include <unistd.h>
#include <sys/syscall.h>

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
        st.tel = EngineTelemetry{};
        st.tel.backendName = (cfg.topology == TOPO_FULL_DUPLEX) ? "AAudio (Full-Duplex)" : "AAudio (Dual-CB)";
        st.tel.mmapApiAvailable = (testApi.isMMapUsed != nullptr);

        if (testApi.setMMapPolicy && cfg.mmapPolicy >= 1 && cfg.mmapPolicy <= 3) {
            testApi.setMMapPolicy(cfg.mmapPolicy);
        }

        // Open OUTPUT stream first (to learn native rate if unspecified)
        outStream_ = openOneStream(AAUDIO_DIRECTION_OUTPUT, cfg.outDeviceId, cfg.sampleRate,
                                   cfg.outChannels, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                   cfg.perfMode, cfg.sharingMode,
                                   &AAudioBackend::outCallback, this);
        if (!outStream_) {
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

        // Open INPUT stream: in Mode A (full duplex) open WITHOUT callback; in Mode B WITH callback
        const int inRateReq = (cfg.sampleRate == 0 && cfg.topology == TOPO_FULL_DUPLEX) ? outRate : cfg.sampleRate;
        AAudioStream_dataCallback inCb = (cfg.topology == TOPO_FULL_DUPLEX) ? nullptr : &AAudioBackend::inCallback;
        inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, inRateReq,
                                  cfg.inChannels, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                  cfg.perfMode, cfg.sharingMode,
                                  inCb, this);
        if (!inStream_) {
            // Retry input with UNSPECIFIED rate/channels if strict match failed
            inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, AAUDIO_UNSPECIFIED,
                                      AAUDIO_UNSPECIFIED, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                      cfg.perfMode, cfg.sharingMode,
                                      inCb, this);
        }
        if (!inStream_) {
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

        // Mode A requires matching sample rates; fallback cleanly to Mode B if mismatched
        if (cfg_.topology == TOPO_FULL_DUPLEX && outRate_ != inRate_) {
            KLOGW("AAudio Mode A rate mismatch (%d vs %d); switching to Mode B", inRate_, outRate_);
            AAudioStream_close(inStream_);
            inStream_ = nullptr;
            cfg_.topology = TOPO_DUAL_CALLBACK;
            st.cfg.topology = TOPO_DUAL_CALLBACK;
            st.tel.backendName = "AAudio (Dual-CB, rate-mismatch)";
            inStream_ = openOneStream(AAUDIO_DIRECTION_INPUT, cfg.inDeviceId, AAUDIO_UNSPECIFIED,
                                      cfg.inChannels, cfg.format, cfg.inputPreset, cfg.outputUsage,
                                      cfg.perfMode, cfg.sharingMode,
                                      &AAudioBackend::inCallback, this);
            if (!inStream_) {
                st.tel.errorMsg = "AAudio input reopen failed";
                close();
                return false;
            }
            inRate_ = AAudioStream_getSampleRate(inStream_);
            inCh_ = AAudioStream_getChannelCount(inStream_);
            inFmt_ = AAudioStream_getFormat(inStream_);
            inBurst_ = AAudioStream_getFramesPerBurst(inStream_);
        }

        // Preallocate scratch buffers (no allocation in callbacks!)
        maxFrames_ = std::max({outBurst_ * 8, inBurst_ * 8, 4096});
        inMonoScratch_.assign(size_t(maxFrames_), 0.f);
        outMonoScratch_.assign(size_t(maxFrames_), 0.f);
        inRawScratch_.assign(size_t(maxFrames_ * std::max(inCh_, 2) * 4), 0);

        // Fill telemetry with ACTUAL negotiated properties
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

        const double targetFill = std::max(double(inBurst_), double(outBurst_)) + 48.0;
        st.resetRuntime(double(inRate_), double(outRate_), targetFill);
        fdDrained_ = false;
        fdWarmupCbs_ = 0;
        tunerK_ = std::max(1, cfg.bufferBursts);
        tunerLastXruns_ = 0;
        return true;
    }

    bool start() override {
        if (!inStream_ || !outStream_ || !st_) return false;
        aaudio_result_t r1 = AAudioStream_requestStart(inStream_);
        if (r1 != AAUDIO_OK) {
            st_->tel.errorMsg = std::string("AAudio in start failed: ") + AAudio_convertResultToText(r1);
            return false;
        }
        aaudio_result_t r2 = AAudioStream_requestStart(outStream_);
        if (r2 != AAUDIO_OK) {
            AAudioStream_requestStop(inStream_);
            st_->tel.errorMsg = std::string("AAudio out start failed: ") + AAudio_convertResultToText(r2);
            return false;
        }
        running_.store(true, std::memory_order_release);
        st_->tel.running = true;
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
        if (st_) st_->tel.running = false;
        adpf_.close();
    }

    void close() override {
        stop();
        if (outStream_) { AAudioStream_close(outStream_); outStream_ = nullptr; }
        if (inStream_) { AAudioStream_close(inStream_); inStream_ = nullptr; }
        if (st_) st_->tel.open = false;
    }

    void pollTelemetry(SharedEngineState& st) override {
        if (!outStream_ || !inStream_ || !running_.load(std::memory_order_acquire)) return;
        const int64_t now = nowMonoNs();
        int64_t pos = 0, tNs = 0;
        if (AAudioStream_getTimestamp(outStream_, CLOCK_MONOTONIC, &pos, &tNs) == AAUDIO_OK && tNs > 0) {
            st.txHwLog.push({pos, tNs});
            double hwNow = double(pos) + double(now - tNs) * double(outRate_) * 1e-9;
            double rep = (double(AAudioStream_getFramesWritten(outStream_)) - hwNow) * 1000.0 / double(outRate_);
            if (rep > 0.0 && rep < 500.0) {
                st.tel.repOutMs = rep;
                st.tel.tsSourceOut = "hal";
            }
        }
        if (AAudioStream_getTimestamp(inStream_, CLOCK_MONOTONIC, &pos, &tNs) == AAUDIO_OK && tNs > 0) {
            st.rxHwLog.push({pos, tNs});
            double capNow = double(pos) + double(now - tNs) * double(inRate_) * 1e-9;
            double rep = (capNow - double(AAudioStream_getFramesRead(inStream_))) * 1000.0 / double(inRate_);
            if (rep >= 0.0 && rep < 500.0) {
                st.tel.repInMs = rep;
                st.tel.tsSourceIn = "hal";
            }
        }
        st.tel.xrunsOut = AAudioStream_getXRunCount(outStream_);
        st.tel.xrunsIn = AAudioStream_getXRunCount(inStream_);
        st.tel.actualBufOut = AAudioStream_getBufferSizeInFrames(outStream_);
        st.tel.ringFillMs = 1000.0 * double(st.liveRing.availableToRead()) / std::max(1, inRate_);
        st.tel.cbMaxWorkMs = st.cbMaxWorkMs.load(std::memory_order_relaxed);
        st.tel.adpfActive = (adpf_.session != nullptr);
    }

private:
    AAudioStream* openOneStream(aaudio_direction_t dir, int deviceId, int rate, int ch,
                                int fmt, int preset, int usage, int perfMode, int sharingMode,
                                AAudioStream_dataCallback cb, void* user) {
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
        // CRITICAL: DO NOT set sessionId (keeps RAW flag!) and DO NOT set framesPerDataCallback!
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

    static void onError(AAudioStream* s, void* user, aaudio_result_t err) {
        auto* self = static_cast<AAudioBackend*>(user);
        KLOGW("AAudio error callback: %s (%d)", AAudio_convertResultToText(err), err);
        if (self && self->st_) {
            self->st_->tel.errorMsg = std::string("Stream error: ") + AAudio_convertResultToText(err);
        }
    }

    static inline void convertToMonoFloat(const void* src, int fmt, int ch, float* dst, int n) {
        if (fmt == AAUDIO_FORMAT_PCM_FLOAT) {
            const float* f = static_cast<const float*>(src);
            if (ch == 1) {
                std::memcpy(dst, f, sizeof(float) * size_t(n));
            } else {
                for (int i = 0; i < n; ++i) dst[i] = f[i * ch];
            }
        } else {
            const int16_t* s = static_cast<const int16_t*>(src);
            constexpr float inv = 1.0f / 32768.0f;
            if (ch == 1) {
                for (int i = 0; i < n; ++i) dst[i] = float(s[i]) * inv;
            } else {
                for (int i = 0; i < n; ++i) dst[i] = float(s[i * ch]) * inv;
            }
        }
    }

    static inline void writeMonoToOut(const float* mono, void* dst, int fmt, int ch, int n, int chanMask) {
        if (fmt == AAUDIO_FORMAT_PCM_FLOAT) {
            float* out = static_cast<float*>(dst);
            for (int i = 0; i < n; ++i) {
                const float v = mono[i];
                for (int c = 0; c < ch; ++c) {
                    out[i * ch + c] = (chanMask & (1 << std::min(c, 1))) ? v : 0.f;
                }
            }
        } else {
            int16_t* out = static_cast<int16_t*>(dst);
            for (int i = 0; i < n; ++i) {
                float v = std::clamp(mono[i], -1.f, 1.f);
                int16_t s = int16_t(std::lrintf(v * 32767.f));
                for (int c = 0; c < ch; ++c) {
                    out[i * ch + c] = (chanMask & (1 << std::min(c, 1))) ? s : 0;
                }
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

        convertToMonoFloat(audioData, self->inFmt_, self->inCh_, self->inMonoScratch_.data(), n);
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
            // Mode A: single-callback full duplex (non-blocking read from input stream)
            const int64_t rxN = st->rxFrames.load(std::memory_order_relaxed);
            if (!self->fdDrained_) {
                // Drain initial queued input backlog for 4 callbacks so cushion stays minimal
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

            // Trim excess input backlog if > n + 2*burst
            int64_t avail = AAudioStream_getFramesWritten(self->inStream_) - AAudioStream_getFramesRead(self->inStream_);
            if (avail > int64_t(n) + int64_t(self->inBurst_) * 2) {
                int drop = std::min(int(avail - n - self->inBurst_), self->maxFrames_);
                if (drop > 0) AAudioStream_read(self->inStream_, self->inRawScratch_.data(), drop, 0);
            }

            aaudio_result_t rd = AAudioStream_read(self->inStream_, self->inRawScratch_.data(), n, 0);
            if (rd > 0) {
                convertToMonoFloat(self->inRawScratch_.data(), self->inFmt_, self->inCh_, self->inMonoScratch_.data(), int(rd));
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
                for (int i = 0; i < n; ++i) {
                    monoOut[i] = st->vocalChain.process(self->inMonoScratch_[size_t(i)]);
                }
            }
        } else {
            // Mode B: dual callback + SPSC ring + drift resampler
            if (testing) {
                st->renderChirpMono(monoOut, n, N, -1);
            } else {
                st->resampler.process(st->liveRing, monoOut, n, double(self->outRate_));
                st->vocalChain.syncParams(st->vocalParams);
                for (int i = 0; i < n; ++i) {
                    monoOut[i] = st->vocalChain.process(monoOut[i]);
                }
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
                    if (xr > tunerLastXruns_) {
                        int kMax = std::max(1, AAudioStream_getBufferCapacityInFrames(outStream_) / outBurst_);
                        tunerK_ = std::min(tunerK_ + 1, kMax);
                        AAudioStream_setBufferSizeInFrames(outStream_, tunerK_ * outBurst_);
                        tunerLastXruns_ = xr;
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
    std::vector<float> inMonoScratch_;
    std::vector<float> outMonoScratch_;
    std::vector<uint8_t> inRawScratch_;
    bool fdDrained_ = false;
    int fdWarmupCbs_ = 0;
    int tunerK_ = 2;
    int32_t tunerLastXruns_ = 0;

    std::atomic<bool> running_{false};
    std::atomic<bool> telemStop_{false};
    std::atomic<bool> adpfTidCaptured_{false};
    std::atomic<int32_t> outTid_{0};
    AdpfHelper adpf_{};
    std::thread telemThread_;
};

std::unique_ptr<IAudioBackend> createAAudioBackend() {
    return std::make_unique<AAudioBackend>();
}

} // namespace kl
