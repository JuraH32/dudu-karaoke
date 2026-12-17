#include "engine_base.h"
#include <SLES/OpenSLES.h>
#include <SLES/OpenSLES_Android.h>
#include <SLES/OpenSLES_AndroidConfiguration.h>
#include <memory>

namespace kl {

class OpenSLBackend : public IAudioBackend {
public:
    ~OpenSLBackend() override { close(); }

    bool open(const EngineConfig& cfg, SharedEngineState& st) override {
        close();
        st_ = &st;
        cfg_ = cfg;
        const int64_t t0 = nowMonoNs();

        {
            std::lock_guard<std::mutex> lk(st.telMutex);
            st.tel = EngineTelemetry{};
            st.tel.backendName = "OpenSL ES (Fast)";
        }

        // P1-1: Use device native rate & PROPERTY_OUTPUT_FRAMES_PER_BUFFER for output (e.g. 96k/480 FastMixer!),
        // while capping recorder at 48 kHz (HAL max capture rate on Unisoc!)
        outRate_ = (cfg.sampleRate > 0) ? cfg.sampleRate : (cfg.nativeRate > 0 ? cfg.nativeRate : 48000);
        inRate_ = (cfg.sampleRate < 0) ? (-cfg.sampleRate) : std::min(outRate_, 48000);
        outBurst_ = (cfg.nativeBurst > 0) ? cfg.nativeBurst : 192;
        inBurst_ = std::max(64, int(std::lround(double(outBurst_) * double(inRate_) / double(outRate_))));
        queueDepth_ = std::clamp(cfg.bufferBursts, 2, 4);
        inCh_ = (cfg.inChannels == 2) ? 2 : 1;
        outCh_ = 2;

        SLresult res = slCreateEngine(&engineObj_, 0, nullptr, 0, nullptr, nullptr);
        if (res != SL_RESULT_SUCCESS) { setErr("slCreateEngine failed"); return false; }
        res = (*engineObj_)->Realize(engineObj_, SL_BOOLEAN_FALSE);
        if (res != SL_RESULT_SUCCESS) { setErr("engine Realize failed"); close(); return false; }
        res = (*engineObj_)->GetInterface(engineObj_, SL_IID_ENGINE, &engineItf_);
        if (res != SL_RESULT_SUCCESS) { setErr("engine GetInterface failed"); close(); return false; }

        res = (*engineItf_)->CreateOutputMix(engineItf_, &outputMixObj_, 0, nullptr, nullptr);
        if (res != SL_RESULT_SUCCESS) { setErr("CreateOutputMix failed"); close(); return false; }
        res = (*outputMixObj_)->Realize(outputMixObj_, SL_BOOLEAN_FALSE);
        if (res != SL_RESULT_SUCCESS) { setErr("OutputMix Realize failed"); close(); return false; }

        // --- Audio Player (queueDepth_ buffers of native burst, ZERO effects interfaces) ---
        SLDataLocator_AndroidSimpleBufferQueue outBqLoc = {
            SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, SLuint32(queueDepth_)
        };
        SLAndroidDataFormat_PCM_EX outPcm = {
            SL_ANDROID_DATAFORMAT_PCM_EX,
            SLuint32(outCh_),
            SLuint32(outRate_ * 1000),
            32, 32,
            SL_SPEAKER_FRONT_LEFT | SL_SPEAKER_FRONT_RIGHT,
            SL_BYTEORDER_LITTLEENDIAN,
            SL_ANDROID_PCM_REPRESENTATION_FLOAT
        };
        SLDataSource outSrc = {&outBqLoc, &outPcm};
        SLDataLocator_OutputMix mixLoc = {SL_DATALOCATOR_OUTPUTMIX, outputMixObj_};
        SLDataSink outSnk = {&mixLoc, nullptr};

        const SLInterfaceID outIds[2] = {SL_IID_ANDROIDSIMPLEBUFFERQUEUE, SL_IID_ANDROIDCONFIGURATION};
        const SLboolean outReq[2] = {SL_BOOLEAN_TRUE, SL_BOOLEAN_TRUE};
        res = (*engineItf_)->CreateAudioPlayer(engineItf_, &playerObj_, &outSrc, &outSnk, 2, outIds, outReq);
        if (res != SL_RESULT_SUCCESS) { setErr("CreateAudioPlayer failed"); close(); return false; }

        SLAndroidConfigurationItf outCfg = nullptr;
        (*playerObj_)->GetInterface(playerObj_, SL_IID_ANDROIDCONFIGURATION, &outCfg);
        if (outCfg) {
            SLuint32 perf = (cfg.perfMode == 10) ? SL_ANDROID_PERFORMANCE_NONE : SL_ANDROID_PERFORMANCE_LATENCY;
            (*outCfg)->SetConfiguration(outCfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &perf, sizeof(perf));
            SLint32 streamType = SLint32(std::clamp(cfg.openSlStreamType, 0, 5));
            (*outCfg)->SetConfiguration(outCfg, SL_ANDROID_KEY_STREAM_TYPE, &streamType, sizeof(streamType));
        }

        res = (*playerObj_)->Realize(playerObj_, SL_BOOLEAN_FALSE);
        if (res != SL_RESULT_SUCCESS) { setErr("Player Realize failed"); close(); return false; }

        SLuint32 actualOutPerf = 0, sz = sizeof(actualOutPerf);
        if (outCfg) {
            (*outCfg)->GetConfiguration(outCfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &sz, &actualOutPerf);
        }

        (*playerObj_)->GetInterface(playerObj_, SL_IID_PLAY, &playItf_);
        (*playerObj_)->GetInterface(playerObj_, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, &outBqItf_);
        (*outBqItf_)->RegisterCallback(outBqItf_, &OpenSLBackend::outCallback, this);

        // --- Audio Recorder ---
        SLDataLocator_IODevice recDevLoc = {
            SL_DATALOCATOR_IODEVICE, SL_IODEVICE_AUDIOINPUT, SL_DEFAULTDEVICEID_AUDIOINPUT, nullptr
        };
        SLDataSource recSrc = {&recDevLoc, nullptr};
        SLDataLocator_AndroidSimpleBufferQueue recBqLoc = {
            SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, 2
        };
        SLAndroidDataFormat_PCM_EX recPcm = {
            SL_ANDROID_DATAFORMAT_PCM_EX,
            SLuint32(inCh_),
            SLuint32(inRate_ * 1000),
            16, 16,
            (inCh_ == 2) ? (SL_SPEAKER_FRONT_LEFT | SL_SPEAKER_FRONT_RIGHT) : SL_SPEAKER_FRONT_CENTER,
            SL_BYTEORDER_LITTLEENDIAN,
            SL_ANDROID_PCM_REPRESENTATION_SIGNED_INT
        };
        SLDataSink recSnk = {&recBqLoc, &recPcm};
        res = (*engineItf_)->CreateAudioRecorder(engineItf_, &recObj_, &recSrc, &recSnk, 2, outIds, outReq);
        if (res != SL_RESULT_SUCCESS) { setErr("CreateAudioRecorder failed"); close(); return false; }

        SLAndroidConfigurationItf recCfg = nullptr;
        (*recObj_)->GetInterface(recObj_, SL_IID_ANDROIDCONFIGURATION, &recCfg);
        if (recCfg) {
            SLuint32 preset = mapPreset(cfg.inputPreset);
            (*recCfg)->SetConfiguration(recCfg, SL_ANDROID_KEY_RECORDING_PRESET, &preset, sizeof(preset));
            SLuint32 rperf = (cfg.perfMode == 10) ? SL_ANDROID_PERFORMANCE_NONE : SL_ANDROID_PERFORMANCE_LATENCY;
            (*recCfg)->SetConfiguration(recCfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &rperf, sizeof(rperf));
        }

        res = (*recObj_)->Realize(recObj_, SL_BOOLEAN_FALSE);
        if (res != SL_RESULT_SUCCESS) { setErr("Recorder Realize failed"); close(); return false; }

        SLuint32 actualInPerf = 0;
        sz = sizeof(actualInPerf);
        if (recCfg) {
            (*recCfg)->GetConfiguration(recCfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &sz, &actualInPerf);
        }

        (*recObj_)->GetInterface(recObj_, SL_IID_RECORD, &recItf_);
        (*recObj_)->GetInterface(recObj_, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, &inBqItf_);
        (*inBqItf_)->RegisterCallback(inBqItf_, &OpenSLBackend::inCallback, this);

        for (int i = 0; i < 2; ++i) inBufs_[i].assign(size_t(inBurst_ * inCh_), 0);
        for (int i = 0; i < queueDepth_; ++i) outBufs_[i].assign(size_t(outBurst_ * outCh_), 0.f);
        inFloatInterleaved_.assign(size_t(inBurst_ * inCh_), 0.f);
        inMonoScratch_.assign(size_t(inBurst_), 0.f);
        outMonoScratch_.assign(size_t(outBurst_), 0.f);

        {
            std::lock_guard<std::mutex> lk(st.telMutex);
            st.tel.open = true;
            st.tel.openMs = double(nowMonoNs() - t0) * 1e-6;
            st.tel.actualRateIn = inRate_;
            st.tel.actualRateOut = outRate_;
            st.tel.actualBurstIn = inBurst_;
            st.tel.actualBurstOut = outBurst_;
            st.tel.actualBufIn = inBurst_ * 2;
            st.tel.actualBufOut = outBurst_ * queueDepth_;
            st.tel.actualCapIn = inBurst_ * 2;
            st.tel.actualCapOut = outBurst_ * queueDepth_;
            st.tel.actualPerfIn = (actualInPerf == SL_ANDROID_PERFORMANCE_LATENCY) ? 12 : 10;
            st.tel.actualPerfOut = (actualOutPerf == SL_ANDROID_PERFORMANCE_LATENCY) ? 12 : 10;
            st.tel.actualSharingIn = 1;
            st.tel.actualSharingOut = 1;
            st.tel.actualFormatIn = 1;
            st.tel.actualFormatOut = 2;
            st.tel.actualChIn = inCh_;
            st.tel.actualChOut = outCh_;
            st.tel.actualPreset = cfg.inputPreset;
            st.tel.actualUsage = cfg.openSlStreamType;
            st.tel.tsSourceIn = "none";
            st.tel.tsSourceOut = "none";
        }

        const double marginFrames = std::max(24.0, double(cfg.ringMarginMs) * 1e-3 * double(inRate_));
        st.resetRuntime(double(inRate_), double(outRate_), marginFrames, double(inBurst_));
        return true;
    }

    bool start() override {
        if (!recItf_ || !playItf_ || !st_) return false;
        inIdx_ = 0;
        outIdx_ = 0;
        running_.store(true, std::memory_order_release);

        for (int i = 0; i < 2; ++i) {
            (*inBqItf_)->Enqueue(inBqItf_, inBufs_[i].data(), SLuint32(inBufs_[i].size() * sizeof(int16_t)));
        }
        (*recItf_)->SetRecordState(recItf_, SL_RECORDSTATE_RECORDING);

        for (int i = 0; i < queueDepth_; ++i) {
            std::fill(outBufs_[i].begin(), outBufs_[i].end(), 0.f);
            (*outBqItf_)->Enqueue(outBqItf_, outBufs_[i].data(), SLuint32(outBufs_[i].size() * sizeof(float)));
        }
        (*playItf_)->SetPlayState(playItf_, SL_PLAYSTATE_PLAYING);
        {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.running = true;
        }
        return true;
    }

    void stop() override {
        running_.store(false, std::memory_order_release);
        if (playItf_) (*playItf_)->SetPlayState(playItf_, SL_PLAYSTATE_STOPPED);
        if (recItf_) (*recItf_)->SetRecordState(recItf_, SL_RECORDSTATE_STOPPED);
        if (outBqItf_) (*outBqItf_)->Clear(outBqItf_);
        if (inBqItf_) (*inBqItf_)->Clear(inBqItf_);
        if (st_) {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.running = false;
        }
    }

    void close() override {
        stop();
        if (playerObj_) { (*playerObj_)->Destroy(playerObj_); playerObj_ = nullptr; playItf_ = nullptr; outBqItf_ = nullptr; }
        if (recObj_) { (*recObj_)->Destroy(recObj_); recObj_ = nullptr; recItf_ = nullptr; inBqItf_ = nullptr; }
        if (outputMixObj_) { (*outputMixObj_)->Destroy(outputMixObj_); outputMixObj_ = nullptr; }
        if (engineObj_) { (*engineObj_)->Destroy(engineObj_); engineObj_ = nullptr; engineItf_ = nullptr; }
        if (st_) {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.open = false;
        }
    }

    void pollTelemetry(SharedEngineState& st) override {
        std::lock_guard<std::mutex> lk(st.telMutex);
        st.tel.ringFillMs = 1000.0 * double(st.liveRing.availableToRead()) / std::max(1, inRate_);
        st.tel.ringMarginMs = 1000.0 * st.resampler.margin / std::max(1, inRate_);
        st.tel.cbMaxWorkMs = st.cbMaxWorkMs.load(std::memory_order_relaxed);
    }

private:
    void setErr(const char* msg) {
        if (!st_) return;
        std::lock_guard<std::mutex> lk(st_->telMutex);
        st_->tel.errorMsg = msg;
    }

    static SLuint32 mapPreset(int aaudioPreset) {
        switch (aaudioPreset) {
            case 9: case 10: return SL_ANDROID_RECORDING_PRESET_UNPROCESSED;
            case 6: return SL_ANDROID_RECORDING_PRESET_VOICE_RECOGNITION;
            case 5: return SL_ANDROID_RECORDING_PRESET_CAMCORDER;
            case 7: return SL_ANDROID_RECORDING_PRESET_VOICE_COMMUNICATION;
            default: return SL_ANDROID_RECORDING_PRESET_GENERIC;
        }
    }

    static void inCallback(SLAndroidSimpleBufferQueueItf bq, void* ctx) {
        auto* self = static_cast<OpenSLBackend*>(ctx);
        if (!self->running_.load(std::memory_order_acquire)) return;
        const int64_t tEntry = nowMonoNs();
        auto* st = self->st_;
        const int n = self->inBurst_;
        const int idx = self->inIdx_;
        self->inIdx_ ^= 1;

        const int64_t N = st->rxFrames.load(std::memory_order_relaxed);
        st->rxCbLog.push({N, n, tEntry});

        const int16_t* src = self->inBufs_[idx].data();
        constexpr float inv = 1.0f / 32768.0f;
        const int total = n * self->inCh_;
        for (int i = 0; i < total; ++i) self->inFloatInterleaved_[size_t(i)] = float(src[i]) * inv;
        const int chMode = st->inputChannelMode.load(std::memory_order_relaxed);
        st->inputMixer.mixInterleavedFloat(self->inFloatInterleaved_.data(), n, self->inCh_, chMode, self->inMonoScratch_.data());

        st->captureRing.writeMono(self->inMonoScratch_.data(), n, N);
        st->liveRing.write(self->inMonoScratch_.data(), size_t(n));
        st->updateInMeters(self->inMonoScratch_.data(), n);
        st->rxFrames.store(N + n, std::memory_order_relaxed);

        (*bq)->Enqueue(bq, self->inBufs_[idx].data(), SLuint32(self->inBufs_[idx].size() * sizeof(int16_t)));
    }

    static void outCallback(SLAndroidSimpleBufferQueueItf bq, void* ctx) {
        auto* self = static_cast<OpenSLBackend*>(ctx);
        if (!self->running_.load(std::memory_order_acquire)) return;
        const int64_t tEntry = nowMonoNs();
        auto* st = self->st_;
        const int n = self->outBurst_;
        const int idx = self->outIdx_;
        self->outIdx_ = (self->outIdx_ + 1) % self->queueDepth_;

        const int64_t N = st->txFrames.load(std::memory_order_relaxed);
        st->txCbLog.push({N, n, tEntry});

        float* mono = self->outMonoScratch_.data();
        const bool testing = st->testActive.load(std::memory_order_acquire);
        if (testing) {
            st->renderChirpMono(mono, n, N, -1);
        } else {
            st->resampler.process(st->liveRing, mono, n, double(self->outRate_));
            st->vocalChain.syncParams(st->vocalParams);
            for (int i = 0; i < n; ++i) mono[i] = st->vocalChain.process(mono[i]);
        }

        const int mask = testing ? st->chirpChanMask.load(std::memory_order_relaxed) : 3;
        float* dst = self->outBufs_[idx].data();
        for (int i = 0; i < n; ++i) {
            dst[i * 2]     = (mask & 1) ? mono[i] : 0.f;
            dst[i * 2 + 1] = (mask & 2) ? mono[i] : 0.f;
        }
        st->updateOutMeters(mono, n);
        st->txFrames.store(N + n, std::memory_order_relaxed);

        (*bq)->Enqueue(bq, dst, SLuint32(self->outBufs_[idx].size() * sizeof(float)));
        float workMs = float(nowMonoNs() - tEntry) * 1e-6f;
        float prevMax = st->cbMaxWorkMs.load(std::memory_order_relaxed);
        if (workMs > prevMax) st->cbMaxWorkMs.store(workMs, std::memory_order_relaxed);
    }

    SharedEngineState* st_ = nullptr;
    EngineConfig cfg_{};
    SLObjectItf engineObj_ = nullptr;
    SLEngineItf engineItf_ = nullptr;
    SLObjectItf outputMixObj_ = nullptr;
    SLObjectItf playerObj_ = nullptr;
    SLPlayItf playItf_ = nullptr;
    SLAndroidSimpleBufferQueueItf outBqItf_ = nullptr;
    SLObjectItf recObj_ = nullptr;
    SLRecordItf recItf_ = nullptr;
    SLAndroidSimpleBufferQueueItf inBqItf_ = nullptr;

    int inRate_ = 48000, outRate_ = 48000;
    int inBurst_ = 192, outBurst_ = 192;
    int queueDepth_ = 2;
    int inCh_ = 1, outCh_ = 2;
    int inIdx_ = 0, outIdx_ = 0;
    std::vector<int16_t> inBufs_[2];
    std::vector<float> outBufs_[4];
    std::vector<float> inFloatInterleaved_;
    std::vector<float> inMonoScratch_;
    std::vector<float> outMonoScratch_;
    std::atomic<bool> running_{false};
};

std::shared_ptr<IAudioBackend> createOpenSLBackend() {
    return std::make_shared<OpenSLBackend>();
}

} // namespace kl
