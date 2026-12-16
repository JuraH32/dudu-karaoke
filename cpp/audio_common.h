#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <dlfcn.h>
#include <sstream>
#include <string>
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
        return size_t(w_.load(std::memory_order_acquire) - r_.load(std::memory_order_relaxed));
    }

    size_t availableToWrite() const {
        return buf_.size() - size_t(w_.load(std::memory_order_relaxed) - r_.load(std::memory_order_acquire));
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

// ---------- 4-point Hermite + PI Drift-Compensating Resampler ----------
struct DriftResampler {
    float h[4] = {0.f, 0.f, 0.f, 0.f};
    double phase = 0.0;
    double fillEma = 0.0;
    double integral = 0.0;
    double targetFill = 192.0;
    double baseRatio = 1.0;       // fs_in / fs_out
    double lastRatio = 1.0;
    bool primed = false;
    int64_t underruns = 0;
    int64_t trims = 0;

    void reset(double fsIn, double fsOut, double targetFillFrames) {
        h[0] = h[1] = h[2] = h[3] = 0.f;
        phase = 0.0;
        baseRatio = (fsOut > 0.0) ? (fsIn / fsOut) : 1.0;
        lastRatio = baseRatio;
        targetFill = std::max(32.0, targetFillFrames);
        fillEma = targetFill;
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

    // Pulls n output frames from mono SPSC ring with drift control.
    // Returns false on underrun (fills remaining with 0).
    bool process(SpscRing<float>& ring, float* out, int n, double fsOut) {
        const size_t avail = ring.availableToRead();
        if (!primed) {
            if (double(avail) < targetFill + double(n) * baseRatio) {
                std::memset(out, 0, sizeof(float) * size_t(n));
                return true;
            }
            // Trim excess backlog if producer started early
            const size_t maxPrime = size_t(targetFill + double(n) * baseRatio + 64.0);
            if (avail > maxPrime) {
                ring.skip(avail - size_t(targetFill + double(n) * baseRatio));
            }
            for (int i = 0; i < 4; ++i) {
                float s = 0.f;
                ring.read(&s, 1);
                h[i] = s;
            }
            phase = 0.0;
            fillEma = double(ring.availableToRead());
            primed = true;
        }

        // Guard against runaway backlog (e.g. callback pause)
        const size_t hardCap = size_t(targetFill * 4.0 + double(n) * 4.0 + 1024.0);
        if (avail > hardCap) {
            ring.skip(avail - size_t(targetFill + double(n) * baseRatio));
            trims++;
        }

        const double rho = lastRatio;
        bool ok = true;
        for (int i = 0; i < n; ++i) {
            while (phase >= 1.0) {
                float s = 0.f;
                if (ring.read(&s, 1) != 1) {
                    for (int j = i; j < n; ++j) out[j] = 0.f;
                    underruns++;
                    primed = false;
                    ok = false;
                    return ok;
                }
                h[0] = h[1];
                h[1] = h[2];
                h[2] = h[3];
                h[3] = s;
                phase -= 1.0;
            }
            out[i] = hermite4(h[0], h[1], h[2], h[3], float(phase));
            phase += rho;
        }

        // Measure fill AFTER consumption (fixed phase)
        const double postFill = double(ring.availableToRead());
        fillEma += 0.03 * (postFill - fillEma);
        const double err = fillEma - targetFill;
        const double dt = (fsOut > 0.0) ? (double(n) / fsOut) : 0.005;
        // PI tuned for ~1 s time constant, critically damped
        const double kp = 2.1e-5;
        const double ki = 5.2e-6;
        integral = std::clamp(integral + err * dt, -200.0, 200.0);
        const double corr = std::clamp(kp * err + ki * integral, -2e-3, 2e-3);
        lastRatio = baseRatio * (1.0 + corr);
        return ok;
    }
};

// ---------- Callback & Hardware Timestamp Anchors ----------
struct CbStamp {
    int64_t frame;     // first frame index (TX) or first frame index (RX)
    int32_t count;     // nFrames in callback
    int64_t tEntryNs;  // CLOCK_MONOTONIC at callback entry
};

struct HwStamp {
    int64_t framePos;
    int64_t timeNs;
};

template <typename T, size_t CAP>
class LockFreeLog {
public:
    void reset() { writeIdx_.store(0, std::memory_order_relaxed); }
    void push(const T& item) {
        const uint64_t idx = writeIdx_.load(std::memory_order_relaxed);
        buf_[idx & (CAP - 1)] = item;
        writeIdx_.store(idx + 1, std::memory_order_release);
    }
    std::vector<T> snapshot(size_t maxCount = CAP) const {
        const uint64_t wi = writeIdx_.load(std::memory_order_acquire);
        const uint64_t n = std::min<uint64_t>({wi, CAP, maxCount});
        std::vector<T> out;
        out.reserve(size_t(n));
        const uint64_t start = wi - n;
        for (uint64_t i = start; i < wi; ++i) {
            out.push_back(buf_[i & (CAP - 1)]);
        }
        return out;
    }
private:
    T buf_[CAP]{};
    alignas(64) std::atomic<uint64_t> writeIdx_{0};
};

struct AnchorFit {
    bool valid = false;
    double anchorNs = 0.0;        // t(frame) = anchorNs + frame * 1e9 / fs
    double residStdMs = 0.0;
    double driftPpm = 0.0;
    double meanPeriodMs = 0.0;
    double maxPeriodMs = 0.0;
    int count = 0;
};

// Lower-envelope anchor for TX (demand time of frame N_k) or RX (ready time of frame N_k + B_k)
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
    // Lower envelope (min filter): callbacks can be late, never early
    // Use 5th percentile to resist any rare single anomalous stamp while staying unbiased
    std::vector<double> sorted = offsets;
    std::sort(sorted.begin(), sorted.end());
    size_t idx = std::min(sorted.size() - 1, size_t(std::floor(0.02 * double(sorted.size()))));
    f.anchorNs = sorted[idx];
    // Estimate drift ppm comparing first-half min vs second-half min
    if (pts.size() >= 16) {
        size_t mid = pts.size() / 2;
        double minA = 1e30, tA = 0.0, minB = 1e30, tB = 0.0;
        for (size_t i = 0; i < mid; ++i) {
            if (pts[i].second < minA) { minA = pts[i].second; tA = pts[i].first; }
        }
        for (size_t i = mid; i < pts.size(); ++i) {
            if (pts[i].second < minB) { minB = pts[i].second; tB = pts[i].first; }
        }
        if (tB - tA > 0.25) {
            // ns drift per sec -> ppm = (ns/s) / 1e3
            f.driftPpm = -((minB - minA) / (tB - tA)) / 1000.0;
        }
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
    explicit TaggedCaptureRing(size_t cap = 262144) : buf_(cap, 0.f), cap_(cap) {}

    void reset() {
        headFrame_.store(0, std::memory_order_relaxed);
    }

    void writeMono(const float* src, int n, int64_t firstAbsFrame) {
        for (int i = 0; i < n; ++i) {
            buf_[size_t((firstAbsFrame + i) % int64_t(cap_))] = src[i];
        }
        headFrame_.store(firstAbsFrame + n, std::memory_order_release);
    }

    void writeInterleaved(const float* src, int n, int ch, int useCh, int64_t firstAbsFrame) {
        const int c = std::clamp(useCh, 0, std::max(0, ch - 1));
        for (int i = 0; i < n; ++i) {
            buf_[size_t((firstAbsFrame + i) % int64_t(cap_))] = src[i * ch + c];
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
            out[size_t(i)] = buf_[size_t((startFrame + i) % int64_t(cap_))];
        }
        return true;
    }

private:
    std::vector<float> buf_;
    size_t cap_;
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
    int outputUsage = 14;       // 14=GAME, 1=MEDIA, 12=NAV, 13=SONIFICATION
    int sampleRate = 0;         // 0=UNSPECIFIED (native), 48000, 44100
    int format = 2;             // 2=PCM_FLOAT, 1=PCM_I16
    int inChannels = 1;
    int outChannels = 2;
    int bufferBursts = 2;       // 1, 2, 4
    int inDeviceId = 0;         // AudioDeviceInfo.getId(), 0=default
    int outDeviceId = 0;        // AudioDeviceInfo.getId(), 0=default
    bool autoTuneXruns = false;

    // Direct USB UAC parameters (used when backend == USB_UAC_*)
    int usbFd = -1;
    int usbInEp = 0;
    int usbInMaxPkt = 0;
    int usbInChannels = 1;
    int usbInSubframeBytes = 2; // 2=S16_LE, 3=S24_3LE, 4=S32_LE
    int usbInSampleRate = 48000;
    int usbInPktsPerUrb = 1;
    int usbInNumUrbs = 12;
    bool usbReapInCallback = true;

    // Optional Direct USB OUT (for BACKEND_USB_UAC_DUPLEX)
    int usbOutEp = 0;
    int usbOutMaxPkt = 0;
    int usbOutChannels = 2;
    int usbOutSubframeBytes = 2;
    int usbOutSampleRate = 48000;
    int usbOutPktsPerUrb = 1;
    int usbOutNumUrbs = 3;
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

    int32_t xrunsIn = 0;
    int32_t xrunsOut = 0;
    int64_t usbPacketsOk = 0;
    int64_t usbPacketsErr = 0;
    double repInMs = -1.0;
    double repOutMs = -1.0;
    double ringFillMs = 0.0;
    double driftPpm = 0.0;
    double cbMeanPeriodMs = 0.0;
    double cbMaxPeriodMs = 0.0;
    double cbMaxWorkMs = 0.0;
    std::string tsSourceIn = "none";
    std::string tsSourceOut = "none";
};

// ---------- AAudio hidden testing API (dlsym on libaaudio.so) ----------
#ifdef __ANDROID__
struct AAudioTestingApi {
    typedef int32_t aaudio_policy_t;
    int32_t (*setMMapPolicy)(aaudio_policy_t) = nullptr;
    aaudio_policy_t (*getMMapPolicy)() = nullptr;
    bool (*isMMapUsed)(AAudioStream*) = nullptr;
    bool loaded = false;

    static AAudioTestingApi& get() {
        static AAudioTestingApi inst;
        if (!inst.loaded) {
            inst.loaded = true;
            void* h = dlopen("libaaudio.so", RTLD_NOW);
            if (h) {
                inst.setMMapPolicy = reinterpret_cast<int32_t(*)(aaudio_policy_t)>(dlsym(h, "AAudio_setMMapPolicy"));
                inst.getMMapPolicy = reinterpret_cast<aaudio_policy_t(*)()>(dlsym(h, "AAudio_getMMapPolicy"));
                inst.isMMapUsed = reinterpret_cast<bool(*)(AAudioStream*)>(dlsym(h, "AAudioStream_isMMapUsed"));
                KLOGI("AAudioTestingApi: setMMap=%p getMMap=%p isMMapUsed=%p",
                      (void*)inst.setMMapPolicy, (void*)inst.getMMapPolicy, (void*)inst.isMMapUsed);
            }
        }
        return inst;
    }
};

// ---------- ADPF Performance Hint Helper (API 33) ----------
struct AdpfHelper {
    APerformanceHintManager* mgr = nullptr;
    APerformanceHintSession* session = nullptr;
    std::atomic<bool> created{false};

    void close() {
        if (session) {
            APerformanceHint_closeSession(session);
            session = nullptr;
        }
        created.store(false, std::memory_order_relaxed);
    }

    bool initForThread(int32_t tid, int64_t targetNs) {
        if (created.exchange(true)) return session != nullptr;
        mgr = APerformanceHint_getManager();
        if (!mgr || targetNs <= 0) return false;
        int32_t tids[1] = {tid};
        session = APerformanceHint_createSession(mgr, tids, 1, targetNs);
        KLOGI("ADPF session=%p targetNs=%lld", (void*)session, (long long)targetNs);
        return session != nullptr;
    }

    void reportWork(int64_t actualNs) {
        if (session && actualNs > 0) {
            APerformanceHint_reportActualWorkDuration(session, actualNs);
        }
    }
};
#endif

} // namespace kl
