#include "engine_base.h"
#include <aaudio/AAudio.h>
#include <cerrno>
#include <cstddef>
#include <cstdlib>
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

namespace kl {

static inline size_t roundUp64(size_t v) { return (v + 63u) & ~size_t(63u); }

// Re-attach Linux kernel snd-usb-audio driver after Direct UAC session finishes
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
        st_ = &st;
        cfg_ = cfg;
        const int64_t t0 = nowMonoNs();

        st.tel = EngineTelemetry{};
        isDuplexUsb_ = (cfg.backend == BACKEND_USB_UAC_DUPLEX);
        st.tel.backendName = isDuplexUsb_ ? "Direct USB UAC (IN+OUT)" : "Direct USB UAC IN -> AAudio OUT";

        if (cfg.usbFd < 0 || cfg.usbInEp == 0 || cfg.usbInMaxPkt <= 0) {
            st.tel.errorMsg = "Invalid USB UAC IN parameters (no USB audio device claimed)";
            return false;
        }
        if (isDuplexUsb_ && (cfg.usbOutEp == 0 || cfg.usbOutMaxPkt <= 0)) {
            st.tel.errorMsg = "USB device has no AudioStreaming OUT endpoint for USB Duplex mode";
            return false;
        }

        fd_ = cfg.usbFd;
        inEp_ = uint8_t(cfg.usbInEp);
        inMaxPkt_ = cfg.usbInMaxPkt;
        inCh_ = std::max(1, cfg.usbInChannels);
        inSubframe_ = std::clamp(cfg.usbInSubframeBytes, 2, 4);
        inRate_ = (cfg.usbInSampleRate > 0) ? cfg.usbInSampleRate : 48000;
        inPktsPerUrb_ = std::clamp(cfg.usbInPktsPerUrb, 1, 16);
        inNumUrbs_ = std::clamp(cfg.usbInNumUrbs, 4, 24);
        reapInCallback_ = (!isDuplexUsb_) && cfg.usbReapInCallback;

        // Allocate ISO IN URBs
        allocIsoUrbs(inUrbs_, inEp_, inMaxPkt_, inPktsPerUrb_, inNumUrbs_, false);
        usbInConvertScratch_.assign(size_t(inPktsPerUrb_ * inMaxPkt_ / std::max(1, inSubframe_) + 256), 0.f);

        if (isDuplexUsb_) {
            outEp_ = uint8_t(cfg.usbOutEp);
            outMaxPkt_ = cfg.usbOutMaxPkt;
            outCh_ = std::max(1, cfg.usbOutChannels);
            outSubframe_ = std::clamp(cfg.usbOutSubframeBytes, 2, 4);
            outRate_ = (cfg.usbOutSampleRate > 0) ? cfg.usbOutSampleRate : inRate_;
            outPktsPerUrb_ = std::clamp(cfg.usbOutPktsPerUrb, 1, 8);
            outNumUrbs_ = std::clamp(cfg.usbOutNumUrbs, 2, 6);
            allocIsoUrbs(outUrbs_, outEp_, outMaxPkt_, outPktsPerUrb_, outNumUrbs_, true);

            outBurst_ = std::max(1, outRate_ / 1000) * outPktsPerUrb_;
            outMonoScratch_.assign(size_t(outBurst_ * 4 + 256), 0.f);

            st.tel.open = true;
            st.tel.openMs = double(nowMonoNs() - t0) * 1e-6;
            st.tel.actualRateIn = inRate_;
            st.tel.actualRateOut = outRate_;
            st.tel.actualBurstIn = std::max(1, inRate_ / 1000) * inPktsPerUrb_;
            st.tel.actualBurstOut = outBurst_;
            st.tel.actualBufIn = st.tel.actualBurstIn;
            st.tel.actualBufOut = outBurst_ * outNumUrbs_;
            st.tel.actualCapIn = st.tel.actualBurstIn * inNumUrbs_;
            st.tel.actualCapOut = outBurst_ * outNumUrbs_;
            st.tel.actualPerfIn = 12;
            st.tel.actualPerfOut = 12;
            st.tel.actualChIn = inCh_;
            st.tel.actualChOut = outCh_;
            st.tel.actualFormatIn = (inSubframe_ == 2) ? 1 : 3;
            st.tel.actualFormatOut = (outSubframe_ == 2) ? 1 : 3;
            st.tel.tsSourceIn = "usbfs";
            st.tel.tsSourceOut = "usbfs";

            st.resetRuntime(double(inRate_), double(outRate_), double(st.tel.actualBurstIn) * 2.0);
            return true;
        }

        // --- Mode 1: Direct USB UAC IN -> AAudio Low-Latency OUT ---
        auto& testApi = AAudioTestingApi::get();
        st.tel.mmapApiAvailable = (testApi.isMMapUsed != nullptr);
        if (testApi.setMMapPolicy && cfg.mmapPolicy >= 1 && cfg.mmapPolicy <= 3) {
            testApi.setMMapPolicy(cfg.mmapPolicy);
        }

        AAudioStreamBuilder* b = nullptr;
        aaudio_result_t r = AAudio_createStreamBuilder(&b);
        if (r != AAUDIO_OK || !b) {
            st.tel.errorMsg = "AAudio builder failed for USB->AAudio";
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

        r = AAudioStreamBuilder_openStream(b, &outStream_);
        AAudioStreamBuilder_delete(b);
        if (r != AAUDIO_OK || !outStream_) {
            st.tel.errorMsg = std::string("AAudio out open failed: ") + AAudio_convertResultToText(r);
            close();
            return false;
        }

        outRate_ = AAudioStream_getSampleRate(outStream_);
        outCh_ = AAudioStream_getChannelCount(outStream_);
        outBurst_ = AAudioStream_getFramesPerBurst(outStream_);
        int outCap = AAudioStream_getBufferCapacityInFrames(outStream_);
        if (cfg.bufferBursts > 0 && outBurst_ > 0) {
            AAudioStream_setBufferSizeInFrames(outStream_, std::min(outCap, cfg.bufferBursts * outBurst_));
        }

        // Ensure enough in-flight USB URBs to cover >= 3x output burst duration when reaping in callback
        double outBurstMs = 1000.0 * double(outBurst_) / std::max(1, outRate_);
        int neededUrbs = std::clamp(int(std::ceil(outBurstMs * 3.0 / std::max(1, inPktsPerUrb_))) + 4, 8, 24);
        if (neededUrbs > inNumUrbs_) {
            freeIsoUrbs(inUrbs_);
            inNumUrbs_ = neededUrbs;
            allocIsoUrbs(inUrbs_, inEp_, inMaxPkt_, inPktsPerUrb_, inNumUrbs_, false);
        }

        maxOutFrames_ = std::max(outBurst_ * 8, 4096);
        outMonoScratch_.assign(size_t(maxOutFrames_), 0.f);

        st.tel.open = true;
        st.tel.openMs = double(nowMonoNs() - t0) * 1e-6;
        st.tel.actualRateIn = inRate_;
        st.tel.actualRateOut = outRate_;
        st.tel.actualBurstIn = std::max(1, inRate_ / 1000) * inPktsPerUrb_;
        st.tel.actualBurstOut = outBurst_;
        st.tel.actualBufIn = st.tel.actualBurstIn;
        st.tel.actualBufOut = AAudioStream_getBufferSizeInFrames(outStream_);
        st.tel.actualCapIn = st.tel.actualBurstIn * inNumUrbs_;
        st.tel.actualCapOut = outCap;
        st.tel.actualPerfIn = 12; // Direct usbfs = lowest latency
        st.tel.actualPerfOut = AAudioStream_getPerformanceMode(outStream_);
        st.tel.actualSharingIn = 0; // Exclusive USB claim
        st.tel.actualSharingOut = AAudioStream_getSharingMode(outStream_);
        st.tel.actualFormatIn = (inSubframe_ == 2) ? 1 : 3;
        st.tel.actualFormatOut = AAUDIO_FORMAT_PCM_FLOAT;
        st.tel.actualChIn = inCh_;
        st.tel.actualChOut = outCh_;
        st.tel.actualDeviceOut = AAudioStream_getDeviceId(outStream_);
        st.tel.actualUsage = AAudioStream_getUsage(outStream_);
        st.tel.mmapIn = true; // Direct DMA/usbfs
        st.tel.mmapOut = testApi.isMMapUsed ? testApi.isMMapUsed(outStream_) : (st.tel.actualSharingOut == 0);
        st.tel.tsSourceIn = "usbfs";

        // Target fill: ~2 ms (or 1 USB URB + 1 ms jitter margin)
        const double targetFill = std::max(double(st.tel.actualBurstIn) * 2.0, double(inRate_) * 0.002);
        st.resetRuntime(double(inRate_), double(outRate_), targetFill);
        return true;
    }

    bool start() override {
        if (!st_ || fd_ < 0 || inUrbs_.empty()) return false;
        stopFlag_.store(false, std::memory_order_relaxed);
        running_.store(true, std::memory_order_release);
        usbDisconnected_.store(false, std::memory_order_relaxed);
        outFracAccum_ = 0.0;

        // Submit all IN URBs
        for (auto* u : inUrbs_) {
            if (submitUrb(u) < 0) {
                st_->tel.errorMsg = std::string("USBDEVFS_SUBMITURB IN failed: errno=") + std::to_string(errno);
                stop();
                return false;
            }
        }

        if (isDuplexUsb_) {
            // Prime silent OUT URBs and run dedicated duplex USB loop thread
            for (auto* u : outUrbs_) {
                fillOutUrb(u, true);
                if (submitUrb(u) < 0) {
                    st_->tel.errorMsg = std::string("USBDEVFS_SUBMITURB OUT failed: errno=") + std::to_string(errno);
                    stop();
                    return false;
                }
            }
            usbThread_ = std::thread(&UsbUacBackend::usbDuplexLoop, this);
        } else {
            if (!reapInCallback_) {
                usbThread_ = std::thread(&UsbUacBackend::usbInReaperLoop, this);
            }
            aaudio_result_t r = AAudioStream_requestStart(outStream_);
            if (r != AAUDIO_OK) {
                st_->tel.errorMsg = std::string("AAudio out start failed: ") + AAudio_convertResultToText(r);
                stop();
                return false;
            }
            telemThread_ = std::thread(&UsbUacBackend::telemetryLoop, this);
        }

        st_->tel.running = true;
        return true;
    }

    void stop() override {
        stopFlag_.store(true, std::memory_order_release);
        running_.store(false, std::memory_order_release);
        if (telemThread_.joinable()) telemThread_.join();
        if (outStream_) AAudioStream_requestStop(outStream_);
        if (fd_ >= 0) {
            for (auto* u : inUrbs_) ioctl(fd_, USBDEVFS_DISCARDURB, u);
            for (auto* u : outUrbs_) ioctl(fd_, USBDEVFS_DISCARDURB, u);
        }
        if (usbThread_.joinable()) usbThread_.join();
        // Drain any remaining discarded URBs non-blocking
        if (fd_ >= 0) {
            struct usbdevfs_urb* done = nullptr;
            int guard = 0;
            while (guard++ < 64 && ioctl(fd_, USBDEVFS_REAPURBNDELAY, &done) == 0) {}
        }
        if (st_) st_->tel.running = false;
        adpf_.close();
    }

    void close() override {
        stop();
        if (outStream_) { AAudioStream_close(outStream_); outStream_ = nullptr; }
        freeIsoUrbs(inUrbs_);
        freeIsoUrbs(outUrbs_);
        fd_ = -1; // Owned & closed by Java UsbDeviceConnection
        if (st_) st_->tel.open = false;
    }

    void pollTelemetry(SharedEngineState& st) override {
        if (!running_.load(std::memory_order_acquire)) return;
        st.tel.usbPacketsOk = st.usbPktsOk.load(std::memory_order_relaxed);
        st.tel.usbPacketsErr = st.usbPktsErr.load(std::memory_order_relaxed);
        st.tel.ringFillMs = 1000.0 * double(st.liveRing.availableToRead()) / std::max(1, inRate_);
        st.tel.driftPpm = (st.resampler.lastRatio / std::max(1e-9, st.resampler.baseRatio) - 1.0) * 1e6;
        st.tel.cbMaxWorkMs = st.cbMaxWorkMs.load(std::memory_order_relaxed);
        st.tel.repInMs = double(inPktsPerUrb_) * 1.0 + 1.0;

        if (outStream_) {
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
            st.tel.xrunsOut = AAudioStream_getXRunCount(outStream_);
            st.tel.actualBufOut = AAudioStream_getBufferSizeInFrames(outStream_);
            st.tel.adpfActive = (adpf_.session != nullptr);
        }
    }

private:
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
            for (int p = 0; p < pktsPerUrb; ++p) {
                u->iso_frame_desc[p].length = uint32_t(maxPkt);
            }
            list.push_back(u);
        }
    }

    static void freeIsoUrbs(std::vector<struct usbdevfs_urb*>& list) {
        for (auto* u : list) {
            if (u) {
                std::free(u->buffer);
                std::free(u);
            }
        }
        list.clear();
    }

    int submitUrb(struct usbdevfs_urb* u) {
        u->status = 0;
        u->actual_length = 0;
        u->error_count = 0;
        u->start_frame = 0;
        for (int p = 0; p < u->number_of_packets; ++p) {
            u->iso_frame_desc[p].actual_length = 0;
            u->iso_frame_desc[p].status = 0;
        }
        return ioctl(fd_, USBDEVFS_SUBMITURB, u);
    }

    int convertUsbPacketToMono(const uint8_t* bytes, int byteLen, float* dst, int maxDst) {
        const int stride = inCh_ * inSubframe_;
        if (stride <= 0 || byteLen < stride) return 0;
        const int frames = std::min(byteLen / stride, maxDst);
        if (inSubframe_ == 2) {
            constexpr float inv = 1.0f / 32768.0f;
            for (int i = 0; i < frames; ++i) {
                const uint8_t* p = bytes + i * stride;
                int16_t s = int16_t(uint16_t(p[0]) | (uint16_t(p[1]) << 8));
                dst[i] = float(s) * inv;
            }
        } else if (inSubframe_ == 3) {
            constexpr float inv = 1.0f / 2147483648.0f;
            for (int i = 0; i < frames; ++i) {
                const uint8_t* p = bytes + i * stride;
                int32_t v = int32_t((uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16)) << 8);
                dst[i] = float(v) * inv;
            }
        } else {
            constexpr float inv = 1.0f / 2147483648.0f;
            for (int i = 0; i < frames; ++i) {
                const uint8_t* p = bytes + i * stride;
                int32_t v = int32_t(uint32_t(p[0]) | (uint32_t(p[1]) << 8) |
                                    (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24));
                dst[i] = float(v) * inv;
            }
        }
        return frames;
    }

    void processCompletedInUrb(struct usbdevfs_urb* done, int64_t tReap) {
        auto* st = st_;
        const uint8_t* base = static_cast<const uint8_t*>(done->buffer);
        size_t off = 0;
        int totalFrames = 0;
        for (int p = 0; p < done->number_of_packets; ++p) {
            const auto& d = done->iso_frame_desc[p];
            if (d.status == 0 && d.actual_length > 0) {
                int avail = int(usbInConvertScratch_.size()) - totalFrames;
                if (avail > 0) {
                    int f = convertUsbPacketToMono(base + off, int(d.actual_length),
                                                   usbInConvertScratch_.data() + totalFrames, avail);
                    totalFrames += f;
                }
                st->usbPktsOk.fetch_add(1, std::memory_order_relaxed);
            } else if (d.status != 0) {
                st->usbPktsErr.fetch_add(1, std::memory_order_relaxed);
            }
            off += d.length; // CRITICAL: advance by REQUESTED length, never actual_length!
        }

        if (totalFrames > 0) {
            const int64_t N = st->rxFrames.load(std::memory_order_relaxed);
            st->rxCbLog.push({N, totalFrames, tReap});
            st->captureRing.writeMono(usbInConvertScratch_.data(), totalFrames, N);
            st->liveRing.write(usbInConvertScratch_.data(), size_t(totalFrames));
            st->updateInMeters(usbInConvertScratch_.data(), totalFrames);
            st->rxFrames.store(N + totalFrames, std::memory_order_relaxed);
        }
    }

    void reapInNonBlocking() {
        if (fd_ < 0 || usbDisconnected_.load(std::memory_order_relaxed)) return;
        struct usbdevfs_urb* done = nullptr;
        int guard = 0;
        while (guard++ < 32 && ioctl(fd_, USBDEVFS_REAPURBNDELAY, &done) == 0) {
            const int64_t tReap = nowMonoNs();
            if (!done) break;
            if (done->status == -ENODEV || done->status == -ESHUTDOWN) {
                usbDisconnected_.store(true, std::memory_order_relaxed);
                st_->tel.errorMsg = "USB audio device disconnected";
                break;
            }
            if (done->status != -ENOENT) {
                processCompletedInUrb(done, tReap);
                if (!stopFlag_.load(std::memory_order_acquire)) {
                    submitUrb(done);
                }
            }
        }
    }

    void fillOutUrb(struct usbdevfs_urb* u, bool silent) {
        auto* st = st_;
        const int64_t tNow = nowMonoNs();
        const int stride = outCh_ * outSubframe_;
        const double nominalFramesPerPkt = double(outRate_) / 1000.0; // assumes 1ms FS / bInterval=4 HS
        int totalFrames = 0;
        int pktFrames[16]{};

        for (int p = 0; p < u->number_of_packets && p < 16; ++p) {
            outFracAccum_ += nominalFramesPerPkt;
            int f = int(outFracAccum_);
            outFracAccum_ -= double(f);
            int maxF = outMaxPkt_ / std::max(1, stride);
            f = std::clamp(f, 1, maxF);
            pktFrames[p] = f;
            u->iso_frame_desc[p].length = uint32_t(f * stride);
            totalFrames += f;
        }
        u->buffer_length = totalFrames * stride;

        const int64_t N = st->txFrames.load(std::memory_order_relaxed);
        st->txCbLog.push({N, totalFrames, tNow});

        float* mono = outMonoScratch_.data();
        const bool testing = st->testActive.load(std::memory_order_acquire);
        if (silent) {
            std::memset(mono, 0, sizeof(float) * size_t(totalFrames));
        } else if (testing) {
            st->renderChirpMono(mono, totalFrames, N, -1);
        } else {
            st->resampler.process(st->liveRing, mono, totalFrames, double(outRate_));
            st->vocalChain.syncParams(st->vocalParams);
            for (int i = 0; i < totalFrames; ++i) {
                mono[i] = st->vocalChain.process(mono[i]);
            }
        }

        const int mask = testing ? st->chirpChanMask.load(std::memory_order_relaxed) : 3;
        uint8_t* dst = static_cast<uint8_t*>(u->buffer);
        for (int i = 0; i < totalFrames; ++i) {
            float v = std::clamp(mono[i], -1.f, 1.f);
            for (int c = 0; c < outCh_; ++c) {
                float chVal = (mask & (1 << std::min(c, 1))) ? v : 0.f;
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
                    int32_t s = int32_t(std::lrintf(chVal * 2147483647.f));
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

    void usbInReaperLoop() {
        setpriority(PRIO_PROCESS, 0, -19);
        struct pollfd pfd{fd_, POLLOUT, 0};
        while (!stopFlag_.load(std::memory_order_acquire) && !usbDisconnected_.load(std::memory_order_relaxed)) {
            int pr = poll(&pfd, 1, 20);
            if (pr > 0) {
                if (pfd.revents & (POLLHUP | POLLERR)) {
                    usbDisconnected_.store(true, std::memory_order_relaxed);
                    break;
                }
                reapInNonBlocking();
            }
        }
    }

    void usbDuplexLoop() {
        setpriority(PRIO_PROCESS, 0, -19);
        struct pollfd pfd{fd_, POLLOUT, 0};
        while (!stopFlag_.load(std::memory_order_acquire) && !usbDisconnected_.load(std::memory_order_relaxed)) {
            int pr = poll(&pfd, 1, 20);
            if (pr <= 0) continue;
            if (pfd.revents & (POLLHUP | POLLERR)) {
                usbDisconnected_.store(true, std::memory_order_relaxed);
                st_->tel.errorMsg = "USB audio interface disconnected";
                break;
            }
            struct usbdevfs_urb* done = nullptr;
            while (ioctl(fd_, USBDEVFS_REAPURBNDELAY, &done) == 0) {
                const int64_t tReap = nowMonoNs();
                if (!done) break;
                if (done->status == -ENODEV || done->status == -ESHUTDOWN) {
                    usbDisconnected_.store(true, std::memory_order_relaxed);
                    break;
                }
                if (done->status == -ENOENT) continue;
                intptr_t tag = reinterpret_cast<intptr_t>(done->usercontext);
                if (tag < 1000) {
                    processCompletedInUrb(done, tReap);
                    if (!stopFlag_.load(std::memory_order_acquire)) submitUrb(done);
                } else {
                    if (!stopFlag_.load(std::memory_order_acquire)) {
                        fillOutUrb(done, false);
                        submitUrb(done);
                    }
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

        // Reap USB ISO IN URBs directly on this SCHED_FIFO thread when enabled!
        if (self->reapInCallback_) {
            self->reapInNonBlocking();
        }

        const int n = std::min(numFrames, self->maxOutFrames_);
        const int64_t N = st->txFrames.load(std::memory_order_relaxed);
        st->txCbLog.push({N, n, tEntry});

        float* mono = self->outMonoScratch_.data();
        const bool testing = st->testActive.load(std::memory_order_acquire);
        if (testing) {
            st->renderChirpMono(mono, n, N, -1);
        } else {
            st->resampler.process(st->liveRing, mono, n, double(self->outRate_));
            st->vocalChain.syncParams(st->vocalParams);
            for (int i = 0; i < n; ++i) {
                mono[i] = st->vocalChain.process(mono[i]);
            }
        }

        const int mask = testing ? st->chirpChanMask.load(std::memory_order_relaxed) : 3;
        float* out = static_cast<float*>(audioData);
        for (int i = 0; i < n; ++i) {
            for (int c = 0; c < self->outCh_; ++c) {
                out[i * self->outCh_ + c] = (mask & (1 << std::min(c, 1))) ? mono[i] : 0.f;
            }
        }
        st->updateOutMeters(mono, n);
        st->txFrames.store(N + n, std::memory_order_relaxed);

        const int64_t workNs = nowMonoNs() - tEntry;
        self->adpf_.reportWork(workNs);
        float workMs = float(workNs) * 1e-6f;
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
    bool reapInCallback_ = true;

    int fd_ = -1;
    uint8_t inEp_ = 0, outEp_ = 0;
    int inMaxPkt_ = 0, outMaxPkt_ = 0;
    int inCh_ = 1, outCh_ = 2;
    int inSubframe_ = 2, outSubframe_ = 2;
    int inRate_ = 48000, outRate_ = 48000;
    int inPktsPerUrb_ = 1, inNumUrbs_ = 12;
    int outPktsPerUrb_ = 1, outNumUrbs_ = 3;
    int outBurst_ = 192, maxOutFrames_ = 4096;
    double outFracAccum_ = 0.0;

    std::vector<struct usbdevfs_urb*> inUrbs_;
    std::vector<struct usbdevfs_urb*> outUrbs_;
    std::vector<float> usbInConvertScratch_;
    std::vector<float> outMonoScratch_;

    AAudioStream* outStream_ = nullptr;
    std::atomic<bool> running_{false};
    std::atomic<bool> stopFlag_{false};
    std::atomic<bool> usbDisconnected_{false};
    std::atomic<bool> adpfTidCaptured_{false};
    std::atomic<int32_t> outTid_{0};
    AdpfHelper adpf_{};
    std::thread usbThread_;
    std::thread telemThread_;
};

std::unique_ptr<IAudioBackend> createUsbUacBackend() {
    return std::make_unique<UsbUacBackend>();
}

} // namespace kl
