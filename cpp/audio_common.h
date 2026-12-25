#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <dlfcn.h>
#include <mutex>
#include <sstream>
#include <string>
#include <type_traits>
#include <vector>

#ifdef __ANDROID__
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <android/performance_hint.h>
#define KLOGI(fmt, ...) __android_log_print(ANDROID_LOG_INFO, "KaraokeLab", fmt, ##__VA_ARGS__)
#define KLOGW(fmt, ...) __android_log_print(ANDROID_LOG_WARN, "KaraokeLab", fmt, ##__VA_ARGS__)
#define KLOGE(fmt, ...) __android_log_print(ANDROID_LOG_ERROR, "KaraokeLab", fmt, ##__VA_ARGS__)
#else
#define KLOGI(fmt, ...) std::printf("[I] " fmt "\n", ##__VA_ARGS__)
#define KLOGW(fmt, ...) std::printf("[W] " fmt "\n", ##__VA_ARGS__)
#define KLOGE(fmt, ...) std::printf("[E] " fmt "\n", ##__VA_ARGS__)
#endif

namespace kl {

inline int64_t nowMonoNs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return int64_t(ts.tv_sec) * 1000000000LL + int64_t(ts.tv_nsec);
}

inline std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (char c : s) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", (unsigned char)c);
                    out += buf;
                } else {
                    out += c;
                }
        }
    }
    return out;
}

inline int32_t pcm32(float x) {
    if (!std::isfinite(x)) return 0;
    const int64_t value = std::llround(std::clamp(double(x), -1.0, 1.0) * 2147483648.0);
    return int32_t(std::clamp<int64_t>(value, INT32_MIN, INT32_MAX));
}

// ---------- Wait-free SPSC Ring Buffer (power-of-two size) ----------
template <typename T>
class SpscRing {
public:
    explicit SpscRing(size_t pow2Size = 65536) : buf_(pow2Size), mask_(pow2Size - 1) {}

    void reset() {
        r_.store(0, std::memory_order_relaxed);
        w_.store(0, std::memory_order_relaxed);
    }

    size_t capacity() const { return buf_.size(); }

    size_t availableToRead() const {
        // A telemetry reader may sample cursors from different turns of the ring.
        const uint64_t wi = w_.load(std::memory_order_acquire);
        const uint64_t ri = r_.load(std::memory_order_relaxed);
        return wi >= ri ? size_t(std::min<uint64_t>(wi - ri, capacity())) : 0;
    }

    size_t availableToWrite() const {
        const uint64_t ri = r_.load(std::memory_order_acquire);
        const uint64_t wi = w_.load(std::memory_order_relaxed);
        return wi >= ri ? capacity() - size_t(std::min<uint64_t>(wi - ri, capacity())) : 0;
    }

    size_t write(const T* src, size_t n) {
        const uint64_t wi = w_.load(std::memory_order_relaxed);
        const uint64_t ri = r_.load(std::memory_order_acquire);
        const size_t avail = buf_.size() - size_t(wi - ri);
        if (n > avail) n = avail;
        for (size_t i = 0; i < n; ++i) {
            buf_[(wi + i) & mask_] = src[i];
        }
        w_.store(wi + n, std::memory_order_release);
        return n;
    }

    size_t read(T* dst, size_t n) {
        const uint64_t ri = r_.load(std::memory_order_relaxed);
        const uint64_t wi = w_.load(std::memory_order_acquire);
        const size_t avail = size_t(wi - ri);
        if (n > avail) n = avail;
        for (size_t i = 0; i < n; ++i) {
            dst[i] = buf_[(ri + i) & mask_];
        }
        r_.store(ri + n, std::memory_order_release);
        return n;
    }

    size_t skip(size_t n) {
        const uint64_t ri = r_.load(std::memory_order_relaxed);
        const uint64_t wi = w_.load(std::memory_order_acquire);
        const size_t avail = size_t(wi - ri);
        if (n > avail) n = avail;
        r_.store(ri + n, std::memory_order_release);
        return n;
    }

private:
    std::vector<T> buf_;
    const uint64_t mask_;
    alignas(64) std::atomic<uint64_t> w_{0};
    alignas(64) std::atomic<uint64_t> r_{0};
};

// ---------- Multi-Channel Auto / L / R / SUM Input Mixer ----------
// Solves right-only mics AND dual-mic wireless karaoke receivers (Mic 1 = L, Mic 2 = R)
struct ChannelMixer {
    // mode: 0=AUTO (sum all channels within -20 dB of hottest), 1=L, 2=R, 3=SUM
    float chMs[8] = {0.f};
    std::atomic<float> chRmsL{0.f};
    std::atomic<float> chRmsR{0.f};

    void reset() {
        for (float& v : chMs) v = 0.f;
        chRmsL.store(0.f, std::memory_order_relaxed);
        chRmsR.store(0.f, std::memory_order_relaxed);
    }

    inline void mixInterleavedFloat(const float* src, int n, int ch, int mode, float* dst) {
        if (ch <= 1) {
            std::memcpy(dst, src, sizeof(float) * size_t(n));
            float s2 = 0.f;
            for (int i = 0; i < n; ++i) s2 += src[i] * src[i];
            chMs[0] = 0.85f * chMs[0] + 0.15f * (s2 / std::max(1, n));
            chRmsL.store(std::sqrt(chMs[0]), std::memory_order_relaxed);
            chRmsR.store(0.f, std::memory_order_relaxed);
            return;
        }
        const int cCount = std::min(ch, 8);
        float blkMs[8] = {0.f};
        for (int i = 0; i < n; ++i) {
            for (int c = 0; c < cCount; ++c) {
                float v = src[i * ch + c];
                blkMs[c] += v * v;
            }
        }
        float hot = 1e-12f;
        for (int c = 0; c < cCount; ++c) {
            chMs[c] = 0.85f * chMs[c] + 0.15f * (blkMs[c] / std::max(1, n));
            if (chMs[c] > hot) hot = chMs[c];
        }
        chRmsL.store(std::sqrt(chMs[0]), std::memory_order_relaxed);
        chRmsR.store(cCount > 1 ? std::sqrt(chMs[1]) : 0.f, std::memory_order_relaxed);

        bool use[8] = {false};
        int active = 0;
        for (int c = 0; c < cCount; ++c) {
            if (mode == 3) use[c] = true;
            else if (mode == 1) use[c] = (c == 0);
            else if (mode == 2) use[c] = (c == 1);
            else use[c] = (chMs[c] >= hot * 0.01f); // AUTO: within -20 dB of hottest channel
            if (use[c]) active++;
        }
        if (active == 0) use[0] = true;

        for (int i = 0; i < n; ++i) {
            float s = 0.f;
            for (int c = 0; c < cCount; ++c) {
                if (use[c]) s += src[i * ch + c];
            }
            dst[i] = s;
        }
    }
};

// ---------- 4-point Hermite + Min-Fill Servo + Crossfaded Catch-Up Resampler ----------
struct DriftResampler {
    static constexpr int kXfadeLen = 96;
    float h[4] = {0.f, 0.f, 0.f, 0.f};
    float xfadeOld[kXfadeLen] = {0.f};
    int xfadeRem = 0;

    double phase = 0.0;
    double fsIn_ = 48000.0;
    double inBurst_ = 48.0;
    std::atomic<double> margin{48.0}; // safety margin above empty point (~1 ms), grows on underrun
    double baseMargin = 48.0;      // configured margin; grown margin decays back toward it
    double cleanOutFrames = 0.0;   // output frames rendered since the last underrun
    double decayAccumFrames = 0.0; // output frames accumulated toward the next 1 s decay step
    // Margin decay: after kDecayHoldSec of zero underruns, shrink by kDecayStepFrames per clean second.
    static constexpr double kDecayHoldSec = 10.0;
    static constexpr double kDecayStepFrames = 4.0;
    double minEma = -1.0;          // smoothed rolling minimum post-consumption fill
    double winMin = 1e9;
    int winCbs = 0;
    int winLen = 200;              // ~1.0-1.5 s worth of callbacks
    double fillEma = 0.0;
    double integral = 0.0;
    double baseRatio = 1.0;        // fs_in / fs_out
    std::atomic<double> lastRatio{1.0};
    bool primed = false;
    std::atomic<int64_t> underruns{0};
    int64_t trims = 0;

    void reset(double fsIn, double fsOut, double marginFrames, double inBurstFrames = 48.0) {
        h[0] = h[1] = h[2] = h[3] = 0.f;
        xfadeRem = 0;
        phase = 0.0;
        fsIn_ = (fsIn > 0.0) ? fsIn : 48000.0;
        inBurst_ = std::max(16.0, inBurstFrames);
        baseRatio = (fsOut > 0.0) ? (fsIn_ / fsOut) : 1.0;
        lastRatio = baseRatio;
        margin = std::max(24.0, marginFrames);
        baseMargin = margin;
        cleanOutFrames = 0.0;
        decayAccumFrames = 0.0;
        minEma = -1.0;
        winMin = 1e9;
        winCbs = 0;
        winLen = 150;
        fillEma = margin;
        integral = 0.0;
        primed = false;
        underruns = 0;
        trims = 0;
    }

    static inline float hermite4(float xm1, float x0, float x1, float x2, float t) {
        const float c0 = x0;
        const float c1 = 0.5f * (x1 - xm1);
        const float c2 = xm1 - 2.5f * x0 + 2.0f * x1 - 0.5f * x2;
        const float c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1);
        return ((c3 * t + c2) * t + c1) * t + c0;
    }

    inline bool advanceOne(SpscRing<float>& ring) {
        float s = 0.f;
        if (ring.read(&s, 1) != 1) return false;
        h[0] = h[1];
        h[1] = h[2];
        h[2] = h[3];
        h[3] = s;
        return true;
    }

    // Pulls n output frames from mono SPSC ring with min-fill servo & click-free catch-up skip.
    bool process(SpscRing<float>& ring, float* out, int n, double fsOut) {
        const double outRate = (fsOut > 0.0) ? fsOut : 48000.0;
        winLen = std::clamp(int(std::lround(1.0 * outRate / std::max(1, n))), 20, 400);

        size_t avail = ring.availableToRead();
        const double initialMargin = margin.load(std::memory_order_relaxed);
        const double primeNeed = initialMargin + double(n) * baseRatio + 4.0;
        if (!primed) {
            if (double(avail) < primeNeed) {
                std::memset(out, 0, sizeof(float) * size_t(n));
                return true;
            }
            // Trim any startup backlog cleanly to margin + n
            if (double(avail) > primeNeed + inBurst_ + 64.0) {
                ring.skip(avail - size_t(primeNeed));
            }
            for (int i = 0; i < 4; ++i) {
                float s = 0.f;
                ring.read(&s, 1);
                h[i] = s;
            }
            phase = 0.0;
            minEma = initialMargin;
            winMin = 1e9;
            winCbs = 0;
            fillEma = double(ring.availableToRead());
            primed = true;
        } else {
            // Tight hardCap prevents stall backlogs from sitting at >100 ms
            const size_t hardCap = size_t(initialMargin + double(n) * baseRatio + 2.0 * inBurst_ + 256.0);
            if (avail > hardCap) {
                size_t drop = avail - size_t(initialMargin + double(n) * baseRatio + inBurst_ * 0.5);
                startCrossfadeSkip(ring, drop);
            }
        }

        const double rho = lastRatio.load(std::memory_order_relaxed);
        for (int i = 0; i < n; ++i) {
            while (phase >= 1.0) {
                if (!advanceOne(ring)) {
                    for (int j = i; j < n; ++j) out[j] = 0.f;
                    underruns.fetch_add(1, std::memory_order_relaxed);
                    // Adaptively grow safety margin on underrun (capped at 12 ms)
                    const double grown = initialMargin + std::max(24.0, inBurst_ * 0.25);
                    margin.store(std::min(grown, 0.012 * fsIn_), std::memory_order_relaxed);
                    cleanOutFrames = 0.0;
                    decayAccumFrames = 0.0;
                    primed = false;
                    return false;
                }
                phase -= 1.0;
            }
            float y = hermite4(h[0], h[1], h[2], h[3], float(phase));
            if (xfadeRem > 0) {
                int idx = kXfadeLen - xfadeRem;
                float a = float(xfadeRem) / float(kXfadeLen);
                y = a * xfadeOld[idx] + (1.f - a) * y;
                xfadeRem--;
            }
            out[i] = y;
            phase += rho;
        }

        decayMargin(n, outRate);
        const double currentMargin = margin.load(std::memory_order_relaxed);

        // Measure post-consumption fill (fixed phase) and update rolling minimum servo
        const double postFill = double(ring.availableToRead());
        fillEma += 0.04 * (postFill - fillEma);
        if (postFill < winMin) winMin = postFill;

        if (++winCbs >= winLen) {
            minEma = (minEma < 0.0) ? winMin : (0.65 * minEma + 0.35 * winMin);
            // If standing excess > 2.5 ms for an entire window, crossfade-skip it immediately!
            const double excessThresh = currentMargin + 2.5e-3 * fsIn_;
            if (winMin > excessThresh && postFill > excessThresh) {
                size_t drop = size_t(winMin - currentMargin);
                if (drop > 32 && ring.availableToRead() > drop + kXfadeLen + 8) {
                    startCrossfadeSkip(ring, drop);
                    minEma = currentMargin;
                }
            }
            winMin = 1e9;
            winCbs = 0;
        }

        const double ctrlRef = (minEma >= 0.0) ? minEma : fillEma;
        const double err = ctrlRef - currentMargin;
        const double dt = double(n) / outRate;
        const double kp = 2.1e-5;
        const double ki = 5.2e-6;
        integral = std::clamp(integral + err * dt, -300.0, 300.0);
        const double maxCorr = (std::fabs(err) > 0.001 * fsIn_) ? 4e-3 : 1.5e-3;
        const double corr = std::clamp(kp * err + ki * integral, -maxCorr, maxCorr);
        lastRatio.store(baseRatio * (1.0 + corr), std::memory_order_relaxed);
        return true;
    }

    // Gradual decay of an underrun-grown margin back toward baseMargin, so one transient glitch
    // doesn't inflate latency for the rest of the session: after 10 s without underruns,
    // -4 frames per further clean second (floored at baseMargin).
    void decayMargin(int n, double outRate) {
        cleanOutFrames += double(n);
        double remaining = margin.load(std::memory_order_relaxed);
        if (remaining <= baseMargin) { decayAccumFrames = 0.0; return; }
        if (cleanOutFrames < kDecayHoldSec * outRate) return;
        decayAccumFrames += double(n);
        while (decayAccumFrames >= outRate) {
            decayAccumFrames -= outRate;
            remaining = std::max(baseMargin, remaining - kDecayStepFrames);
            margin.store(remaining, std::memory_order_relaxed);
        }
    }

private:
    void startCrossfadeSkip(SpscRing<float>& ring, size_t drop) {
        // Save kXfadeLen samples from old position, then skip forward for click-free catch-up
        for (int k = 0; k < kXfadeLen; ++k) {
            float s = 0.f;
            if (ring.read(&s, 1) == 1) xfadeOld[k] = s;
            else xfadeOld[k] = h[3];
        }
        if (drop > size_t(kXfadeLen)) {
            ring.skip(drop - size_t(kXfadeLen));
        }
        xfadeRem = kXfadeLen;
        trims++;
    }
};

// ---------- Callback & Hardware Timestamp Anchors ----------
struct CbStamp {
    int64_t frame;
    int32_t count;
    int64_t tEntryNs;
};

struct HwStamp {
    int64_t framePos;
    int64_t timeNs;
};

template <typename T, size_t CAP>
class LockFreeLog {
public:
    void reset() { writeIdx_.store(0, std::memory_order_relaxed); }
    // One writer per log. Atomic payloads keep a reader safe even if it is
    // descheduled across a wrap. Seeing a newer field also makes the writer's
    // preceding invalidation visible to the final generation check.
    void push(const T& item) {
        const uint64_t idx = writeIdx_.load(std::memory_order_relaxed);
        Slot& slot = buf_[idx & (CAP - 1)];
        slot.generation.store(0, std::memory_order_relaxed);
        if constexpr (std::is_same_v<T, CbStamp>) {
            slot.frame.store(item.frame, std::memory_order_release);
            slot.count.store(item.count, std::memory_order_release);
            slot.time.store(item.tEntryNs, std::memory_order_release);
        } else {
            slot.frame.store(item.framePos, std::memory_order_release);
            slot.time.store(item.timeNs, std::memory_order_release);
        }
        slot.generation.store(idx + 1, std::memory_order_release);
        writeIdx_.store(idx + 1, std::memory_order_release);
    }
    std::vector<T> snapshot(size_t maxCount = CAP) const {
        const uint64_t wi = writeIdx_.load(std::memory_order_acquire);
        const uint64_t n = std::min<uint64_t>({wi, CAP, maxCount});
        std::vector<T> out;
        out.reserve(size_t(n));
        const uint64_t start = wi - n;
        for (uint64_t i = start; i < wi; ++i) {
            const Slot& slot = buf_[i & (CAP - 1)];
            if (slot.generation.load(std::memory_order_acquire) != i + 1) continue;
            const auto frame = slot.frame.load(std::memory_order_acquire);
            const auto time = slot.time.load(std::memory_order_acquire);
            T item;
            if constexpr (std::is_same_v<T, CbStamp>)
                item = {frame, slot.count.load(std::memory_order_acquire), time};
            else
                item = {frame, time};
            if (slot.generation.load(std::memory_order_acquire) == i + 1) out.push_back(item);
        }
        return out;
    }
private:
    struct Slot {
        std::atomic<uint64_t> generation{0};
        std::atomic<int64_t> frame{0}, time{0};
        std::atomic<int32_t> count{0};
    };
    Slot buf_[CAP]{};
    alignas(64) std::atomic<uint64_t> writeIdx_{0};
};

struct AnchorFit {
    bool valid = false;
    double anchorNs = 0.0;
    double residStdMs = 0.0;
    double driftPpm = 0.0;
    double meanPeriodMs = 0.0;
    double maxPeriodMs = 0.0;
    int count = 0;
};

inline AnchorFit fitCallbackAnchor(const std::vector<CbStamp>& stamps, double fs, bool isRx,
                                   int64_t minTimeNs, int64_t maxTimeNs) {
    AnchorFit f;
    if (fs <= 0.0 || stamps.size() < 4) return f;
    const double nsPerFrame = 1e9 / fs;
    std::vector<double> offsets;
    std::vector<std::pair<double, double>> pts;
    int64_t prevT = 0;
    double sumPeriod = 0.0;
    int periodN = 0;
    for (const auto& s : stamps) {
        if (s.tEntryNs < minTimeNs || s.tEntryNs > maxTimeNs) continue;
        if (prevT > 0) {
            double pMs = double(s.tEntryNs - prevT) * 1e-6;
            sumPeriod += pMs;
            f.maxPeriodMs = std::max(f.maxPeriodMs, pMs);
            periodN++;
        }
        prevT = s.tEntryNs;
        const double frm = isRx ? double(s.frame + s.count) : double(s.frame);
        const double off = double(s.tEntryNs) - frm * nsPerFrame;
        offsets.push_back(off);
        pts.push_back({double(s.tEntryNs - minTimeNs) * 1e-9, off});
    }
    if (offsets.size() < 4) return f;
    f.count = int(offsets.size());
    f.meanPeriodMs = periodN > 0 ? (sumPeriod / periodN) : 0.0;
    std::vector<double> sorted = offsets;
    std::sort(sorted.begin(), sorted.end());
    size_t idx = std::min(sorted.size() - 1, size_t(std::floor(0.02 * double(sorted.size()))));
    f.anchorNs = sorted[idx];
    if (pts.size() >= 16) {
        size_t mid = pts.size() / 2;
        double minA = 1e30, tA = 0.0, minB = 1e30, tB = 0.0;
        for (size_t i = 0; i < mid; ++i) if (pts[i].second < minA) { minA = pts[i].second; tA = pts[i].first; }
        for (size_t i = mid; i < pts.size(); ++i) if (pts[i].second < minB) { minB = pts[i].second; tB = pts[i].first; }
        if (tB - tA > 0.25) f.driftPpm = -((minB - minA) / (tB - tA)) / 1000.0;
    }
    f.valid = true;
    return f;
}

inline AnchorFit fitHwTimestampAnchor(const std::vector<HwStamp>& stamps, double fs,
                                      int64_t minTimeNs, int64_t maxTimeNs) {
    AnchorFit f;
    if (fs <= 0.0 || stamps.size() < 3) return f;
    const double nsPerFrame = 1e9 / fs;
    std::vector<double> res;
    for (const auto& s : stamps) {
        if (s.timeNs < minTimeNs || s.timeNs > maxTimeNs) continue;
        res.push_back(double(s.timeNs) - double(s.framePos) * nsPerFrame);
    }
    if (res.size() < 3) return f;
    std::vector<double> sorted = res;
    std::sort(sorted.begin(), sorted.end());
    const double med = sorted[sorted.size() / 2];
    double s2 = 0.0;
    for (double v : res) { double d = (v - med) * 1e-6; s2 += d * d; }
    f.anchorNs = med;
    f.residStdMs = std::sqrt(s2 / double(res.size()));
    f.count = int(res.size());
    f.valid = (f.residStdMs < 2.0);
    return f;
}

// ---------- Capture Ring tagged with absolute RX frame index ----------
class TaggedCaptureRing {
public:
    explicit TaggedCaptureRing(size_t cap = 262144) : buf_(cap), cap_(cap) {}

    void reset() {
        headFrame_.store(0, std::memory_order_relaxed);
        writeEnd_.store(0, std::memory_order_relaxed);
    }

    void writeMono(const float* src, int n, int64_t firstAbsFrame) {
        // Reserve before overwriting. A reader that sees any overwritten sample
        // must also see this reservation and reject the entire range.
        writeEnd_.store(firstAbsFrame + n, std::memory_order_relaxed);
        for (int i = 0; i < n; ++i) {
            buf_[size_t((firstAbsFrame + i) % int64_t(cap_))].store(src[i], std::memory_order_release);
        }
        headFrame_.store(firstAbsFrame + n, std::memory_order_release);
    }

    int64_t latestFrame() const { return headFrame_.load(std::memory_order_acquire); }

    bool copyRange(int64_t startFrame, int count, std::vector<float>& out) const {
        const int64_t latest = headFrame_.load(std::memory_order_acquire);
        if (startFrame < 0 || startFrame + count > latest || latest - startFrame > int64_t(cap_) - 1024) {
            return false;
        }
        out.resize(size_t(count));
        for (int i = 0; i < count; ++i) {
            out[size_t(i)] = buf_[size_t((startFrame + i) % int64_t(cap_))].load(std::memory_order_acquire);
        }
        return writeEnd_.load(std::memory_order_acquire) - startFrame <= int64_t(cap_);
    }

private:
    std::vector<std::atomic<float>> buf_;
    size_t cap_;
    std::atomic<int64_t> writeEnd_{0};
    alignas(64) std::atomic<int64_t> headFrame_{0};
};

// ---------- Backend / Config / Telemetry Enums ----------
enum BackendType : int {
    BACKEND_AAUDIO = 0,
    BACKEND_OPENSL = 1,
    BACKEND_USB_UAC_TO_AAUDIO = 2,
    BACKEND_USB_UAC_DUPLEX = 3,
    BACKEND_JAVA_FAST = 4
};

enum TopologyMode : int {
    TOPO_DUAL_CALLBACK = 0,
    TOPO_FULL_DUPLEX = 1
};

enum SignalType : int {
    SIG_LOG_SWEEP = 0,
    SIG_GATED_NOISE = 1,
    SIG_CLICK_TRAIN = 2
};

struct EngineConfig {
    int backend = BACKEND_AAUDIO;
    int topology = TOPO_DUAL_CALLBACK;
    int perfMode = 12;          // AAUDIO_PERFORMANCE_MODE_LOW_LATENCY=12, NONE=10
    int sharingMode = 0;        // 0=EXCLUSIVE, 1=SHARED
    int mmapPolicy = 2;         // 1=NEVER, 2=AUTO, 3=ALWAYS
    int inputPreset = 10;       // 10=VOICE_PERFORMANCE, 9=UNPROCESSED, 6=VOICE_RECOGNITION, 1=GENERIC, 5=CAMCORDER, 7=VOICE_COMM
    int outputUsage = 14;       // 14=GAME, 1=MEDIA, 4=ALARM, 5=NOTIFICATION, 12=NAV, 13=SONIFICATION
    int sampleRate = 0;         // 0=UNSPECIFIED (native), 48000, 44100
    int nativeRate = 48000;     // PROPERTY_OUTPUT_SAMPLE_RATE (for OpenSL)
    int nativeBurst = 192;      // PROPERTY_OUTPUT_FRAMES_PER_BUFFER (for OpenSL)
    int openSlStreamType = 3;   // SL_ANDROID_STREAM_MEDIA=3 (0=VOICE,1=SYS,2=RING,3=MEDIA,4=ALARM,5=NOTIF)
    int format = 2;             // 2=PCM_FLOAT, 1=PCM_I16
    int inChannels = 1;
    int outChannels = 2;
    int inputChannelMode = 0;   // 0=AUTO, 1=L, 2=R, 3=SUM
    int bufferBursts = 2;       // 1, 2, 4 (E2: implicit 1x is auto-clamped to 2x on <=8 ms FastMixer bursts)
    int bufferFrames = 0;       // E2: >0 = explicit AAudio buffer size in frames (honoured exactly, no clamp)
    bool exactBufferBursts = false; // E2: true = honour bufferBursts exactly (explicit 1x burst testing)
    int inDeviceId = 0;
    int outDeviceId = 0;
    float ringMarginMs = 1.0f;  // Min-fill servo safety margin in ms
    bool autoTuneXruns = false;

    // Direct USB UAC parameters
    int usbFd = -1;
    int usbInEp = 0;
    int usbInMaxPkt = 0;
    int usbInChannels = 1;
    int usbInSubframeBytes = 2;
    int usbInSampleRate = 48000;
    int usbInBInterval = 1;
    bool usbIsUac2 = false;
    bool usbReapInCallback = true;

    int usbOutEp = 0;
    int usbOutMaxPkt = 0;
    int usbOutChannels = 2;
    int usbOutSubframeBytes = 2;
    int usbOutSampleRate = 48000;
    int usbOutBInterval = 1;

    // Secondary Direct USB UAC capture input (optional Dual USB Mic)
    int usb2Fd = -1;
    int usb2InEp = 0;
    int usb2InMaxPkt = 0;
    int usb2InChannels = 1;
    int usb2InSubframeBytes = 2;
    int usb2InSampleRate = 48000;
    int usb2InBInterval = 1;
    bool usb2IsUac2 = false;
};

struct EngineTelemetry {
    bool open = false;
    bool running = false;
    std::string backendName;
    std::string errorMsg;
    double openMs = 0.0;

    int actualRateIn = 0;
    int actualRateOut = 0;
    int actualBurstIn = 0;
    int actualBurstOut = 0;
    int actualBufIn = 0;
    int actualBufOut = 0;
    int actualCapIn = 0;
    int actualCapOut = 0;
    int actualPerfIn = 0;
    int actualPerfOut = 0;
    int actualSharingIn = 0;
    int actualSharingOut = 0;
    int actualFormatIn = 0;
    int actualFormatOut = 0;
    int actualChIn = 0;
    int actualChOut = 0;
    int actualDeviceIn = 0;
    int actualDeviceOut = 0;
    int actualPreset = 0;
    int actualUsage = 0;
    bool mmapIn = false;
    bool mmapOut = false;
    bool mmapApiAvailable = false;
    bool adpfActive = false;

    int usbSpeed = 0;            // 2=FS, 3=HS, 5=SS
    int usbServicePeriodUs = 0;  // 125, 250, 500, 1000...
    int usbPktsPerUrb = 0;
    int usbNumUrbs = 0;
    bool usbReapInCbActual = false;

    int32_t xrunsIn = 0;
    int32_t xrunsOut = 0;
    int64_t usbPacketsOk = 0;
    int64_t usbPacketsErr = 0;
    int64_t usbOutPacketsOk = 0;
    int64_t usbOutPacketsErr = 0;
    int64_t usbInUrbErr = 0;       // IN URBs completed with a non-zero URB status
    int64_t usbOutUrbErr = 0;      // OUT URBs completed with a non-zero URB status
    int64_t usbSubmitErrIn = 0;    // IN URB resubmit failures (capture gap)
    int64_t usbSubmitErrOut = 0;   // OUT URB resubmit failures (playback gap)
    int64_t usbPollReapErrors = 0;
    int64_t liveUnderruns = 0;     // vocal FIFO (liveRing) resampler underruns
    double musicFillMs = 0.0;      // E3 AudioPlaybackCapture stereo music FIFO fill
    int64_t musicUnderruns = 0;
    int64_t musicTrims = 0;
    int64_t musicDroppedFrames = 0;
    int64_t musicPushedFrames = 0;
    double repInMs = -1.0;
    double repOutMs = -1.0;
    double ringFillMs = 0.0;
    double ringMarginMs = 1.0;
    double driftPpm = 0.0;
    double cbMeanPeriodMs = 0.0;
    double cbMaxPeriodMs = 0.0;
    double cbMaxWorkMs = 0.0;
    std::string tsSourceIn = "none";
    std::string tsSourceOut = "none";

    // Secondary USB mic telemetry
    bool mic2Active = false;
    int actualRateIn2 = 0;
    int64_t usb2PacketsOk = 0;
    int64_t usb2PacketsErr = 0;
    double ring2FillMs = 0.0;
    double drift2Ppm = 0.0;
};

#ifdef __ANDROID__
struct AAudioTestingApi {
    typedef int32_t aaudio_policy_t;
    int32_t (*setMMapPolicy)(aaudio_policy_t) = nullptr;
    aaudio_policy_t (*getMMapPolicy)() = nullptr;
    bool (*isMMapUsed)(AAudioStream*) = nullptr;
    std::atomic<bool> mmapServiceDead{false};

    static AAudioTestingApi& get() {
        static AAudioTestingApi inst;
        static std::once_flag once;
        std::call_once(once, [] {
            void* h = dlopen("libaaudio.so", RTLD_NOW);
            if (h) {
                inst.setMMapPolicy = reinterpret_cast<int32_t(*)(aaudio_policy_t)>(dlsym(h, "AAudio_setMMapPolicy"));
                inst.getMMapPolicy = reinterpret_cast<aaudio_policy_t(*)()>(dlsym(h, "AAudio_getMMapPolicy"));
                inst.isMMapUsed = reinterpret_cast<bool(*)(AAudioStream*)>(dlsym(h, "AAudioStream_isMMapUsed"));
            }
        });
        return inst;
    }
};

struct AdpfHelper {
    std::atomic<APerformanceHintSession*> session{nullptr};
    std::atomic<bool> created{false};

    void close() {
        // Both backends join the creator and close their streams before retiring this.
        if (auto* active = session.exchange(nullptr, std::memory_order_acq_rel))
            APerformanceHint_closeSession(active);
        created.store(false, std::memory_order_relaxed);
    }

    bool initForThread(int32_t tid, int64_t targetNs) {
        if (created.exchange(true)) return session != nullptr;
        static std::once_flag once;
        static APerformanceHintManager* mgr = nullptr;
        std::call_once(once, [] { mgr = APerformanceHint_getManager(); });
        if (!mgr || targetNs <= 0) return false;
        int32_t tids[1] = {tid};
        auto* active = APerformanceHint_createSession(mgr, tids, 1, targetNs);
        session.store(active, std::memory_order_release);
        return active != nullptr;
    }

    void reportWork(int64_t actualNs) {
        auto* active = session.load(std::memory_order_acquire);
        if (active && actualNs > 0) {
            APerformanceHint_reportActualWorkDuration(active, actualNs);
        }
    }
};
#endif

} // namespace kl
