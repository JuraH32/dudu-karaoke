#include "engine_base.h"
#include <aaudio/AAudio.h>
#include <cerrno>
#include <cstddef>
#include <cstdlib>
#include <cstring>
#include <linux/usbdevice_fs.h>
#include <memory>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

#if defined(__aarch64__)
static_assert(sizeof(struct usbdevfs_urb) == 56, "arm64 usbdevfs_urb size mismatch");
static_assert(offsetof(struct usbdevfs_urb, buffer) == 16, "arm64 usbdevfs_urb buffer offset mismatch");
#endif

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif

namespace kl {

static inline size_t roundUp64(size_t v) { return (v + 63u) & ~size_t(63u); }

// Gentle -1 dBFS knee soft clipper for the vocal + music sum (bounded to +/-1).
static inline float softClip(float x) {
    constexpr float knee = 0.891f;
    const float a = std::fabs(x);
    if (a <= knee) return x;
    const float y = knee + (1.0f - knee) * std::tanh((a - knee) / (1.0f - knee));
    return std::copysign(std::min(y, 1.0f), x);
}

static inline std::string errnoText(int err) {
    return "errno=" + std::to_string(err) + " (" + std::strerror(err) + ")";
}

int reattachUsbKernelDriver(int fd, int ifaceNum) {
    if (fd < 0 || ifaceNum < 0) return -1;
    struct usbdevfs_ioctl cmd{};
    cmd.ifno = ifaceNum;
    cmd.ioctl_code = USBDEVFS_CONNECT;
    cmd.data = nullptr;
    int r = ioctl(fd, USBDEVFS_IOCTL, &cmd);
    return (r == 0) ? 0 : -errno;
}

class UsbUacBackend : public IAudioBackend {
public:
    ~UsbUacBackend() override { close(); }

    bool open(const EngineConfig& cfg, SharedEngineState& st) override {
        close();
        closed_.store(false, std::memory_order_release);
        st_ = &st;
        cfg_ = cfg;
        const int64_t t0 = nowMonoNs();

        isDuplexUsb_ = (cfg.backend == BACKEND_USB_UAC_DUPLEX);
        {
            std::lock_guard<std::mutex> lk(st.telMutex);
            st.tel = EngineTelemetry{};
            st.tel.backendName = isDuplexUsb_ ? "Direct USB UAC (IN+OUT)" : "Direct USB UAC IN -> AAudio OUT";
        }

        if (cfg.usbFd < 0 || cfg.usbInEp == 0 || cfg.usbInMaxPkt <= 0) {
            setErr("Invalid USB UAC IN parameters (no USB audio device claimed)");
            return false;
        }
        if (isDuplexUsb_ && (cfg.usbOutEp == 0 || cfg.usbOutMaxPkt <= 0)) {
            setErr("USB device has no AudioStreaming OUT endpoint for USB Duplex mode");
            return false;
        }

        fd_ = cfg.usbFd;
        inEp_ = uint8_t(cfg.usbInEp);
        inMaxPkt_ = cfg.usbInMaxPkt;
        inCh_ = std::max(1, cfg.usbInChannels);
        inSubframe_ = std::clamp(cfg.usbInSubframeBytes, 2, 4);
        inRate_ = (cfg.usbInSampleRate > 0) ? cfg.usbInSampleRate : 48000;

        // P0-2: Query true USB speed via USBDEVFS_GET_SPEED (1=LOW, 2=FULL, 3=HIGH, 5=SUPER)
        int spd = ioctl(fd_, USBDEVFS_GET_SPEED);
        if (spd < 1 || spd > 6) {
            spd = cfg.usbIsUac2 ? 3 : 2; // fallback heuristic
        }
        usbSpeed_ = spd;
        const bool isHighSpeed = (spd >= 3);
        const int bIntIn = std::clamp(cfg.usbInBInterval, 1, 16);
        inPeriodUs_ = (isHighSpeed ? 125 : 1000) << std::min(bIntIn - 1, 6);
        inPktsPerUrb_ = std::clamp(int(std::lround(500.0 / std::max(125, inPeriodUs_))), 1, 8);
        inUrbMs_ = double(inPktsPerUrb_ * inPeriodUs_) * 1e-3;
        inFramesPerUrb_ = std::max(1, int(std::lround(double(inRate_) * inUrbMs_ * 1e-3)));
        if (inMaxPkt_ < inCh_ * inSubframe_) {
            setErr("USB IN maxPacketSize smaller than one audio frame (bad descriptor geometry)");
            return false;
        }
        KLOGI("USB UAC IN: speed=%d (HS=%d) bInterval=%d periodUs=%d pkts/URB=%d urbMs=%.2f",
              usbSpeed_, isHighSpeed, bIntIn, inPeriodUs_, inPktsPerUrb_, inUrbMs_);

        if (isDuplexUsb_) {
            outEp_ = uint8_t(cfg.usbOutEp);
            outMaxPkt_ = cfg.usbOutMaxPkt;
            outCh_ = std::max(1, cfg.usbOutChannels);
            outSubframe_ = std::clamp(cfg.usbOutSubframeBytes, 2, 4);
            outRate_ = (cfg.usbOutSampleRate > 0) ? cfg.usbOutSampleRate : inRate_;
            const int bIntOut = std::clamp(cfg.usbOutBInterval, 1, 16);
            outPeriodUs_ = (isHighSpeed ? 125 : 1000) << std::min(bIntOut - 1, 6);
            outPktsPerUrb_ = std::clamp(int(std::lround(1000.0 / std::max(125, outPeriodUs_))), 1, 8);
            {
                // Reject impossible OUT packet geometry instead of silently clamping every packet short.
                const int stride = outCh_ * outSubframe_;
                const int needFrames = int(std::ceil(double(outRate_) * double(outPeriodUs_) * 1e-6));
                if (outMaxPkt_ < needFrames * stride) {
                    setErr(("USB OUT maxPacketSize " + std::to_string(outMaxPkt_) + " B < " +
                            std::to_string(needFrames) + " frames x " + std::to_string(stride) +
                            " B per service period (bad alt/rate geometry)").c_str());
                    return false;
                }
            }
            outNumUrbs_ = 3;
            inNumUrbs_ = std::clamp(int(std::ceil(24.0 / std::max(0.25, inUrbMs_))), 8, 64);

            allocIsoUrbs(inUrbs_, inEp_, inMaxPkt_, inPktsPerUrb_, inNumUrbs_, false);
            allocIsoUrbs(outUrbs_, outEp_, outMaxPkt_, outPktsPerUrb_, outNumUrbs_, true);
            sizeUsbScratch();

            outBurst_ = std::max(1, int(std::lround(double(outRate_) * outPktsPerUrb_ * outPeriodUs_ * 1e-6)));
            outMonoScratch_.assign(size_t(outBurst_ * 4 + 256), 0.f);
            musicScratch_.assign(outMonoScratch_.size() * 2, 0.f);
            KLOGI("USB UAC OUT: ep=0x%02x maxPkt=%d ch=%d subframe=%d rate=%d periodUs=%d pkts/URB=%d URBs=%d",
                  outEp_, outMaxPkt_, outCh_, outSubframe_, outRate_, outPeriodUs_, outPktsPerUrb_, outNumUrbs_);

            {
                std::lock_guard<std::mutex> lk(st.telMutex);
                st.tel.open = true;
                st.tel.openMs = double(nowMonoNs() - t0) * 1e-6;
                st.tel.actualRateIn = inRate_;
                st.tel.actualRateOut = outRate_;
                st.tel.actualBurstIn = inFramesPerUrb_;
                st.tel.actualBurstOut = outBurst_;
                st.tel.actualBufIn = inFramesPerUrb_;
                st.tel.actualBufOut = outBurst_ * outNumUrbs_;
                st.tel.actualCapIn = inFramesPerUrb_ * inNumUrbs_;
                st.tel.actualCapOut = outBurst_ * outNumUrbs_;
                st.tel.actualPerfIn = 12;
                st.tel.actualPerfOut = 12;
                st.tel.actualChIn = inCh_;
                st.tel.actualChOut = outCh_;
                st.tel.actualFormatIn = (inSubframe_ == 2) ? 1 : 3;
                st.tel.actualFormatOut = (outSubframe_ == 2) ? 1 : 3;
                st.tel.usbSpeed = usbSpeed_;
                st.tel.usbServicePeriodUs = inPeriodUs_;
                st.tel.usbPktsPerUrb = inPktsPerUrb_;
                st.tel.usbNumUrbs = inNumUrbs_;
                st.tel.usbReapInCbActual = false;
                st.tel.repInMs = inUrbMs_ + double(inPeriodUs_) * 1e-3;
                st.tel.repOutMs = double(outNumUrbs_ * outPktsPerUrb_ * outPeriodUs_) * 1e-3;
                st.tel.tsSourceIn = "usbfs";
                st.tel.tsSourceOut = "usbfs";
            }

            const double marginFrames = std::max(double(inFramesPerUrb_), double(cfg.ringMarginMs) * 1e-3 * double(inRate_));
            st.resetRuntime(double(inRate_), double(outRate_), marginFrames, double(inFramesPerUrb_));
            initMic2IfConfigured(cfg, st);
            return true;
        }

        // --- Mode 1: Direct USB UAC IN -> AAudio Low-Latency OUT ---
        auto& testApi = AAudioTestingApi::get();
        int effectiveMmap = cfg.mmapPolicy;
        if (testApi.mmapServiceDead.load(std::memory_order_relaxed) && effectiveMmap == 2) {
            effectiveMmap = 1;
        }
        if (testApi.setMMapPolicy && effectiveMmap >= 1 && effectiveMmap <= 3) {
            testApi.setMMapPolicy(effectiveMmap);
        }

        AAudioStreamBuilder* b = nullptr;
        aaudio_result_t r = AAudio_createStreamBuilder(&b);
        if (r != AAUDIO_OK || !b) {
            setErr("AAudio builder failed for USB->AAudio");
            close();
            return false;
        }
        AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
        if (cfg.outDeviceId > 0) AAudioStreamBuilder_setDeviceId(b, cfg.outDeviceId);
        AAudioStreamBuilder_setPerformanceMode(b, cfg.perfMode);
        AAudioStreamBuilder_setSharingMode(b, cfg.sharingMode);
        AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(b, 2);
        if (cfg.sampleRate > 0) AAudioStreamBuilder_setSampleRate(b, cfg.sampleRate);
        AAudioStreamBuilder_setUsage(b, cfg.outputUsage);
        AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MUSIC);
        AAudioStreamBuilder_setAllowedCapturePolicy(b, AAUDIO_ALLOW_CAPTURE_BY_NONE);
        AAudioStreamBuilder_setDataCallback(b, &UsbUacBackend::aaudioOutCallback, this);
        AAudioStreamBuilder_setErrorCallback(b, &UsbUacBackend::onAAudioError, this);

        r = AAudioStreamBuilder_openStream(b, &outStream_);
        if (r == AAUDIO_OK && outStream_ && cfg.perfMode == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY
            && AAudioStream_getPerformanceMode(outStream_) != AAUDIO_PERFORMANCE_MODE_LOW_LATENCY) {
            // Retry with SESSION_ID_ALLOCATE (drops RAW flag so Unisoc AudioOut_D 0x006 grants FastMixer!)
            AAudioStreamBuilder_setSessionId(b, AAUDIO_SESSION_ID_ALLOCATE);
            AAudioStream* fastOut = nullptr;
            if (AAudioStreamBuilder_openStream(b, &fastOut) == AAUDIO_OK && fastOut) {
                if (AAudioStream_getPerformanceMode(fastOut) == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY
                    || AAudioStream_getFramesPerBurst(fastOut) < AAudioStream_getFramesPerBurst(outStream_)) {
                    AAudioStream_close(outStream_);
                    outStream_ = fastOut;
                } else {
                    AAudioStream_close(fastOut);
                }
            }
        }
        AAudioStreamBuilder_delete(b);
        if (r != AAUDIO_OK || !outStream_) {
            // Set the error under telMutex, then release it BEFORE close() (close()/stop() lock it again).
            setErr(std::string("AAudio out open failed: ") + AAudio_convertResultToText(r));
            close();
            return false;
        }

        outRate_ = AAudioStream_getSampleRate(outStream_);
        outCh_ = AAudioStream_getChannelCount(outStream_);
        outBurst_ = AAudioStream_getFramesPerBurst(outStream_);
        int outCap = AAudioStream_getBufferCapacityInFrames(outStream_);
        const double outBurstMs = 1000.0 * double(outBurst_) / std::max(1, outRate_);
        if (outBurst_ > 0) {
            int wantFrames = 0;
            int bursts = 0;
            if (cfg.bufferFrames > 0) {
                // Explicit frame count (e.g. 480 = 1x 5 ms FastMixer burst) is honoured exactly.
                wantFrames = cfg.bufferFrames;
            } else {
                bursts = (cfg.bufferBursts <= 0) ? 2 : cfg.bufferBursts;
                // On 5 ms FastMixer (<= 8 ms burst), an *implicit* 1x burst leaves 0 ms jitter slack and
                // underruns, so it is clamped to 2x (10 ms -> 0 xruns). An explicit 1x request
                // (exactBufferBursts) is respected for 1x-burst soak testing. NormalMixer (20 ms) stays 1x.
                if (bursts == 1 && !cfg.exactBufferBursts && outBurstMs <= 8.0) bursts = 2;
                wantFrames = bursts * outBurst_;
            }
            wantFrames = std::clamp(wantFrames, 1, std::max(1, outCap));
            const int32_t got = AAudioStream_setBufferSizeInFrames(outStream_, wantFrames);
            KLOGI("E2 AAudio OUT buffer: burst=%d (%.2f ms) req bursts=%d frames=%d exact=%d -> want=%d got=%d cap=%d",
                  outBurst_, outBurstMs, cfg.bufferBursts, cfg.bufferFrames, int(cfg.exactBufferBursts),
                  wantFrames, int(got), outCap);
        }

        // Dedicated SCHED_FIFO / nice(-19) reaper thread wakes every 1 ms without stalling FastMixer's 5 ms callback!
        const double coverMs = 16.0;
        const int maxUrbs = 32;
        inNumUrbs_ = std::clamp(int(std::ceil(coverMs / std::max(0.25, inUrbMs_))), 8, maxUrbs);

        allocIsoUrbs(inUrbs_, inEp_, inMaxPkt_, inPktsPerUrb_, inNumUrbs_, false);
        sizeUsbScratch();

        maxOutFrames_ = std::max(outBurst_ * 8, 4096);
        outMonoScratch_.assign(size_t(maxOutFrames_), 0.f);

        {
            std::lock_guard<std::mutex> lk(st.telMutex);
            st.tel.open = true;
            st.tel.openMs = double(nowMonoNs() - t0) * 1e-6;
            st.tel.mmapApiAvailable = (testApi.isMMapUsed != nullptr);
            st.tel.actualRateIn = inRate_;
            st.tel.actualRateOut = outRate_;
            st.tel.actualBurstIn = inFramesPerUrb_;
            st.tel.actualBurstOut = outBurst_;
            st.tel.actualBufIn = inFramesPerUrb_;
            st.tel.actualBufOut = AAudioStream_getBufferSizeInFrames(outStream_);
            st.tel.actualCapIn = inFramesPerUrb_ * inNumUrbs_;
            st.tel.actualCapOut = outCap;
            st.tel.actualPerfIn = 12;
            st.tel.actualPerfOut = AAudioStream_getPerformanceMode(outStream_);
            st.tel.actualSharingIn = 0;
            st.tel.actualSharingOut = AAudioStream_getSharingMode(outStream_);
            st.tel.actualFormatIn = (inSubframe_ == 2) ? 1 : 3;
            st.tel.actualFormatOut = AAUDIO_FORMAT_PCM_FLOAT;
            st.tel.actualChIn = inCh_;
            st.tel.actualChOut = outCh_;
            st.tel.actualDeviceOut = AAudioStream_getDeviceId(outStream_);
            st.tel.actualUsage = AAudioStream_getUsage(outStream_);
            st.tel.mmapIn = true;
            st.tel.mmapOut = testApi.isMMapUsed ? testApi.isMMapUsed(outStream_) : (st.tel.actualSharingOut == 0);
            st.tel.usbSpeed = usbSpeed_;
            st.tel.usbServicePeriodUs = inPeriodUs_;
            st.tel.usbPktsPerUrb = inPktsPerUrb_;
            st.tel.usbNumUrbs = inNumUrbs_;
            st.tel.usbReapInCbActual = false;
            st.tel.repInMs = inUrbMs_ + double(inPeriodUs_) * 1e-3;
            st.tel.tsSourceIn = "usbfs";
        }

        // P0-2 & P0-3: Tight min-fill margin (max(inFramesPerUrb, ringMarginMs))
        const double marginFrames = std::max(double(inFramesPerUrb_), double(cfg.ringMarginMs) * 1e-3 * double(inRate_));
        st.resetRuntime(double(inRate_), double(outRate_), marginFrames, double(inFramesPerUrb_));
        initMic2IfConfigured(cfg, st);
        return true;
    }

    bool start() override {
        if (!st_ || fd_ < 0 || inUrbs_.empty() || running_.load() || outstanding() != 0) return false;
        stopFlag_.store(false, std::memory_order_relaxed);
        running_.store(true, std::memory_order_release);
        usbDisconnected_.store(false, std::memory_order_relaxed);
        adpfTidCaptured_.store(false, std::memory_order_relaxed);
        outTid_.store(0, std::memory_order_relaxed);
        outFracAccum_ = 0.0;
        wasTesting_ = false;
        startupDiscardFrames_ = int(std::lround(0.030 * double(inRate_))); // discard 30 ms startup junk
        pollReapErrors_.store(0, std::memory_order_relaxed);
        for (auto* u : inUrbs_) {
            if (submitUrb(u) < 0) {
                int err = errno;
                if ((err == ENOSPC || err == EFBIG) && inFlightIn_ >= 8) {
                    KLOGW("USB HC capped ISO IN URBs at %d (errno=%d); continuing safely", inFlightIn_, err);
                    break;
                }
                failStart("USBDEVFS_SUBMITURB IN failed (" + std::to_string(inFlightIn_) + " in flight): " + errnoText(err));
                return false;
            }
            inFlightIn_++;
        }

        if (isDuplexUsb_) {
            for (auto* u : outUrbs_) {
                fillOutUrb(u, true);
                if (submitUrb(u) < 0) {
                    const int err = errno;
                    failStart("USBDEVFS_SUBMITURB OUT failed: " + errnoText(err));
                    return false;
                }
                ++inFlightOut_;
            }
        }
        if (hasMic2_) {
            usb2Disconnected_.store(false, std::memory_order_relaxed);
            startupDiscardFrames2_ = int(std::lround(0.030 * double(in2Rate_)));
            for (auto* u : in2Urbs_) {
                if (submitUrbOnFd(fd2_, u) < 0) {
                    int err = errno;
                    if ((err == ENOSPC || err == EFBIG) && inFlightIn2_ >= 8) {
                        KLOGW("USB2 HC capped ISO IN URBs at %d (errno=%d); continuing", inFlightIn2_, err);
                        break;
                    }
                    KLOGW("USB2 SUBMITURB failed (%d in flight, %s) — disabling Mic 2 and continuing with Mic 1",
                          inFlightIn2_, errnoText(err).c_str());
                    discardAndDrainFd(fd2_, in2Urbs_, inFlightIn2_);
                    hasMic2_ = false;
                    usb2Disconnected_.store(true, std::memory_order_release);
                    st_->mic2Active.store(false, std::memory_order_relaxed);
                    break;
                }
                ++inFlightIn2_;
            }
            if (hasMic2_ && inFlightIn2_ == 0) {
                hasMic2_ = false;
                usb2Disconnected_.store(true, std::memory_order_release);
                st_->mic2Active.store(false, std::memory_order_relaxed);
            }
        }
        try {
            usbThread_ = std::thread(&UsbUacBackend::usbReaperLoop, this);
            if (!isDuplexUsb_) {
                const auto r = AAudioStream_requestStart(outStream_);
                if (r != AAUDIO_OK) {
                    failStart(std::string("AAudio out start failed: ") + AAudio_convertResultToText(r));
                    return false;
                }
            }
            // Both USB modes publish snapshots. No external thread polls a stream.
            telemThread_ = std::thread(&UsbUacBackend::telemetryLoop, this);
        } catch (const std::system_error& e) {
            failStart(std::string("USB worker start failed: ") + e.what());
            return false;
        }

        {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.running = !usbDisconnected_.load(std::memory_order_acquire);
        }
        return true;
    }

    // Join the sole telemetry reader before stopping AAudio. Join the USB
    // worker before draining any requests still owned by the kernel.
    void stop() override {
        stopFlag_.store(true, std::memory_order_release);
        running_.store(false, std::memory_order_release);
        if (telemThread_.joinable()) telemThread_.join();
        if (outStream_) {
            AAudioStream_requestStop(outStream_);
            aaudio_stream_state_t next = AAUDIO_STREAM_STATE_UNINITIALIZED;
            AAudioStream_waitForStateChange(outStream_, AAUDIO_STREAM_STATE_STOPPING, &next, 150000000LL);
        }
        if (usbThread_.joinable()) usbThread_.join();
        discardAndDrainUrbs();
        if (st_) {
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.running = false;
        }
    }

    void close() override {
        if (closed_.exchange(true, std::memory_order_acq_rel)) return;
        stop();
        if (outStream_) { AAudioStream_close(outStream_); outStream_ = nullptr; }
        adpf_.close();
        if (outstanding() > 0) {
            // The kernel still owns these URBs; a later REAPURB would write into freed memory.
            // Leaking a few KB is the safe choice.
            KLOGE("USB close: %d URBs still in flight after drain; leaking URB buffers instead of freeing",
                  outstanding());
            inUrbs_.clear();
            outUrbs_.clear();
            inFlightIn_ = inFlightOut_ = 0;
        }
        if (outstanding2() > 0) {
            KLOGE("USB close: %d Mic 2 URBs still in flight after drain; leaking URB buffers", outstanding2());
            in2Urbs_.clear();
            inFlightIn2_ = 0;
        }
        freeIsoUrbs(inUrbs_);
        freeIsoUrbs(outUrbs_);
        freeIsoUrbs(in2Urbs_);
        fd_ = -1;
        fd2_ = -1;
        hasMic2_ = false;
        if (st_) {
            st_->mic2Active.store(false, std::memory_order_relaxed);
            std::lock_guard<std::mutex> lk(st_->telMutex);
            st_->tel.open = false;
            st_->tel.mic2Active = false;
        }
        st_ = nullptr;
    }

private:
    void pollTelemetry(SharedEngineState& st) override {
        if (!running_.load(std::memory_order_acquire)) return;
        double repOut = -1.0;
        bool hasOutTs = false;
        int32_t xrunsOut = 0;
        int actualBufOut = 0;

        if (outStream_) {
            const int64_t now = nowMonoNs();
            int64_t pos = 0, tNs = 0;
            if (AAudioStream_getTimestamp(outStream_, CLOCK_MONOTONIC, &pos, &tNs) == AAUDIO_OK && tNs > 0) {
                st.txHwLog.push({pos, tNs});
                double hwNow = double(pos) + double(now - tNs) * double(outRate_) * 1e-9;
                double rep = (double(AAudioStream_getFramesWritten(outStream_)) - hwNow) * 1000.0 / double(outRate_);
                if (rep > 0.0 && rep < 500.0) { repOut = rep; hasOutTs = true; }
            }
            xrunsOut = AAudioStream_getXRunCount(outStream_);
            actualBufOut = AAudioStream_getBufferSizeInFrames(outStream_);
        }

        std::lock_guard<std::mutex> lk(st.telMutex);
        st.tel.usbPacketsOk = st.usbPktsOk.load(std::memory_order_relaxed);
        st.tel.usbPacketsErr = st.usbPktsErr.load(std::memory_order_relaxed);
        st.tel.usbOutPacketsOk = st.usbOutPktsOk.load(std::memory_order_relaxed);
        st.tel.usbOutPacketsErr = st.usbOutPktsErr.load(std::memory_order_relaxed);
        st.tel.usbInUrbErr = st.usbInUrbErr.load(std::memory_order_relaxed);
        st.tel.usbOutUrbErr = st.usbOutUrbErr.load(std::memory_order_relaxed);
        st.tel.usbSubmitErrIn = st.usbSubmitErrIn.load(std::memory_order_relaxed);
        st.tel.usbSubmitErrOut = st.usbSubmitErrOut.load(std::memory_order_relaxed);
        st.tel.usbPollReapErrors = pollReapErrors_.load(std::memory_order_relaxed);
        st.tel.liveUnderruns = st.resampler.underruns.load(std::memory_order_relaxed);
        if (usbDisconnected_.load(std::memory_order_acquire)) st.tel.running = false;
        st.tel.xrunsIn = int32_t(st.tel.usbSubmitErrIn);
        if (isDuplexUsb_) {
            st.tel.xrunsOut = int32_t(st.tel.usbOutPacketsErr + st.tel.usbSubmitErrOut);
            st.tel.musicFillMs = 1000.0 * double(st.musicRing.availableToRead() / 2) / std::max(1, outRate_);
            st.tel.musicUnderruns = st.musicUnderruns.load(std::memory_order_relaxed);
            st.tel.musicTrims = st.musicTrims.load(std::memory_order_relaxed);
            st.tel.musicDroppedFrames = st.musicDroppedFrames.load(std::memory_order_relaxed);
            st.tel.musicPushedFrames = st.musicPushedFrames.load(std::memory_order_relaxed);
        }
        st.tel.ringFillMs = 1000.0 * double(st.liveRing.availableToRead()) / std::max(1, inRate_);
        st.tel.ringMarginMs = 1000.0 * st.resampler.margin.load(std::memory_order_relaxed) / std::max(1, inRate_);
        st.tel.driftPpm = (st.resampler.lastRatio.load(std::memory_order_relaxed) / std::max(1e-9, st.resampler.baseRatio) - 1.0) * 1e6;
        st.tel.mic2Active = hasMic2_ && st.mic2Active.load(std::memory_order_relaxed) && !usb2Disconnected_.load(std::memory_order_acquire);
        st.tel.actualRateIn2 = hasMic2_ ? in2Rate_ : 0;
        st.tel.usb2PacketsOk = st.usb2PktsOk.load(std::memory_order_relaxed);
        st.tel.usb2PacketsErr = st.usb2PktsErr.load(std::memory_order_relaxed);
        st.tel.ring2FillMs = (hasMic2_ && in2Rate_ > 0) ? (1000.0 * double(st.liveRing2.availableToRead()) / double(in2Rate_)) : 0.0;
        st.tel.drift2Ppm = hasMic2_ ? ((st.resampler2.lastRatio.load(std::memory_order_relaxed) / std::max(1e-9, st.resampler2.baseRatio) - 1.0) * 1e6) : 0.0;
        st.tel.cbMaxWorkMs = st.cbMaxWorkMs.load(std::memory_order_relaxed);
        st.tel.repInMs = inUrbMs_ + double(inPeriodUs_) * 1e-3;
        if (outStream_) {
            if (hasOutTs) { st.tel.repOutMs = repOut; st.tel.tsSourceOut = "hal"; }
            st.tel.xrunsOut = xrunsOut;
            st.tel.actualBufOut = actualBufOut;
            st.tel.adpfActive = (adpf_.session.load(std::memory_order_acquire) != nullptr);
        }
    }

    void setErr(const std::string& msg) {
        KLOGE("USB UAC: %s", msg.c_str());
        if (!st_) return;
        std::lock_guard<std::mutex> lk(st_->telMutex);
        st_->tel.errorMsg = msg;
    }

    // Records the error (telMutex scoped), THEN tears down: stop() takes telMutex itself, so it must
    // never be called while holding it (std::mutex is not recursive -> startup deadlock).
    void failStart(const std::string& msg) {
        setErr(msg);
        stop();
    }

    // Before launch / after join the lifecycle thread owns these counts.
    // While running only the USB reaper updates them.
    int outstanding() const { return inFlightIn_ + inFlightOut_; }
    int outstanding2() const { return inFlightIn2_; }

    void initMic2IfConfigured(const EngineConfig& cfg, SharedEngineState& st) {
        hasMic2_ = false;
        fd2_ = -1;
        inFlightIn2_ = 0;
        usb2Disconnected_.store(false, std::memory_order_relaxed);
        if (cfg.usb2Fd < 0 || cfg.usb2InEp == 0 || cfg.usb2InMaxPkt <= 0) return;
        const int ch2 = std::max(1, cfg.usb2InChannels);
        const int sub2 = std::clamp(cfg.usb2InSubframeBytes, 2, 4);
        if (cfg.usb2InMaxPkt < ch2 * sub2) {
            KLOGW("USB2 IN maxPacketSize smaller than one frame; ignoring Mic 2");
            return;
        }
        fd2_ = cfg.usb2Fd;
        in2Ep_ = uint8_t(cfg.usb2InEp);
        in2MaxPkt_ = cfg.usb2InMaxPkt;
        in2Ch_ = ch2;
        in2Subframe_ = sub2;
        in2Rate_ = (cfg.usb2InSampleRate > 0) ? cfg.usb2InSampleRate : 48000;
        int spd2 = ioctl(fd2_, USBDEVFS_GET_SPEED);
        if (spd2 < 1 || spd2 > 6) spd2 = cfg.usb2IsUac2 ? 3 : 2;
        const bool hs2 = (spd2 >= 3);
        const int bInt2 = std::clamp(cfg.usb2InBInterval, 1, 16);
        in2PeriodUs_ = (hs2 ? 125 : 1000) << std::min(bInt2 - 1, 6);
        in2PktsPerUrb_ = std::clamp(int(std::lround(500.0 / std::max(125, in2PeriodUs_))), 1, 8);
        in2UrbMs_ = double(in2PktsPerUrb_ * in2PeriodUs_) * 1e-3;
        in2FramesPerUrb_ = std::max(1, int(std::lround(double(in2Rate_) * in2UrbMs_ * 1e-3)));
        in2NumUrbs_ = std::clamp(int(std::ceil(16.0 / std::max(0.25, in2UrbMs_))), 8, 32);

        allocIsoUrbs(in2Urbs_, in2Ep_, in2MaxPkt_, in2PktsPerUrb_, in2NumUrbs_, false);
        size_t maxFrames2 = size_t(in2PktsPerUrb_ * in2MaxPkt_ / std::max(1, in2Subframe_ * in2Ch_) + 256);
        usbIn2InterleavedScratch_.assign(maxFrames2 * size_t(in2Ch_), 0.f);
        usbIn2MonoScratch_.assign(maxFrames2, 0.f);
        outMono2Scratch_.assign(outMonoScratch_.size(), 0.f);

        const double margin2 = std::max(double(in2FramesPerUrb_), double(cfg.ringMarginMs) * 1e-3 * double(in2Rate_));
        st.resetMic2Runtime(double(in2Rate_), double(outRate_), margin2, double(in2FramesPerUrb_));
        hasMic2_ = true;
        KLOGI("USB2 UAC IN ready: ep=0x%02x speed=%d rate=%d ch=%d subframe=%d urbs=%d urbMs=%.2f",
              in2Ep_, spd2, in2Rate_, in2Ch_, in2Subframe_, in2NumUrbs_, in2UrbMs_);
    }

    static void discardAndDrainFd(int fd, std::vector<struct usbdevfs_urb*>& urbs, int& inFlight) {
        if (fd < 0 || inFlight <= 0) return;
        for (auto* u : urbs) ioctl(fd, USBDEVFS_DISCARDURB, u);
        struct pollfd pfd{fd, POLLOUT, 0};
        const int64_t deadline = nowMonoNs() + 200000000LL;
        while (inFlight > 0 && nowMonoNs() < deadline) {
            struct usbdevfs_urb* done = nullptr;
            if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &done) == 0) {
                if (!done) break;
                --inFlight;
                continue;
            }
            const int err = errno;
            if (err == ENODEV || err == ESHUTDOWN) { inFlight = 0; break; }
            pfd.revents = 0;
            if (err == EINTR) continue;
            if (err != EAGAIN) break;
            if (poll(&pfd, 1, 10) < 0 && errno != EINTR) break;
            if (pfd.revents & POLLNVAL) break;
        }
    }

    void discardAndDrainUrbs() {
        discardAndDrainFd(fd2_, in2Urbs_, inFlightIn2_);
        if (fd_ < 0 || outstanding() <= 0) return;
        for (auto* u : inUrbs_) ioctl(fd_, USBDEVFS_DISCARDURB, u);
        for (auto* u : outUrbs_) ioctl(fd_, USBDEVFS_DISCARDURB, u);
        struct pollfd pfd{fd_, POLLOUT, 0};
        const int64_t deadline = nowMonoNs() + 200000000LL;
        while (outstanding() > 0 && nowMonoNs() < deadline) {
            struct usbdevfs_urb* done = nullptr;
            if (ioctl(fd_, USBDEVFS_REAPURBNDELAY, &done) == 0) {
                if (!done) break;
                if (done->endpoint == inEp_) --inFlightIn_;
                else --inFlightOut_;
                continue;
            }
            const int err = errno;
            if (err == ENODEV || err == ESHUTDOWN) {
                // Device gone: usbfs already killed and gave back every URB.
                inFlightIn_ = inFlightOut_ = 0;
                break;
            }
            pfd.revents = 0;
            if (err == EINTR) continue;
            if (err != EAGAIN) break;
            if (poll(&pfd, 1, 10) < 0 && errno != EINTR) break;
            if (pfd.revents & POLLNVAL) break;
        }
        const int left = outstanding();
        if (left > 0) KLOGE("USB stop: %d URBs not reaped within 200 ms", left);
    }

    void requestRecovery(int err) {
        st_->rtErrorCode.store(-err, std::memory_order_release);
        usbDisconnected_.store(true, std::memory_order_release);
    }

    void resubmit(struct usbdevfs_urb* done, bool isOut) {
        int& depth = isOut ? inFlightOut_ : inFlightIn_;
        for (int attempt = 0; ; ++attempt) {
            if (stopFlag_.load(std::memory_order_acquire)) return;
            if (submitUrb(done) == 0) {
                ++depth;
                return;
            }
            const int err = errno;
            auto& errors = isOut ? st_->usbSubmitErrOut : st_->usbSubmitErrIn;
            errors.fetch_add(1, std::memory_order_relaxed);
            if (attempt < 2 && (err == EINTR || err == EAGAIN)) continue;
            // Keep at least two playback requests queued and the same eight
            // capture requests required when the host controller caps startup.
            if (err == ENODEV || err == ESHUTDOWN || err == EBADF || depth < (isOut ? 2 : 8))
                requestRecovery(err);
            return;
        }
    }

    static void onAAudioError(AAudioStream*, void* user, aaudio_result_t err) {
        auto* self = static_cast<UsbUacBackend*>(user);
        if (self && self->st_) self->st_->rtErrorCode.store(int32_t(err), std::memory_order_release);
    }

    void sizeUsbScratch() {
        size_t maxFrames = size_t(inPktsPerUrb_ * inMaxPkt_ / std::max(1, inSubframe_ * inCh_) + 256);
        usbInInterleavedScratch_.assign(maxFrames * size_t(inCh_), 0.f);
        usbInMonoScratch_.assign(maxFrames, 0.f);
    }

    static void allocIsoUrbs(std::vector<struct usbdevfs_urb*>& list, uint8_t ep,
                             int maxPkt, int pktsPerUrb, int nUrbs, bool isOut) {
        list.clear();
        for (int i = 0; i < nUrbs; ++i) {
            size_t sz = sizeof(struct usbdevfs_urb) + size_t(pktsPerUrb) * sizeof(struct usbdevfs_iso_packet_desc);
            auto* u = static_cast<struct usbdevfs_urb*>(std::calloc(1, sz));
            u->type = USBDEVFS_URB_TYPE_ISO;
            u->endpoint = ep;
            u->flags = USBDEVFS_URB_ISO_ASAP;
            u->buffer_length = pktsPerUrb * maxPkt;
            void* buf = nullptr;
            if (posix_memalign(&buf, 64, roundUp64(size_t(u->buffer_length))) != 0) {
                buf = std::calloc(1, size_t(u->buffer_length));
            } else {
                std::memset(buf, 0, roundUp64(size_t(u->buffer_length)));
            }
            u->buffer = buf;
            u->number_of_packets = pktsPerUrb;
            u->usercontext = reinterpret_cast<void*>(intptr_t(isOut ? (1000 + i) : i));
            for (int p = 0; p < pktsPerUrb; ++p) u->iso_frame_desc[p].length = uint32_t(maxPkt);
            list.push_back(u);
        }
    }

    static void freeIsoUrbs(std::vector<struct usbdevfs_urb*>& list) {
        for (auto* u : list) {
            if (u) { std::free(u->buffer); std::free(u); }
        }
        list.clear();
    }

    int submitUrb(struct usbdevfs_urb* u) {
        return submitUrbOnFd(fd_, u);
    }

    static int submitUrbOnFd(int fd, struct usbdevfs_urb* u) {
        u->status = 0;
        u->actual_length = 0;
        u->error_count = 0;
        u->start_frame = 0;
        for (int p = 0; p < u->number_of_packets; ++p) {
            u->iso_frame_desc[p].actual_length = 0;
            u->iso_frame_desc[p].status = 0;
        }
        return ioctl(fd, USBDEVFS_SUBMITURB, u);
    }

    static int convertUsbPacketToMono(const uint8_t* bytes, int byteLen,
                                      int inCh, int inSubframe,
                                      std::vector<float>& interScratch,
                                      ChannelMixer& mixer, int chMode,
                                      float* dst, int maxDst) {
        const int stride = inCh * inSubframe;
        if (stride <= 0 || byteLen < stride) return 0;
        const int frames = std::min(byteLen / stride, maxDst);
        float* inter = interScratch.data();
        if (inSubframe == 2) {
            constexpr float inv = 1.0f / 32768.0f;
            for (int i = 0; i < frames * inCh; ++i) {
                const uint8_t* p = bytes + i * 2;
                int16_t s = int16_t(uint16_t(p[0]) | (uint16_t(p[1]) << 8));
                inter[i] = float(s) * inv;
            }
        } else if (inSubframe == 3) {
            constexpr float inv = 1.0f / 2147483648.0f;
            for (int i = 0; i < frames * inCh; ++i) {
                const uint8_t* p = bytes + i * 3;
                int32_t v = int32_t((uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16)) << 8);
                inter[i] = float(v) * inv;
            }
        } else {
            constexpr float inv = 1.0f / 2147483648.0f;
            for (int i = 0; i < frames * inCh; ++i) {
                const uint8_t* p = bytes + i * 4;
                int32_t v = int32_t(uint32_t(p[0]) | (uint32_t(p[1]) << 8) |
                                    (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24));
                inter[i] = float(v) * inv;
            }
        }
        mixer.mixInterleavedFloat(inter, frames, inCh, chMode, dst);
        return frames;
    }

    int convertUsbPacketToMono(const uint8_t* bytes, int byteLen, float* dst, int maxDst) {
        return convertUsbPacketToMono(bytes, byteLen, inCh_, inSubframe_,
                                      usbInInterleavedScratch_, st_->inputMixer,
                                      st_->inputChannelMode.load(std::memory_order_relaxed),
                                      dst, maxDst);
    }

    void processCompletedIn2Urb(struct usbdevfs_urb* done) {
        auto* st = st_;
        const uint8_t* base = static_cast<const uint8_t*>(done->buffer);
        size_t off = 0;
        int totalFrames = 0;
        for (int p = 0; p < done->number_of_packets; ++p) {
            const auto& d = done->iso_frame_desc[p];
            if (d.status == 0 && d.actual_length > 0) {
                int avail = int(usbIn2MonoScratch_.size()) - totalFrames;
                if (avail > 0) {
                    totalFrames += convertUsbPacketToMono(
                        base + off, int(d.actual_length),
                        in2Ch_, in2Subframe_,
                        usbIn2InterleavedScratch_, st->inputMixer2,
                        st->inputChannelMode.load(std::memory_order_relaxed),
                        usbIn2MonoScratch_.data() + totalFrames, avail);
                }
                st->usb2PktsOk.fetch_add(1, std::memory_order_relaxed);
            } else if (d.status != 0) {
                st->usb2PktsErr.fetch_add(1, std::memory_order_relaxed);
            }
            off += d.length;
        }
        if (totalFrames > 0) {
            if (startupDiscardFrames2_ > 0) {
                startupDiscardFrames2_ -= totalFrames;
                return;
            }
            if (!st->liveRingPausedForTest()) {
                st->liveRing2.write(usbIn2MonoScratch_.data(), size_t(totalFrames));
            }
            st->updateIn2Meters(usbIn2MonoScratch_.data(), totalFrames);
        }
    }

    void disconnectMic2(bool zeroInFlight) {
        if (zeroInFlight) inFlightIn2_ = 0;
        usb2Disconnected_.store(true, std::memory_order_release);
        if (st_) st_->mic2Active.store(false, std::memory_order_relaxed);
    }

    void resubmitMic2(struct usbdevfs_urb* done) {
        for (int attempt = 0; ; ++attempt) {
            if (stopFlag_.load(std::memory_order_acquire) || usb2Disconnected_.load(std::memory_order_relaxed)) return;
            if (submitUrbOnFd(fd2_, done) == 0) {
                ++inFlightIn2_;
                return;
            }
            const int err = errno;
            if (attempt < 2 && (err == EINTR || err == EAGAIN)) continue;
            if (err == ENODEV || err == ESHUTDOWN || err == EBADF || inFlightIn2_ < 8) {
                disconnectMic2(err == ENODEV || err == ESHUTDOWN);
            }
            return;
        }
    }

    void processCompletedInUrb(struct usbdevfs_urb* done, int64_t tReap) {
        auto* st = st_;
        const uint8_t* base = static_cast<const uint8_t*>(done->buffer);
        size_t off = 0;
        int totalFrames = 0;
        if (done->status != 0) st->usbInUrbErr.fetch_add(1, std::memory_order_relaxed);
        for (int p = 0; p < done->number_of_packets; ++p) {
            const auto& d = done->iso_frame_desc[p];
            if (d.status == 0 && d.actual_length > 0) {
                int avail = int(usbInMonoScratch_.size()) - totalFrames;
                if (avail > 0) {
                    int f = convertUsbPacketToMono(base + off, int(d.actual_length),
                                                   usbInMonoScratch_.data() + totalFrames, avail);
                    totalFrames += f;
                }
                st->usbPktsOk.fetch_add(1, std::memory_order_relaxed);
            } else if (d.status != 0) {
                st->usbPktsErr.fetch_add(1, std::memory_order_relaxed);
            }
            off += d.length; // requested length, never actual_length!
        }

        if (totalFrames > 0) {
            // Discard first 30 ms of startup junk from cheap USB mics
            if (startupDiscardFrames_ > 0) {
                startupDiscardFrames_ -= totalFrames;
                return;
            }
            const int64_t N = st->rxFrames.load(std::memory_order_relaxed);
            st->rxCbLog.push({N, totalFrames, tReap});
            st->captureRing.writeMono(usbInMonoScratch_.data(), totalFrames, N);
            // During a chirp test OUT renders the chirp and does not consume liveRing: don't fill it.
            if (!st->liveRingPausedForTest()) {
                st->liveRing.write(usbInMonoScratch_.data(), size_t(totalFrames));
            }
            st->updateInMeters(usbInMonoScratch_.data(), totalFrames);
            st->rxFrames.store(N + totalFrames, std::memory_order_relaxed);
        }
    }

    void fillOutUrb(struct usbdevfs_urb* u, bool silent) {
        auto* st = st_;
        const int64_t tNow = nowMonoNs();
        const int stride = outCh_ * outSubframe_;
        // P0-2: True HS/FS service-period frame pacing!
        const double nominalFramesPerPkt = double(outRate_) * double(outPeriodUs_) * 1e-6;
        int totalFrames = 0;

        for (int p = 0; p < u->number_of_packets && p < 16; ++p) {
            outFracAccum_ += nominalFramesPerPkt;
            int f = int(outFracAccum_);
            outFracAccum_ -= double(f);
            int maxF = outMaxPkt_ / std::max(1, stride);
            f = std::clamp(f, 1, maxF);
            u->iso_frame_desc[p].length = uint32_t(f * stride);
            totalFrames += f;
        }
        u->buffer_length = totalFrames * stride;

        const int64_t N = st->txFrames.load(std::memory_order_relaxed);
        st->txCbLog.push({N, totalFrames, tNow});

        float* mono = outMonoScratch_.data();
        const bool testing = st->testActive.load(std::memory_order_acquire);
        int musicFrames = 0;
        if (silent) {
            std::memset(mono, 0, sizeof(float) * size_t(totalFrames));
        } else if (testing) {
            wasTesting_ = true;
            st->renderChirpMono(mono, totalFrames, N, -1);
        } else {
            if (wasTesting_) {
                // Back to live monitoring: drop stale input and re-prime the vocal FIFO cleanly.
                st->resumeLiveAfterTest();
                wasTesting_ = false;
            }
            st->resampler.process(st->liveRing, mono, totalFrames, double(outRate_));
            st->vocalChain.syncParams(st->vocalParams);
            if (hasMic2_ && !usb2Disconnected_.load(std::memory_order_acquire) && int(outMono2Scratch_.size()) >= totalFrames) {
                st->resampler2.process(st->liveRing2, outMono2Scratch_.data(), totalFrames, double(outRate_));
                for (int i = 0; i < totalFrames; ++i)
                    mono[i] = st->vocalChain.processDual(mono[i], outMono2Scratch_[size_t(i)]);
            } else {
                for (int i = 0; i < totalFrames; ++i) mono[i] = st->vocalChain.process(mono[i]);
            }
            // Stereo AudioPlaybackCapture music (48 kHz) mixed AFTER the vocal chain: zero added vocal latency,
            // and never blocks (empty FIFO -> vocal only).
            if (outRate_ == 48000 && !musicScratch_.empty()) {
                const int maxMusic = std::min(totalFrames, int(musicScratch_.size() / 2));
                musicFrames = st->pullMusicStereo(musicScratch_.data(), maxMusic);
            }
        }

        const int mask = testing ? st->chirpChanMask.load(std::memory_order_relaxed) : 3;
        const float pan = testing ? 0.f : std::clamp(st->vocalParams.outputPan.load(std::memory_order_relaxed), -1.f, 1.f);
        const float gL = (pan > 0.f) ? (1.f - pan) : 1.f;
        const float gR = (pan < 0.f) ? (1.f + pan) : 1.f;
        const float mg = (musicFrames > 0) ? st->musicGain.load(std::memory_order_relaxed) : 0.f;
        uint8_t* dst = static_cast<uint8_t*>(u->buffer);
        for (int i = 0; i < totalFrames; ++i) {
            float vl = mono[i] * gL;
            float vr = mono[i] * gR;
            float v = (outCh_ == 1) ? std::clamp(mono[i], -1.f, 1.f) : std::clamp(vl, -1.f, 1.f);
            if (i < musicFrames) {
                vl = softClip(vl + musicScratch_[size_t(i) * 2] * mg);
                vr = softClip(vr + musicScratch_[size_t(i) * 2 + 1] * mg);
                v = (outCh_ == 1) ? 0.5f * (vl + vr) : vl;
            } else {
                vl = std::clamp(vl, -1.f, 1.f);
                vr = std::clamp(vr, -1.f, 1.f);
            }
            for (int c = 0; c < outCh_; ++c) {
                const float chSrc = (outCh_ == 1) ? v : (c == 0 ? vl : (c == 1 ? vr : v));
                float chVal = (mask & (1 << std::min(c, 1))) ? chSrc : 0.f;
                if (outSubframe_ == 2) {
                    int16_t s = int16_t(std::lrintf(chVal * 32767.f));
                    dst[0] = uint8_t(s & 0xFF);
                    dst[1] = uint8_t((s >> 8) & 0xFF);
                } else if (outSubframe_ == 3) {
                    int32_t s = int32_t(std::lrintf(chVal * 8388607.f));
                    dst[0] = uint8_t(s & 0xFF);
                    dst[1] = uint8_t((s >> 8) & 0xFF);
                    dst[2] = uint8_t((s >> 16) & 0xFF);
                } else {
                    int32_t s = pcm32(chVal);
                    dst[0] = uint8_t(s & 0xFF);
                    dst[1] = uint8_t((s >> 8) & 0xFF);
                    dst[2] = uint8_t((s >> 16) & 0xFF);
                    dst[3] = uint8_t((s >> 24) & 0xFF);
                }
                dst += outSubframe_;
            }
        }
        st->updateOutMeters(mono, totalFrames);
        st->txFrames.store(N + totalFrames, std::memory_order_relaxed);
    }

    void accountOutUrb(const struct usbdevfs_urb* done) {
        auto* st = st_;
        if (done->status != 0) st->usbOutUrbErr.fetch_add(1, std::memory_order_relaxed);
        int ok = 0, bad = 0;
        for (int p = 0; p < done->number_of_packets; ++p) {
            if (done->iso_frame_desc[p].status == 0) ok++;
            else bad++;
        }
        if (ok) st->usbOutPktsOk.fetch_add(ok, std::memory_order_relaxed);
        if (bad) {
            st->usbOutPktsErr.fetch_add(bad, std::memory_order_relaxed);
            st->usbPktsErr.fetch_add(bad, std::memory_order_relaxed);
        }
    }

    void usbReaperLoop() {
        setpriority(PRIO_PROCESS, 0, -19);
        while (!stopFlag_.load(std::memory_order_acquire) && !usbDisconnected_.load(std::memory_order_relaxed)) {
            const bool pollMic2 = hasMic2_ && !usb2Disconnected_.load(std::memory_order_acquire);
            struct pollfd pfds[2]{
                {fd_, POLLOUT, 0},
                {pollMic2 ? fd2_ : -1, POLLOUT, 0}
            };
            const nfds_t nfds = pollMic2 ? 2 : 1;
            const int pr = poll(pfds, nfds, 15);
            if (pr == 0) continue;
            if (pr < 0) {
                const int err = errno;
                if (err == EINTR) continue;
                pollReapErrors_.fetch_add(1, std::memory_order_relaxed);
                requestRecovery(err);
                break;
            }
            if (pfds[0].revents & (POLLNVAL | POLLHUP | POLLERR)) {
                const int err = (pfds[0].revents & POLLNVAL) ? EBADF : ENODEV;
                pollReapErrors_.fetch_add(1, std::memory_order_relaxed);
                requestRecovery(err);
                break;
            }
            if (pollMic2 && (pfds[1].revents & (POLLNVAL | POLLHUP | POLLERR))) {
                disconnectMic2((pfds[1].revents & POLLNVAL) == 0);
            }
            if (pfds[0].revents & POLLOUT) {
                for (int i = 0; i < inNumUrbs_ + outNumUrbs_; ++i) {
                    if (stopFlag_.load(std::memory_order_acquire) || usbDisconnected_.load(std::memory_order_relaxed)) break;
                    struct usbdevfs_urb* done = nullptr;
                    const int result = ioctl(fd_, USBDEVFS_REAPURBNDELAY, &done);
                    if (result < 0 || !done) {
                        const int err = result < 0 ? errno : EIO;
                        if (err == EAGAIN) break; // completion queue empty
                        if (err == EINTR) continue;
                        pollReapErrors_.fetch_add(1, std::memory_order_relaxed);
                        requestRecovery(err);
                        break;
                    }
                    const bool isOut = done->endpoint != inEp_;
                    if (isOut) --inFlightOut_;
                    else --inFlightIn_;
                    if (done->status == -ENODEV || done->status == -ESHUTDOWN || done->status == -ENOENT) {
                        auto& errors = isOut ? st_->usbOutUrbErr : st_->usbInUrbErr;
                        errors.fetch_add(1, std::memory_order_relaxed);
                        requestRecovery(-done->status);
                        break;
                    }
                    if (isOut) {
                        accountOutUrb(done);
                        fillOutUrb(done, false);
                    } else {
                        processCompletedInUrb(done, nowMonoNs());
                    }
                    resubmit(done, isOut);
                }
            }
            if (pollMic2 && !usb2Disconnected_.load(std::memory_order_acquire) && (pfds[1].revents & POLLOUT)) {
                for (int i = 0; i < in2NumUrbs_; ++i) {
                    if (stopFlag_.load(std::memory_order_acquire) || usb2Disconnected_.load(std::memory_order_acquire)) break;
                    struct usbdevfs_urb* done = nullptr;
                    const int result = ioctl(fd2_, USBDEVFS_REAPURBNDELAY, &done);
                    if (result < 0 || !done) {
                        const int err = result < 0 ? errno : EIO;
                        if (err == EAGAIN) break;
                        if (err == EINTR) continue;
                        disconnectMic2(err == ENODEV || err == ESHUTDOWN);
                        break;
                    }
                    --inFlightIn2_;
                    if (done->status == -ENODEV || done->status == -ESHUTDOWN || done->status == -ENOENT) {
                        disconnectMic2(done->status != -ENOENT);
                        break;
                    }
                    processCompletedIn2Urb(done);
                    resubmitMic2(done);
                }
            }
        }
    }

    static aaudio_data_callback_result_t aaudioOutCallback(AAudioStream* s, void* user, void* audioData, int32_t numFrames) {
        auto* self = static_cast<UsbUacBackend*>(user);
        auto* st = self->st_;
        const int64_t tEntry = nowMonoNs();
        if (!self->adpfTidCaptured_.exchange(true, std::memory_order_relaxed)) {
            self->outTid_.store(int32_t(syscall(SYS_gettid)), std::memory_order_release);
        }

        if (self->stopFlag_.load(std::memory_order_acquire) || self->usbDisconnected_.load(std::memory_order_acquire)) {
            std::memset(audioData, 0, sizeof(float) * size_t(numFrames) * size_t(self->outCh_));
            return AAUDIO_CALLBACK_RESULT_STOP;
        }

        const int n = std::min(numFrames, self->maxOutFrames_);
        const int64_t N = st->txFrames.load(std::memory_order_relaxed);
        st->txCbLog.push({N, numFrames, tEntry});

        float* mono = self->outMonoScratch_.data();
        const bool testing = st->testActive.load(std::memory_order_acquire);
        if (testing) {
            self->wasTesting_ = true;
            st->renderChirpMono(mono, n, N, -1);
        } else {
            if (self->wasTesting_) {
                // Back to live monitoring after a chirp test: drop stale input, re-prime the vocal FIFO.
                st->resumeLiveAfterTest();
                self->wasTesting_ = false;
            }
            st->resampler.process(st->liveRing, mono, n, double(self->outRate_));
            st->vocalChain.syncParams(st->vocalParams);
            if (self->hasMic2_ && !self->usb2Disconnected_.load(std::memory_order_acquire)
                && int(self->outMono2Scratch_.size()) >= n) {
                float* mono2 = self->outMono2Scratch_.data();
                st->resampler2.process(st->liveRing2, mono2, n, double(self->outRate_));
                for (int i = 0; i < n; ++i) mono[i] = st->vocalChain.processDual(mono[i], mono2[i]);
            } else {
                for (int i = 0; i < n; ++i) mono[i] = st->vocalChain.process(mono[i]);
            }
        }

        const int mask = testing ? st->chirpChanMask.load(std::memory_order_relaxed) : 3;
        const float pan = testing ? 0.f : std::clamp(st->vocalParams.outputPan.load(std::memory_order_relaxed), -1.f, 1.f);
        const float gL = (pan > 0.f) ? (1.f - pan) : 1.f;
        const float gR = (pan < 0.f) ? (1.f + pan) : 1.f;
        float* out = static_cast<float*>(audioData);
        for (int i = 0; i < n; ++i) {
            for (int c = 0; c < self->outCh_; ++c) {
                const int lane = std::min(c, 1);
                const float g = (self->outCh_ == 1) ? 1.f : (lane == 0 ? gL : gR);
                out[i * self->outCh_ + c] = (mask & (1 << lane)) ? (mono[i] * g) : 0.f;
            }
        }
        if (numFrames > n) {
            std::memset(out + size_t(n) * size_t(self->outCh_), 0,
                        sizeof(float) * size_t(numFrames - n) * size_t(self->outCh_));
        }
        st->updateOutMeters(mono, n);
        st->txFrames.store(N + numFrames, std::memory_order_relaxed);

        const int64_t workNs = nowMonoNs() - tEntry;
        self->adpf_.reportWork(workNs);
        float workMs = float(nowMonoNs() - tEntry) * 1e-6f;
        float prevMax = st->cbMaxWorkMs.load(std::memory_order_relaxed);
        if (workMs > prevMax) st->cbMaxWorkMs.store(workMs, std::memory_order_relaxed);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    void telemetryLoop() {
        while (!stopFlag_.load(std::memory_order_acquire)) {
            int32_t tid = outTid_.load(std::memory_order_acquire);
            if (tid > 0 && !adpf_.created.load(std::memory_order_relaxed) && outBurst_ > 0 && outRate_ > 0) {
                adpf_.initForThread(tid, int64_t(1e9 * double(outBurst_) / double(outRate_)));
            }
            if (st_) pollTelemetry(*st_);
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }
    }

    SharedEngineState* st_ = nullptr;
    EngineConfig cfg_{};
    bool isDuplexUsb_ = false;

    int fd_ = -1;
    int usbSpeed_ = 2;
    uint8_t inEp_ = 0, outEp_ = 0;
    int inMaxPkt_ = 0, outMaxPkt_ = 0;
    int inCh_ = 1, outCh_ = 2;
    int inSubframe_ = 2, outSubframe_ = 2;
    int inRate_ = 48000, outRate_ = 48000;
    int inPeriodUs_ = 1000, outPeriodUs_ = 1000;
    double inUrbMs_ = 1.0;
    int inFramesPerUrb_ = 48;
    int inPktsPerUrb_ = 1, inNumUrbs_ = 16;
    int outPktsPerUrb_ = 1, outNumUrbs_ = 3;
    int outBurst_ = 192, maxOutFrames_ = 4096;
    int startupDiscardFrames_ = 0;
    double outFracAccum_ = 0.0;

    std::vector<struct usbdevfs_urb*> inUrbs_;
    std::vector<struct usbdevfs_urb*> outUrbs_;
    std::vector<float> usbInInterleavedScratch_;
    std::vector<float> usbInMonoScratch_;
    std::vector<float> outMonoScratch_;
    std::vector<float> musicScratch_;   // interleaved stereo music pulled per OUT URB

    // Optional secondary USB capture input (Dual USB Mic)
    bool hasMic2_ = false;
    int fd2_ = -1;
    uint8_t in2Ep_ = 0;
    int in2MaxPkt_ = 0, in2Ch_ = 1, in2Subframe_ = 2, in2Rate_ = 48000;
    int in2PeriodUs_ = 1000, in2PktsPerUrb_ = 1, in2NumUrbs_ = 16, in2FramesPerUrb_ = 48;
    double in2UrbMs_ = 1.0;
    int startupDiscardFrames2_ = 0;
    int inFlightIn2_ = 0;
    std::atomic<bool> usb2Disconnected_{false};
    std::vector<struct usbdevfs_urb*> in2Urbs_;
    std::vector<float> usbIn2InterleavedScratch_;
    std::vector<float> usbIn2MonoScratch_;
    std::vector<float> outMono2Scratch_;

    bool wasTesting_ = false;           // OUT thread only (E3 URB fill / E2 AAudio callback): test -> live edge
    std::atomic<int64_t> pollReapErrors_{0};

    AAudioStream* outStream_ = nullptr;
    int inFlightIn_ = 0, inFlightOut_ = 0;
    std::atomic<bool> closed_{true};
    std::atomic<bool> running_{false};
    std::atomic<bool> stopFlag_{false};
    std::atomic<bool> usbDisconnected_{false};
    std::atomic<bool> adpfTidCaptured_{false};
    std::atomic<int32_t> outTid_{0};
    AdpfHelper adpf_{};
    std::thread usbThread_;
    std::thread telemThread_;
};

std::shared_ptr<IAudioBackend> createUsbUacBackend() {
    return std::make_shared<UsbUacBackend>();
}

} // namespace kl
