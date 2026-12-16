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

        st.tel = EngineTelemetry{};
        st.tel.backendName = "OpenSL ES (Fast)";

        rate_ = (cfg.sampleRate > 0) ? cfg.sampleRate : 48000;
        // Choose burst size: use native burst if passed via bufferBursts hint or 192 frames (~4ms @ 48k)
        burstFrames_ = (rate_ == 44100) ? 192 : 192;
        if (cfg.bufferBursts >= 4) burstFrames_ = 480;
        else if (cfg.bufferBursts == 1) burstFrames_ = 96;
        inCh_ = (cfg.inChannels == 2) ? 2 : 1;
        outCh_ = 2;

        SLresult res = slCreateEngine(&engineObj_, 0, nullptr, 0, nullptr, nullptr);
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "slCreateEngine failed"; return false; }
        res = (*engineObj_)->Realize(engineObj_, SL_BOOLEAN_FALSE);
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "engine Realize failed"; close(); return false; }
        res = (*engineObj_)->GetInterface(engineObj_, SL_IID_ENGINE, &engineItf_);
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "engine GetInterface failed"; close(); return false; }

        // Output mix with ZERO effects interfaces so FastMixer is eligible
        res = (*engineItf_)->CreateOutputMix(engineItf_, &outputMixObj_, 0, nullptr, nullptr);
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "CreateOutputMix failed"; close(); return false; }
        res = (*outputMixObj_)->Realize(outputMixObj_, SL_BOOLEAN_FALSE);
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "OutputMix Realize failed"; close(); return false; }

        // --- Audio Player (2-buffer simple buffer queue, PCM_I16 or FLOAT) ---
        SLDataLocator_AndroidSimpleBufferQueue outBqLoc = {
            SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, 2
        };
        SLAndroidDataFormat_PCM_EX outPcm = {
            SL_ANDROID_DATAFORMAT_PCM_EX,
            SLuint32(outCh_),
            SLuint32(rate_ * 1000), // milliHz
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
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "CreateAudioPlayer failed"; close(); return false; }

        SLAndroidConfigurationItf outCfg = nullptr;
        (*playerObj_)->GetInterface(playerObj_, SL_IID_ANDROIDCONFIGURATION, &outCfg);
        if (outCfg) {
            SLuint32 perf = (cfg.perfMode == 10) ? SL_ANDROID_PERFORMANCE_NONE : SL_ANDROID_PERFORMANCE_LATENCY;
            (*outCfg)->SetConfiguration(outCfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &perf, sizeof(perf));
            SLint32 streamType = SL_ANDROID_STREAM_MEDIA;
            (*outCfg)->SetConfiguration(outCfg, SL_ANDROID_KEY_STREAM_TYPE, &streamType, sizeof(streamType));
        }

        res = (*playerObj_)->Realize(playerObj_, SL_BOOLEAN_FALSE);
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "Player Realize failed"; close(); return false; }

        SLuint32 actualOutPerf = 0, sz = sizeof(actualOutPerf);
        if (outCfg) {
            (*outCfg)->GetConfiguration(outCfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &sz, &actualOutPerf);
        }

        (*playerObj_)->GetInterface(playerObj_, SL_IID_PLAY, &playItf_);
        (*playerObj_)->GetInterface(playerObj_, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, &outBqItf_);
        (*outBqItf_)->RegisterCallback(outBqItf_, &OpenSLBackend::outCallback, this);

        // --- Audio Recorder (2-buffer simple buffer queue, PCM_I16 for maximum FAST compatibility) ---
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
            SLuint32(rate_ * 1000),
            16, 16,
            (inCh_ == 2) ? (SL_SPEAKER_FRONT_LEFT | SL_SPEAKER_FRONT_RIGHT) : SL_SPEAKER_FRONT_CENTER,
            SL_BYTEORDER_LITTLEENDIAN,
            SL_ANDROID_PCM_REPRESENTATION_SIGNED_INT
        };
        SLDataSink recSnk = {&recBqLoc, &recPcm};
        res = (*engineItf_)->CreateAudioRecorder(engineItf_, &recObj_, &recSrc, &recSnk, 2, outIds, outReq);
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "CreateAudioRecorder failed"; close(); return false; }

        SLAndroidConfigurationItf recCfg = nullptr;
        (*recObj_)->GetInterface(recObj_, SL_IID_ANDROIDCONFIGURATION, &recCfg);
        if (recCfg) {
            SLuint32 preset = mapPreset(cfg.inputPreset);
            (*recCfg)->SetConfiguration(recCfg, SL_ANDROID_KEY_RECORDING_PRESET, &preset, sizeof(preset));
            SLuint32 rperf = (cfg.perfMode == 10) ? SL_ANDROID_PERFORMANCE_NONE : SL_ANDROID_PERFORMANCE_LATENCY;
            (*recCfg)->SetConfiguration(recCfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &rperf, sizeof(rperf));
        }

        res = (*recObj_)->Realize(recObj_, SL_BOOLEAN_FALSE);
        if (res != SL_RESULT_SUCCESS) { st.tel.errorMsg = "Recorder Realize failed"; close(); return false; }

        SLuint32 actualInPerf = 0;
        sz = sizeof(actualInPerf);
        if (recCfg) {
            (*recCfg)->GetConfiguration(recCfg, SL_ANDROID_KEY_PERFORMANCE_MODE, &sz, &actualInPerf);
        }

        (*recObj_)->GetInterface(recObj_, SL_IID_RECORD, &recItf_);
        (*recObj_)->GetInterface(recObj_, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, &inBqItf_);
        (*inBqItf_)->RegisterCallback(inBqItf_, &OpenSLBackend::inCallback, this);

        for (int i = 0; i < 2; ++i) {
            inBufs_[i].assign(size_t(burstFrames_ * inCh_), 0);
            outBufs_[i].assign(size_t(burstFrames_ * outCh_), 0.f);
        }
        inMonoScratch_.assign(size_t(burstFrames_), 0.f);
        outMonoScratch_.assign(size_t(burstFrames_), 0.f);

        st.tel.open = true;
        st.tel.openMs = double(nowMonoNs() - t0) * 1e-6;
        st.tel.actualRateIn = rate_;
        st.tel.actualRateOut = rate_;
        st.tel.actualBurstIn = burstFrames_;
        st.tel.actualBurstOut = burstFrames_;
        st.tel.actualBufIn = burstFrames_ * 2;
        st.tel.actualBufOut = burstFrames_ * 2;
        st.tel.actualCapIn = burstFrames_ * 2;
        st.tel.actualCapOut = burstFrames_ * 2;
        st.tel.actualPerfIn = (actualInPerf == SL_ANDROID_PERFORMANCE_LATENCY) ? 12 : 10;
        st.tel.actualPerfOut = (actualOutPerf == SL_ANDROID_PERFORMANCE_LATENCY) ? 12 : 10;
        st.tel.actualSharingIn = 1;
        st.tel.actualSharingOut = 1;
        st.tel.actualFormatIn = 1;  // I16
        st.tel.actualFormatOut = 2; // FLOAT
        st.tel.actualChIn = inCh_;
        st.tel.actualChOut = outCh_;
        st.tel.actualPreset = cfg.inputPreset;
        st.tel.actualUsage = cfg.outputUsage;
        st.tel.mmapIn = false;
        st.tel.mmapOut = false;

        st.resetRuntime(double(rate_), double(rate_), double(burstFrames_) + 48.0);
        return true;
    }

    bool start() override {
        if (!recItf_ || !playItf_ || !st_) return false;
        inIdx_ = 0;
        outIdx_ = 0;
        running_.store(true, std::memory_order_release);

        // Prime 2 input buffers and start recording
        for (int i = 0; i < 2; ++i) {
            (*inBqItf_)->Enqueue(inBqItf_, inBufs_[i].data(), SLuint32(inBufs_[i].size() * sizeof(int16_t)));
        }
        (*recItf_)->SetRecordState(recItf_, SL_RECORDSTATE_RECORDING);

        // Prime 2 silent output buffers and start playback
        for (int i = 0; i < 2; ++i) {
            std::fill(outBufs_[i].begin(), outBufs_[i].end(), 0.f);
            (*outBqItf_)->Enqueue(outBqItf_, outBufs_[i].data(), SLuint32(outBufs_[i].size() * sizeof(float)));
        }
        (*playItf_)->SetPlayState(playItf_, SL_PLAYSTATE_PLAYING);
        st_->tel.running = true;
        return true;
    }

    void stop() override {
        running_.store(false, std::memory_order_release);
        if (playItf_) (*playItf_)->SetPlayState(playItf_, SL_PLAYSTATE_STOPPED);
        if (recItf_) (*recItf_)->SetRecordState(recItf_, SL_RECORDSTATE_STOPPED);
        if (outBqItf_) (*outBqItf_)->Clear(outBqItf_);
        if (inBqItf_) (*inBqItf_)->Clear(inBqItf_);
        if (st_) st_->tel.running = false;
    }

    void close() override {
        stop();
        if (playerObj_) { (*playerObj_)->Destroy(playerObj_); playerObj_ = nullptr; playItf_ = nullptr; outBqItf_ = nullptr; }
        if (recObj_) { (*recObj_)->Destroy(recObj_); recObj_ = nullptr; recItf_ = nullptr; inBqItf_ = nullptr; }
        if (outputMixObj_) { (*outputMixObj_)->Destroy(outputMixObj_); outputMixObj_ = nullptr; }
        if (engineObj_) { (*engineObj_)->Destroy(engineObj_); engineObj_ = nullptr; engineItf_ = nullptr; }
        if (st_) st_->tel.open = false;
    }

    void pollTelemetry(SharedEngineState& st) override {
        st.tel.ringFillMs = 1000.0 * double(st.liveRing.availableToRead()) / std::max(1, rate_);
        st.tel.cbMaxWorkMs = st.cbMaxWorkMs.load(std::memory_order_relaxed);
    }

private:
    static SLuint32 mapPreset(int aaudioPreset) {
        switch (aaudioPreset) {
            case 9: return SL_ANDROID_RECORDING_PRESET_UNPROCESSED;
            case 10: return SL_ANDROID_RECORDING_PRESET_UNPROCESSED; // OpenSL lacks VOICE_PERFORMANCE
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
        const int n = self->burstFrames_;
        const int idx = self->inIdx_;
        self->inIdx_ ^= 1;

        const int64_t N = st->rxFrames.load(std::memory_order_relaxed);
        st->rxCbLog.push({N, n, tEntry});

        const int16_t* src = self->inBufs_[idx].data();
        constexpr float inv = 1.0f / 32768.0f;
        for (int i = 0; i < n; ++i) {
            self->inMonoScratch_[size_t(i)] = float(src[i * self->inCh_]) * inv;
        }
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
        const int n = self->burstFrames_;
        const int idx = self->outIdx_;
        self->outIdx_ ^= 1;

        const int64_t N = st->txFrames.load(std::memory_order_relaxed);
        st->txCbLog.push({N, n, tEntry});

        float* mono = self->outMonoScratch_.data();
        const bool testing = st->testActive.load(std::memory_order_acquire);
        if (testing) {
            st->renderChirpMono(mono, n, N, -1);
        } else {
            st->resampler.process(st->liveRing, mono, n, double(self->rate_));
            st->vocalChain.syncParams(st->vocalParams);
            for (int i = 0; i < n; ++i) {
                mono[i] = st->vocalChain.process(mono[i]);
            }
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

    int rate_ = 48000;
    int burstFrames_ = 192;
    int inCh_ = 1, outCh_ = 2;
    int inIdx_ = 0, outIdx_ = 0;
    std::vector<int16_t> inBufs_[2];
    std::vector<float> outBufs_[2];
    std::vector<float> inMonoScratch_;
    std::vector<float> outMonoScratch_;
    std::atomic<bool> running_{false};
};

std::unique_ptr<IAudioBackend> createOpenSLBackend() {
    return std::make_unique<OpenSLBackend>();
}

} // namespace kl
