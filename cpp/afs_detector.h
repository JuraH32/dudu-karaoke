#pragma once
// Automatic Feedback Suppressor (AFS) - off-thread howl detector.
//
// Audio thread:    pushes post-HPF / pre-notch samples into TapRing (lock-free, wait-free, 1 store/sample)
//                  and reads NotchCmd (atomics + seq) once per callback into NotchBank (vocal_dsp.h).
// Analysis thread: normal priority, wakes every ~15 ms, runs a 2048-pt Hann FFT (hop 512 @ 48 kHz),
//                  applies PAPR / PNPR / PHPR (+harmonic-comb veto) / IPMP / IMSD (van Waterschoot &
//                  Moonen, JAES 2010) + a vibrato veto, and assigns up to 8 dynamic notches (slots 3..10).
// Adds 0 samples of latency: the audio path only ever runs 11 peaking biquads.
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <system_error>
#include <thread>
#include <vector>

namespace vox {

// Written by the analysis thread (dynamic slots) or UI thread (static slots / reset),
// read by the audio thread when `seq` changes.
struct NotchCmd {
    static constexpr int kN = 11;      // total slots (3 static + 8 dynamic)
    static constexpr int kStatic = 3;  // slots 0..2: static / "Learn Cabin" (never auto-released)
    std::atomic<float> hz[kN];         // 0 = slot free
    std::atomic<float> tgtDb[kN];      // target notch depth (<= 0 dB)
    std::atomic<float> q[kN];
    std::atomic<uint32_t> seq{0};      // bumped after every change set
    std::atomic<uint32_t> flushSeq{0}; // bumped by resetNotches(): audio side releases fast

    NotchCmd() {
        for (int i = 0; i < kN; ++i) {
            hz[i].store(0.f, std::memory_order_relaxed);
            tgtDb[i].store(0.f, std::memory_order_relaxed);
            q[i].store(30.f, std::memory_order_relaxed);
        }
    }
    void setSlot(int i, float f, float db, float qq) {
        q[i].store(qq, std::memory_order_relaxed);
        tgtDb[i].store(db, std::memory_order_relaxed);
        hz[i].store(f, std::memory_order_relaxed);
    }
    void clearSlot(int i) {
        tgtDb[i].store(0.f, std::memory_order_relaxed);
        hz[i].store(0.f, std::memory_order_relaxed);
    }
    void publish() { seq.fetch_add(1, std::memory_order_release); }
};

// Single-producer tap ring. The producer never blocks and never checks the reader: it simply
// overwrites. The reader validates after copying that nothing it read was overwritten.
struct TapRing {
    static constexpr uint32_t kSize = 1u << 14; // 16384 floats (341 ms @ 48 kHz)
    static constexpr uint32_t kMask = kSize - 1;
    std::atomic<float> buf[kSize]{};
    std::atomic<uint32_t> w{0};

    inline void push(float x) {
        const uint32_t i = w.load(std::memory_order_relaxed);
        buf[i & kMask].store(x, std::memory_order_relaxed);
        w.store(i + 1, std::memory_order_release);
    }
};

class AfsDetector {
public:
    // ---- Detection thresholds (dB) ----
    static constexpr float kPaprDb = 14.f;      // peak vs mean power 150 Hz..8 kHz
    static constexpr float kPnprDb = 11.f;      // peak vs neighbours k+-4..10
    // Peak vs 2f / 3f / f/2 / f/3. Real howls measure 38..52 dB; sustained "oo"/head-voice notes
    // with a weak (-18 dB) 2nd harmonic passed the old 16 dB test and got notched. 24 dB rejects them.
    static constexpr float kPhprDb = 24.f;
    static constexpr float kCombRefDb = 16.f;   // harmonic-comb veto: reference peaks within 16 dB
    static constexpr float kMinLevelDb = -60.f; // ignore very quiet peaks (dBFS, sine-calibrated)
    static constexpr int kPersistNeed = 5;      // IPMP: >= 5 of the last 7 frames
    static constexpr uint32_t kPersistMask = 0x7F;
    static constexpr float kMinSlopeDb = -0.5f; // IMSD: mean slope >= -0.5 dB/frame (non-decaying)
    // Vibrato veto: a howl is flat or drifts monotonically (shifter); a voice oscillates at 5-6 Hz.
    static constexpr int kVibHist = 22;         // ~224 ms: two reversals even at 5 Hz
    static constexpr int kVibReversals = 2;     // >= 2 direction reversals ...
    static constexpr float kVibMinRangeHz = 3.f;     // ... AND range > max(3 Hz, 0.5 % of f)
    static constexpr float kVibMinRangeRel = 0.005f;
    // ---- Controller ----
    static constexpr float kDepthFirstDb = -9.f;
    static constexpr float kDepthStepDb = -3.f;
    static constexpr float kDepthMaxDb = -20.f;
    static constexpr float kMinQ = 14.f;          // a maxed notch that still rings widens down to Q 14
    static constexpr float kWidenFactor = 0.65f;
    static constexpr double kDeepenAfterS = 0.25;  // still ringing 250 ms after last action -> deeper
    static constexpr double kReleaseHoldS = 30.0;  // quiet for 30 s -> start releasing
    static constexpr double kReleaseStepS = 5.0;   // then +1 dB every 5 s
    static constexpr int kMaxTracks = 8;
    static constexpr int kMaxCand = 6;
    static constexpr int kMaxPeaks = 48;

    TapRing tap;
    NotchCmd cmd;

    std::atomic<int64_t> framesAnalyzed{0};
    std::atomic<int32_t> detections{0};
    std::atomic<float> lastDetectHz{0.f};
    std::atomic<int32_t> vibratoVetoes{0};  // candidate frames rejected as sung vibrato
    std::atomic<int32_t> recenters{0};      // maxed slots re-centred + widened on a persistent howl

    AfsDetector() = default;
    AfsDetector(const AfsDetector&) = delete;
    AfsDetector& operator=(const AfsDetector&) = delete;
    ~AfsDetector() { stop(); }

    // Allocates FFT tables and clears all dynamic notches. Must NOT be called while the thread runs
    // (start() handles that). Tests call configure() + pump() directly for deterministic results.
    void configure(double fs) {
        fs_ = (fs > 0.0) ? fs : 48000.0;
        N_ = (fs_ > 64000.0) ? 4096 : 2048; // keep ~43 ms window / ~11 ms hop at 88.2/96 kHz
        hop_ = N_ / 4;
        bin_ = fs_ / double(N_);
        win_.assign(size_t(N_), 0.f);
        double sumW = 0.0;
        for (int i = 0; i < N_; ++i) {
            win_[size_t(i)] = float(0.5 - 0.5 * std::cos(2.0 * kAfsPi * i / N_));
            sumW += win_[size_t(i)];
        }
        powNorm_ = float((2.0 / sumW) * (2.0 / sumW)); // full-scale sine -> 0 dBFS
        cosT_.assign(size_t(N_ / 2), 0.f);
        sinT_.assign(size_t(N_ / 2), 0.f);
        for (int k = 0; k < N_ / 2; ++k) {
            cosT_[size_t(k)] = float(std::cos(2.0 * kAfsPi * k / N_));
            sinT_[size_t(k)] = float(std::sin(2.0 * kAfsPi * k / N_));
        }
        rev_.assign(size_t(N_), 0);
        int bits = 0;
        while ((1 << bits) < N_) ++bits;
        for (int i = 0; i < N_; ++i) {
            int r = 0;
            for (int b = 0; b < bits; ++b) if (i & (1 << b)) r |= 1 << (bits - 1 - b);
            rev_[size_t(i)] = r;
        }
        hist_.assign(size_t(N_), 0.f);
        hopBuf_.assign(size_t(hop_), 0.f);
        re_.assign(size_t(N_), 0.f);
        im_.assign(size_t(N_), 0.f);
        P_.assign(size_t(N_ / 2 + 1), -140.f);
        filled_ = 0;
        clock_ = 0;
        readPos_ = tap.w.load(std::memory_order_acquire);
        for (auto& t : trk_) t = Track{};
        for (auto& s : slot_) s = Slot{};
        for (int i = NotchCmd::kStatic; i < NotchCmd::kN; ++i) cmd.clearSlot(i);
        cmd.publish();
        seenGen_ = resetGen_.load(std::memory_order_acquire);
        configured_ = true;
    }

    bool start(double fs) {
        stop();
        configure(fs);
        {
            std::lock_guard<std::mutex> lk(m_);
            stopReq_ = false;
        }
        try {
            th_ = std::thread([this] { run(); });
        } catch (const std::system_error&) {
            return false;
        }
        running_.store(true, std::memory_order_release);
        return true;
    }

    // Idempotent; wakes the thread immediately (no 15 ms wait) and joins it.
    void stop() {
        {
            std::lock_guard<std::mutex> lk(m_);
            stopReq_ = true;
        }
        cv_.notify_all();
        if (th_.joinable()) th_.join();
        running_.store(false, std::memory_order_release);
    }

    bool isRunning() const { return running_.load(std::memory_order_acquire); }
    double sampleRate() const { return fs_; }

    // Clears every notch (static + dynamic). Safe from any thread. Bumps the reset generation FIRST
    // so the worker drops every unread pre-reset tap sample and FFT history, clears its tracks /
    // slots / dynamic commands, and never publishes a notch computed from pre-reset audio.
    void resetNotches() {
        resetGen_.fetch_add(1, std::memory_order_acq_rel);
        for (int i = 0; i < NotchCmd::kN; ++i) cmd.clearSlot(i);
        cmd.flushSeq.fetch_add(1, std::memory_order_relaxed);
        cmd.publish();
    }

    // Static ("Learn Cabin") notch, slots 0..2. hz <= 0 clears the slot. Safe from any thread.
    void setStaticNotch(int slot, float hz, float db, float q) {
        if (slot < 0 || slot >= NotchCmd::kStatic) return;
        if (hz <= 0.f) cmd.clearSlot(slot);
        else cmd.setSlot(slot, hz, std::clamp(db, -24.f, 0.f), std::clamp(q, 2.f, 60.f));
        cmd.publish();
    }

    int activeNotchCount() const {
        int n = 0;
        for (int i = 0; i < NotchCmd::kN; ++i)
            if (cmd.hz[i].load(std::memory_order_relaxed) > 0.f &&
                cmd.tgtDb[i].load(std::memory_order_relaxed) < -0.5f) ++n;
        return n;
    }

    // e.g. "214Hz(-9dB), 3180Hz(-12dB)" or "None". Safe from any thread (reads atomics only).
    std::string getActiveNotchesSummary() const {
        std::string s;
        char tmp[48];
        for (int i = 0; i < NotchCmd::kN; ++i) {
            const float hz = cmd.hz[i].load(std::memory_order_relaxed);
            const float db = cmd.tgtDb[i].load(std::memory_order_relaxed);
            if (hz <= 0.f || db >= -0.5f) continue;
            std::snprintf(tmp, sizeof(tmp), "%s%.0fHz(%.0fdB)%s", s.empty() ? "" : ", ", hz, db,
                          i < NotchCmd::kStatic ? "*" : "");
            s += tmp;
        }
        return s.empty() ? std::string("None") : s;
    }

    // Analyse every complete hop waiting in the tap. Called by the worker thread, or directly by
    // tests when the thread is not running. Returns the number of hops consumed.
    int pump() {
        if (!configured_) return 0;
        {
            const uint32_t gen = resetGen_.load(std::memory_order_acquire);
            if (gen != seenGen_) {
                seenGen_ = gen;
                flushAfterReset();
            }
        }
        int hops = 0;
        const uint32_t kSafe = TapRing::kSize - uint32_t(hop_);
        uint32_t w = tap.w.load(std::memory_order_acquire);
        if (w - readPos_ > kSafe) { // fell too far behind (thread starved): resync
            readPos_ = w - uint32_t(hop_);
            filled_ = 0;
        }
        while (w - readPos_ >= uint32_t(hop_)) {
            for (int i = 0; i < hop_; ++i)
                hopBuf_[size_t(i)] = tap.buf[(readPos_ + uint32_t(i)) & TapRing::kMask].load(std::memory_order_relaxed);
            const uint32_t w2 = tap.w.load(std::memory_order_acquire);
            if (w2 - readPos_ > TapRing::kSize) { // overwritten while copying: resync
                readPos_ = w2 - uint32_t(hop_);
                filled_ = 0;
                w = w2;
                continue;
            }
            readPos_ += uint32_t(hop_);
            std::memmove(hist_.data(), hist_.data() + hop_, sizeof(float) * size_t(N_ - hop_));
            std::memcpy(hist_.data() + (N_ - hop_), hopBuf_.data(), sizeof(float) * size_t(hop_));
            filled_ = std::min(N_, filled_ + hop_);
            ++clock_;
            if (filled_ >= N_) analyzeFrame();
            releaseTick();
            ++hops;
            if (hops > 64) break; // bounded work per wake
            if (resetStale()) break; // reset arrived mid-pump: flush on the next call
            w = tap.w.load(std::memory_order_acquire);
        }
        return hops;
    }

private:
    static constexpr double kAfsPi = 3.14159265358979323846;

    struct Track {
        float hz = 0.f, lastDb = -200.f, slope = 0.f;
        uint32_t hist = 0;
        bool used = false;
        float fHist[kVibHist] = {}; // last interpolated peak frequencies (ring)
        int fHead = 0, fCount = 0;
        void pushHz(float f) {
            fHist[fHead] = f;
            fHead = (fHead + 1) % kVibHist;
            if (fCount < kVibHist) ++fCount;
        }
    };
    struct Slot {
        float hz = 0.f, depth = 0.f, q = 30.f;
        int64_t lastTrig = 0, lastAction = 0, lastRelStep = 0;
        bool live = false;
    };
    struct Peak { float hz, db; int k; };

    double fs_ = 48000.0, bin_ = 23.4375;
    int N_ = 2048, hop_ = 512, filled_ = 0;
    int64_t clock_ = 0; // hops consumed (analysis-thread time base)
    uint32_t readPos_ = 0;
    float powNorm_ = 1.f;
    bool configured_ = false;
    std::vector<float> win_, cosT_, sinT_, hist_, hopBuf_, re_, im_, P_;
    std::vector<int> rev_;
    Track trk_[kMaxTracks];
    Slot slot_[NotchCmd::kN];

    std::thread th_;
    std::mutex m_;
    std::condition_variable cv_;
    bool stopReq_ = true;
    std::atomic<bool> running_{false};
    std::atomic<uint32_t> resetGen_{0}; // bumped by resetNotches() (any thread)
    uint32_t seenGen_ = 0;               // last generation the analysis side has flushed

    bool resetStale() const { return resetGen_.load(std::memory_order_acquire) != seenGen_; }

    // Analysis side of resetNotches(): discard everything derived from pre-reset audio.
    void flushAfterReset() {
        readPos_ = tap.w.load(std::memory_order_acquire); // drop unread pre-reset samples
        filled_ = 0;
        std::fill(hist_.begin(), hist_.end(), 0.f);
        for (auto& t : trk_) t = Track{};
        for (auto& s : slot_) s = Slot{};
        // Re-clear dynamic commands: an onHowl() that raced the UI-side clear must not survive.
        for (int i = NotchCmd::kStatic; i < NotchCmd::kN; ++i) cmd.clearSlot(i);
        cmd.publish();
    }

    // True when the track's recent frequencies oscillate like sung vibrato: range above
    // max(3 Hz, 0.5 %) AND >= 2 direction reversals. Howls are flat or drift monotonically.
    static bool vibratoLike(const Track& t, bool& moving) {
        float lo = 1e9f, hi = -1e9f;
        int reversals = 0, lastSign = 0;
        float prev = 0.f;
        for (int j = 0; j < t.fCount; ++j) {
            const float f = t.fHist[(t.fHead - t.fCount + j + kVibHist) % kVibHist];
            lo = std::min(lo, f);
            hi = std::max(hi, f);
            if (j > 0) {
                const float d = f - prev;
                const int sg = (d > 0.05f) ? 1 : ((d < -0.05f) ? -1 : 0); // ignore sub-0.05 Hz jitter
                if (sg != 0) {
                    if (lastSign != 0 && sg != lastSign) ++reversals;
                    lastSign = sg;
                }
            }
            prev = f;
        }
        // A flat ring still takes the five-hit fast path. For a moving peak wait
        // for enough history to distinguish monotone drift from modulation.
        moving = hi - lo > 0.5f;
        const float mid = 0.5f * (lo + hi);
        return (hi - lo) > std::max(kVibMinRangeHz, kVibMinRangeRel * mid) && reversals >= kVibReversals;
    }

    void run() {
        std::unique_lock<std::mutex> lk(m_);
        while (!stopReq_) {
            cv_.wait_for(lk, std::chrono::milliseconds(15), [this] { return stopReq_; });
            if (stopReq_) break;
            lk.unlock();
            pump();
            lk.lock();
        }
    }

    double hopSec() const { return double(hop_) / fs_; }
    int64_t framesFor(double sec) const { return int64_t(std::ceil(sec / hopSec())); }

    void fft() {
        const int N = N_;
        for (int i = 0; i < N; ++i) {
            const int j = rev_[size_t(i)];
            if (i < j) { std::swap(re_[size_t(i)], re_[size_t(j)]); std::swap(im_[size_t(i)], im_[size_t(j)]); }
        }
        for (int len = 2; len <= N; len <<= 1) {
            const int half = len >> 1, step = N / len;
            for (int i = 0; i < N; i += len) {
                for (int k = 0; k < half; ++k) {
                    const float wr = cosT_[size_t(k * step)], wi = -sinT_[size_t(k * step)];
                    const size_t a = size_t(i + k), b = size_t(i + k + half);
                    const float xr = re_[b] * wr - im_[b] * wi;
                    const float xi = re_[b] * wi + im_[b] * wr;
                    re_[b] = re_[a] - xr; im_[b] = im_[a] - xi;
                    re_[a] += xr; im_[a] += xi;
                }
            }
        }
    }

    float maxDbNear(double hz, int radius = 2) const {
        const int kc = int(std::lround(hz / bin_));
        float m = -200.f;
        for (int k = kc - radius; k <= kc + radius; ++k)
            if (k >= 1 && k < N_ / 2) m = std::max(m, P_[size_t(k)]);
        return m;
    }

    static float powMeanDb(const std::vector<float>& P, int k0, int k1) {
        double s = 0.0; int n = 0;
        for (int k = k0; k <= k1; ++k) { s += std::pow(10.0, P[size_t(k)] * 0.1); ++n; }
        return float(10.0 * std::log10(s / std::max(1, n) + 1e-20));
    }

    // True if `f` sits in a harmonic comb: another strong peak g gives spacing d=|f-g| (a plausible
    // F0) with f = n*d, and at least one more comb member at f +- j*d. Catches e.g. the 3rd harmonic
    // of a vowel whose f/2 does not exist (900 Hz in 300/600/900/1200).
    bool inHarmonicComb(const Peak& c, const Peak* pk, int nPk) const {
        for (int i = 0; i < nPk; ++i) {
            const Peak& g = pk[i];
            if (g.k == c.k || g.db < c.db - kCombRefDb) continue;
            const double d = std::fabs(double(c.hz) - g.hz);
            if (d < 70.0 || d > 1500.0) continue;
            const double tol = 0.03 * d + 3.0;
            const double n = std::round(c.hz / d);
            if (n < 1.0 || std::fabs(c.hz - n * d) > tol) continue;
            int members = 0;
            for (int j = -3; j <= 3; ++j) {
                if (j == 0) continue;
                const double fj = c.hz + j * d;
                if (fj < 60.0) continue;
                for (int m = 0; m < nPk; ++m) {
                    if (pk[m].k == c.k || pk[m].db < c.db - 20.f) continue;
                    if (std::fabs(pk[m].hz - fj) <= tol) { ++members; break; }
                }
            }
            if (members >= 2) return true;
        }
        return false;
    }

    void analyzeFrame() {
        framesAnalyzed.fetch_add(1, std::memory_order_relaxed);
        for (int i = 0; i < N_; ++i) { re_[size_t(i)] = hist_[size_t(i)] * win_[size_t(i)]; im_[size_t(i)] = 0.f; }
        fft();
        const int half = N_ / 2;
        for (int k = 0; k <= half; ++k) {
            const float p = (re_[size_t(k)] * re_[size_t(k)] + im_[size_t(k)] * im_[size_t(k)]) * powNorm_;
            P_[size_t(k)] = 10.f * std::log10(p + 1e-14f);
        }
        const int kLo = std::max(1, int(std::ceil(150.0 / bin_)));
        const int kHiMean = std::min(half - 1, int(std::floor(std::min(8000.0, fs_ * 0.45) / bin_)));
        const int kHiPk = std::min(half - 11, int(std::floor(std::min(12000.0, fs_ * 0.45) / bin_)));
        const float meanDb = powMeanDb(P_, kLo, kHiMean);

        // Local maxima (all of them for the comb check, strongest first)
        Peak pk[kMaxPeaks];
        int nPk = 0;
        for (int k = std::max(kLo, 2); k <= kHiPk; ++k) {
            const float b = P_[size_t(k)];
            if (b < kMinLevelDb - 20.f) continue;
            if (!(b > P_[size_t(k - 1)] && b >= P_[size_t(k + 1)] && b >= P_[size_t(k - 2)] && b >= P_[size_t(k + 2)])) continue;
            const float a = P_[size_t(k - 1)], c = P_[size_t(k + 1)];
            const float den = a - 2.f * b + c;
            const float delta = (den < -1e-6f) ? std::clamp(0.5f * (a - c) / den, -0.5f, 0.5f) : 0.f;
            Peak p{float((k + delta) * bin_), b - 0.25f * (a - c) * delta, k};
            if (nPk < kMaxPeaks) {
                pk[nPk++] = p;
            } else { // replace the weakest
                int wi = 0;
                for (int i = 1; i < nPk; ++i) if (pk[i].db < pk[wi].db) wi = i;
                if (p.db > pk[wi].db) pk[wi] = p;
            }
        }
        std::sort(pk, pk + nPk, [](const Peak& x, const Peak& y) { return x.db > y.db; });

        bool matched[kMaxTracks] = {};
        const int nCand = std::min(nPk, kMaxCand);
        for (int ci = 0; ci < nCand; ++ci) {
            const Peak& c = pk[ci];
            if (c.db < kMinLevelDb) continue;
            // PAPR
            if (c.db - meanDb < kPaprDb) continue;
            // PNPR (neighbours k+-4..10, power mean)
            {
                double s = 0.0; int n = 0;
                for (int j = 4; j <= 10; ++j) {
                    if (c.k - j >= 1) { s += std::pow(10.0, P_[size_t(c.k - j)] * 0.1); ++n; }
                    if (c.k + j < half) { s += std::pow(10.0, P_[size_t(c.k + j)] * 0.1); ++n; }
                }
                const float nb = float(10.0 * std::log10(s / std::max(1, n) + 1e-20));
                if (c.db - nb < kPnprDb) continue;
            }
            // PHPR vs 2f, 3f, f/2, f/3
            {
                float hm = -200.f;
                const double mults[4] = {2.0, 3.0, 0.5, 1.0 / 3.0};
                for (double m : mults) {
                    const double fm = c.hz * m;
                    if (fm < 70.0 || fm > fs_ * 0.45) continue;
                    hm = std::max(hm, maxDbNear(fm));
                }
                if (c.db - hm < kPhprDb) continue;
            }
            if (inHarmonicComb(c, pk, nPk)) continue;

            // IPMP / IMSD tracking
            const float tolHz = float(std::max(2.0 * bin_, 0.003 * c.hz));
            int best = -1;
            float bestD = 1e9f;
            for (int t = 0; t < kMaxTracks; ++t) {
                if (!trk_[t].used || matched[t]) continue;
                const float d = std::fabs(trk_[t].hz - c.hz);
                if (d <= tolHz && d < bestD) { bestD = d; best = t; }
            }
            if (best < 0) {
                for (int t = 0; t < kMaxTracks && best < 0; ++t) if (!trk_[t].used) best = t;
                if (best < 0) { // steal the track with the least history
                    best = 0;
                    for (int t = 1; t < kMaxTracks; ++t)
                        if (popcount(trk_[t].hist) < popcount(trk_[best].hist)) best = t;
                }
                trk_[best] = Track{};
                trk_[best].hz = c.hz;
                trk_[best].lastDb = c.db;
                trk_[best].used = true;
            }
            Track& tr = trk_[best];
            matched[best] = true;
            tr.slope = 0.7f * tr.slope + 0.3f * (c.db - tr.lastDb);
            tr.lastDb = c.db;
            tr.hz = 0.5f * tr.hz + 0.5f * c.hz;
            tr.hist = ((tr.hist << 1) | 1u) & kPersistMask;
            tr.pushHz(c.hz);
            if (popcount(tr.hist) >= kPersistNeed && tr.slope >= kMinSlopeDb) {
                bool moving;
                if (vibratoLike(tr, moving)) vibratoVetoes.fetch_add(1, std::memory_order_relaxed);
                else if (!moving || tr.fCount == kVibHist) onHowl(c.hz);
            }
        }
        for (int t = 0; t < kMaxTracks; ++t) {
            if (!trk_[t].used || matched[t]) continue;
            trk_[t].hist = (trk_[t].hist << 1) & kPersistMask;
            if (trk_[t].hist == 0) trk_[t].used = false;
        }
    }

    static int popcount(uint32_t v) { int n = 0; while (v) { v &= v - 1; ++n; } return n; }

    static float cents(float a, float b) { return 1200.f * std::fabs(std::log2(a / b)); }

    // Half the -3 dB bandwidth of a peaking notch of quality q, in cents (~28.6 at Q 30), capped
    // at 40. A howl further away than this is NOT covered by that notch.
    static float coverCents(float q) {
        return std::min(40.f, 1200.f * std::log2(1.f + 1.f / (2.f * std::max(q, 1.f))));
    }

    void onHowl(float f) {
        if (resetStale()) return; // never publish a notch from pre-reset audio
        // Already covered by a static (Learn Cabin) notch?
        for (int i = 0; i < NotchCmd::kStatic; ++i) {
            const float h = cmd.hz[i].load(std::memory_order_relaxed);
            if (h > 0.f && cents(f, h) <= 40.f) return;
        }
        // NEAREST live dynamic notch (not the first one within 40 cents: that left the howl next to
        // a maxed neighbour while the matching notch a few cents away never deepened).
        int near = -1;
        float nearC = 1e9f;
        for (int i = NotchCmd::kStatic; i < NotchCmd::kN; ++i) {
            if (!slot_[i].live) continue;
            const float c = cents(f, slot_[i].hz);
            if (c < nearC) { nearC = c; near = i; }
        }
        if (near >= 0 && nearC <= coverCents(slot_[near].q)) {
            Slot& s = slot_[near];
            s.lastTrig = clock_;
            if (clock_ - s.lastAction >= framesFor(kDeepenAfterS)) {
                if (s.depth > kDepthMaxDb) { // still ringing: deeper
                    s.depth = std::max(s.depth + kDepthStepDb, kDepthMaxDb);
                } else {                     // maxed and STILL ringing: re-centre and widen
                    s.hz = 0.5f * (s.hz + f);
                    s.q = std::max(kMinQ, s.q * kWidenFactor);
                    recenters.fetch_add(1, std::memory_order_relaxed);
                }
                s.lastAction = clock_;
                cmd.setSlot(near, s.hz, s.depth, s.q);
                cmd.publish();
            }
            return;
        }
        // New notch: free dynamic slot, else steal the shallowest, then the oldest
        int pick = -1;
        for (int i = NotchCmd::kStatic; i < NotchCmd::kN && pick < 0; ++i) if (!slot_[i].live) pick = i;
        if (pick < 0) {
            pick = NotchCmd::kStatic;
            for (int i = NotchCmd::kStatic + 1; i < NotchCmd::kN; ++i) {
                const Slot& a = slot_[i];
                const Slot& b = slot_[pick];
                if (a.depth > b.depth || (a.depth == b.depth && a.lastTrig < b.lastTrig)) pick = i;
            }
        }
        Slot& s = slot_[pick];
        s.live = true;
        s.hz = f;
        s.depth = kDepthFirstDb;
        s.q = (f < 400.f) ? 25.f : 30.f;
        s.lastTrig = s.lastAction = s.lastRelStep = clock_;
        cmd.setSlot(pick, s.hz, s.depth, s.q);
        cmd.publish();
        detections.fetch_add(1, std::memory_order_relaxed);
        lastDetectHz.store(f, std::memory_order_relaxed);
    }

    void releaseTick() {
        if (resetStale()) return;
        bool changed = false;
        const int64_t hold = framesFor(kReleaseHoldS), step = framesFor(kReleaseStepS);
        for (int i = NotchCmd::kStatic; i < NotchCmd::kN; ++i) {
            Slot& s = slot_[i];
            if (!s.live || clock_ - s.lastTrig < hold || clock_ - s.lastRelStep < step) continue;
            s.lastRelStep = clock_;
            s.depth += 1.f;
            if (s.depth >= -0.5f) {
                s = Slot{};
                cmd.clearSlot(i);
            } else {
                cmd.setSlot(i, s.hz, s.depth, s.q);
            }
            changed = true;
        }
        if (changed) cmd.publish();
    }
};

} // namespace vox
