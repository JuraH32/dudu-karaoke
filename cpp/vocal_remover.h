#pragma once
// Real-time stereo STFT center-cut vocal remover (pure C++17, self-contained, header-only).
//
// Runs on the separate 48 kHz stereo replay path (AudioPlaybackCapture -> this -> normal-latency
// AudioTrack). It is NEVER part of the FastMixer F1 mic path, so it adds 0 ms to the vocal.
//
// Framing: Fs = 48000, N = 2048, H = 512 (10.67 ms hop, 42.67 ms acquisition). Periodic
// sqrt-Hann analysis window w[n] = sqrt(0.5 - 0.5 cos(2 pi n / N)), synthesis window w[n] / 2,
// inverse FFT scaled by 1/N: four shifted products w^2/2 sum to exactly 1 (WOLA unity).
//
// Per hop: one complex FFT carries both real channels (L in re, R in im), a pan + inter-channel
// coherence mask selects the shared ("center") component of M = (L + R) / 2, the mask is smoothed
// across frequency and time, band-limited to 180 Hz .. 6.5 kHz (bass/kick and air/cymbals kept),
// and the reconstructed mono center waveform c is subtracted EQUALLY from the delayed original:
//   Lout = Ldry - b * g * c,  Rout = Rdry - b * g * c    (stereo side L - R preserved exactly)
//
// Mono safeguard: when the material is (nearly) mono, removing the center would remove everything,
// so b ramps to 0 (dry) while rho > 0.96 for 0.5 s, and back to 1 below 0.90 for 0.75 s.
//
// Real-time contract: all memory is allocated in the constructor; processInterleavedI16() and
// reset() never allocate. setPct() / isMonoBypassed() are lock-free and may be called from any
// thread; processInterleavedI16() / reset() must be serialized by the owner.

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace vr {

static constexpr double kVrPi = 3.14159265358979323846;

// ---------- Self-contained iterative radix-2 complex FFT (float, preallocated tables) ----------
class Radix2Fft {
public:
    explicit Radix2Fft(int n) : n_(n), cos_(size_t(n / 2)), sin_(size_t(n / 2)), rev_(size_t(n)) {
        int bits = 0;
        while ((1 << bits) < n) ++bits;
        for (int i = 0; i < n; ++i) {
            int r = 0;
            for (int b = 0; b < bits; ++b)
                if (i & (1 << b)) r |= 1 << (bits - 1 - b);
            rev_[size_t(i)] = r;
        }
        for (int k = 0; k < n / 2; ++k) {
            const double a = 2.0 * kVrPi * double(k) / double(n);
            cos_[size_t(k)] = float(std::cos(a));
            sin_[size_t(k)] = float(std::sin(a));
        }
    }

    int size() const { return n_; }

    // In-place, unscaled. Forward uses e^{-i 2 pi k n / N}; inverse uses e^{+i ...}.
    void transform(float* re, float* im, bool inverse) const {
        const int n = n_;
        for (int i = 0; i < n; ++i) {
            const int j = rev_[size_t(i)];
            if (j > i) {
                std::swap(re[i], re[j]);
                std::swap(im[i], im[j]);
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            const int half = len >> 1;
            const int step = n / len;
            for (int i = 0; i < n; i += len) {
                for (int j = 0; j < half; ++j) {
                    const float wr = cos_[size_t(j * step)];
                    const float wi = inverse ? sin_[size_t(j * step)] : -sin_[size_t(j * step)];
                    const int a = i + j, b = a + half;
                    const float xr = re[b] * wr - im[b] * wi;
                    const float xi = re[b] * wi + im[b] * wr;
                    re[b] = re[a] - xr;
                    im[b] = im[a] - xi;
                    re[a] += xr;
                    im[a] += xi;
                }
            }
        }
    }

private:
    int n_;
    std::vector<float> cos_, sin_;
    std::vector<int> rev_;
};

class VocalRemover {
public:
    static constexpr int kFs = 48000;
    static constexpr int kN = 2048;
    static constexpr int kH = 512;
    static constexpr int kBins = kN / 2 + 1;
    /** Output frames lag input frames by this much (analysis window minus one hop). */
    static constexpr int kLatencyFrames = kN - kH;
    /** Pending-output ring capacity (frames); callers should pass outCap >= inFrames + kH. */
    static constexpr int kOutCapFrames = 8192;

    VocalRemover()
        : fft_(kN),
          win_(kN), histL_(kN), histR_(kN), re_(kN), im_(kN), ola_(kN),
          A_(kBins), B_(kBins), Cr_(kBins), D_(kBins), T_(kBins), band_(kBins),
          Mre_(kBins), Mim_(kBins),
          outRing_(size_t(kOutCapFrames) * 2) {
        for (int n = 0; n < kN; ++n)
            win_[size_t(n)] = float(std::sqrt(0.5 - 0.5 * std::cos(2.0 * kVrPi * double(n) / double(kN))));
        for (int k = 0; k < kBins; ++k) {
            const double f = double(k) * double(kFs) / double(kN);
            double b = smooth(120.0, 160.0, f) * (1.0 - smooth(7800.0, 9000.0, f));
            if (k == 0 || k == kN / 2) b = 0.0; // zero DC and Nyquist
            band_[size_t(k)] = b;
        }
        monoK0_ = int(std::ceil(160.0 * kN / kFs));
        monoK1_ = int(std::floor(7800.0 * kN / kFs));
        reset();
    }

    VocalRemover(const VocalRemover&) = delete;
    VocalRemover& operator=(const VocalRemover&) = delete;

    /** Clears every bit of signal state (no allocation). Keeps the slider position. */
    void reset() {
        std::fill(histL_.begin(), histL_.end(), 0.f);
        std::fill(histR_.begin(), histR_.end(), 0.f);
        std::fill(ola_.begin(), ola_.end(), 0.f);
        std::fill(A_.begin(), A_.end(), 0.0);
        std::fill(B_.begin(), B_.end(), 0.0);
        std::fill(Cr_.begin(), Cr_.end(), 0.0);
        std::fill(D_.begin(), D_.end(), 0.0);
        std::fill(T_.begin(), T_.end(), 0.0);
        acc_ = 0;
        hopsDone_ = 0;
        statsInit_ = false;
        ringRead_ = ringCount_ = 0;
        overflowFrames_ = 0;
        // Mono safeguard: start dry and undecided.
        monoInit_ = false;
        sA_ = sB_ = sC_ = 0.0;
        monoBypass_ = true;
        monoDecided_ = false;
        aboveSec_ = belowSec_ = 0.0;
        b_ = 0.f;
        rho_.store(0.f, std::memory_order_relaxed);
        monoPub_.store(false, std::memory_order_relaxed);
        // Gain starts settled at the current target (no ramp from a stale value).
        g_ = pctToGain(pct_.load(std::memory_order_relaxed));
    }

    /** Removal amount 0..100 % (thread-safe). */
    void setPct(float pct) {
        if (!(pct == pct)) pct = 0.f; // NaN guard
        pct_.store(std::max(0.f, std::min(100.f, pct)), std::memory_order_relaxed);
    }
    float getPct() const { return pct_.load(std::memory_order_relaxed); }

    /** True when the mono safeguard decided the source is mono and removal is bypassed. */
    bool isMonoBypassed() const { return monoPub_.load(std::memory_order_relaxed); }
    /** Smoothed 220..6000 Hz inter-channel correlation (diagnostics). */
    float monoRho() const { return rho_.load(std::memory_order_relaxed); }
    long long overflowFrames() const { return overflowFrames_; }

    /** Piecewise-linear depth curve: (0,0 dB) (0.50,12 dB) (0.75,20 dB) (1.0,36 dB). */
    static double pctToDepthDb(double pct) {
        const double x = std::max(0.0, std::min(1.0, pct / 100.0));
        static const double xs[4] = {0.0, 0.50, 0.75, 1.0};
        static const double ds[4] = {0.0, 12.0, 20.0, 36.0};
        for (int i = 0; i < 3; ++i) {
            if (x <= xs[i + 1]) {
                const double t = (x - xs[i]) / (xs[i + 1] - xs[i]);
                return ds[i] + t * (ds[i + 1] - ds[i]);
            }
        }
        return 36.0;
    }
    /** Linear subtraction gain g = 1 - 10^(-depth/20) (0 at 0 %). */
    static float pctToGain(float pct) {
        const double d = pctToDepthDb(pct);
        return d <= 0.0 ? 0.f : float(1.0 - std::pow(10.0, -d / 20.0));
    }

    /** Max |sum_m wa*ws - 1| over one hop (WOLA reconstruction error of the window pair). */
    static double wolaUnityMaxError() {
        double worst = 0.0;
        for (int n = 0; n < kH; ++n) {
            double s = 0.0;
            for (int m = 0; m < kN / kH; ++m) {
                const int i = n + m * kH;
                const double w = std::sqrt(0.5 - 0.5 * std::cos(2.0 * kVrPi * double(i) / double(kN)));
                s += w * (w * 0.5);
            }
            worst = std::max(worst, std::fabs(s - 1.0));
        }
        return worst;
    }

    /**
     * Consumes inFrames interleaved stereo int16 frames (any count, e.g. 480 from AudioRecord),
     * and writes up to outCapFrames processed interleaved stereo frames. Returns frames written.
     * The output stream is the input stream delayed by kLatencyFrames (+ hop accumulation): the
     * first output frame corresponds to the first input frame (negative-time startup is dropped).
     */
    int processInterleavedI16(const int16_t* in, int inFrames, int16_t* out, int outCapFrames) {
        constexpr float kIn = 1.f / 32768.f;
        int i = 0;
        while (in && i < inFrames) {
            const int take = std::min(inFrames - i, kH - acc_);
            float* dl = &histL_[size_t(kN - kH + acc_)];
            float* dr = &histR_[size_t(kN - kH + acc_)];
            const int16_t* src = in + size_t(i) * 2;
            for (int f = 0; f < take; ++f) {
                dl[f] = float(src[2 * f]) * kIn;
                dr[f] = float(src[2 * f + 1]) * kIn;
            }
            acc_ += take;
            i += take;
            if (acc_ == kH) {
                processHop();
                acc_ = 0;
            }
        }
        // Drain the pending output ring.
        const int n = (out && outCapFrames > 0) ? std::min(outCapFrames, ringCount_) : 0;
        for (int f = 0; f < n; ++f) {
            const size_t r = size_t((ringRead_ + f) % kOutCapFrames) * 2;
            out[2 * f] = outRing_[r];
            out[2 * f + 1] = outRing_[r + 1];
        }
        ringRead_ = (ringRead_ + n) % kOutCapFrames;
        ringCount_ -= n;
        return n;
    }

private:
    static double smooth(double a, double b, double x) {
        const double t = std::max(0.0, std::min(1.0, (x - a) / (b - a)));
        return t * t * (3.0 - 2.0 * t);
    }

    static int16_t softClampI16(float x) {
        // Transparent below 0.9 FS, smooth knee into +-1.0 FS above.
        const float a = std::fabs(x);
        float y = x;
        if (a > 0.9f) {
            const float over = (a - 0.9f) / 0.1f;
            y = std::copysign(0.9f + 0.1f * std::tanh(over), x);
        }
        long v = std::lrintf(y * 32768.f);
        if (v > 32767) v = 32767;
        if (v < -32768) v = -32768;
        return int16_t(v);
    }

    void processHop() {
        constexpr double dt = double(kH) / double(kFs);
        constexpr double kEps = 1e-14;
        const double alphaStat = std::exp(-dt / 0.032);
        const double aAtk = std::exp(-dt / 0.018);
        const double aRel = std::exp(-dt / 0.110);
        const double invN2 = 1.0 / (double(kN) * double(kN));

        // --- Hop RMS per channel (newest H samples) for the mono-guard silence freeze ---
        double eL = 0.0, eR = 0.0;
        for (int n = kN - kH; n < kN; ++n) {
            eL += double(histL_[size_t(n)]) * histL_[size_t(n)];
            eR += double(histR_[size_t(n)]) * histR_[size_t(n)];
        }
        const double rmsL = std::sqrt(eL / kH), rmsR = std::sqrt(eR / kH);

        // --- Analysis: L in re, R in im, one complex FFT ---
        for (int n = 0; n < kN; ++n) {
            re_[size_t(n)] = histL_[size_t(n)] * win_[size_t(n)];
            im_[size_t(n)] = histR_[size_t(n)] * win_[size_t(n)];
        }
        fft_.transform(re_.data(), im_.data(), false);

        const float pctNow = pct_.load(std::memory_order_relaxed);
        // Above 65 %, blend balanced center bins toward full karaoke Mid-Side cut so vocals with
        // stereo reverb/doublers or overlapping stereo instruments are still carved out strongly.
        const double msBlend = smooth(65.0, 100.0, double(pctNow));

        double sumA = 0.0, sumB = 0.0, sumC = 0.0;
        for (int k = 0; k < kBins; ++k) {
            const int km = (kN - k) & (kN - 1);
            const double a = re_[size_t(k)], b = im_[size_t(k)];
            const double c = re_[size_t(km)], d = im_[size_t(km)];
            // L = (Z[k] + conj(Z[N-k])) / 2,  R = (Z[k] - conj(Z[N-k])) / (2i)
            const double lr = 0.5 * (a + c), li = 0.5 * (b - d);
            const double rr = 0.5 * (b + d), ri = 0.5 * (c - a);
            Mre_[size_t(k)] = 0.5 * (lr + rr); // unscaled mid for synthesis
            Mim_[size_t(k)] = 0.5 * (li + ri);
            const double pa = (lr * lr + li * li) * invN2;
            const double pb = (rr * rr + ri * ri) * invN2;
            const double pc = (lr * rr + li * ri) * invN2; // Re(L * conj(R))
            if (!statsInit_) {
                A_[size_t(k)] = pa; B_[size_t(k)] = pb; Cr_[size_t(k)] = pc;
            } else {
                A_[size_t(k)] = alphaStat * A_[size_t(k)] + (1.0 - alphaStat) * pa;
                B_[size_t(k)] = alphaStat * B_[size_t(k)] + (1.0 - alphaStat) * pb;
                Cr_[size_t(k)] = alphaStat * Cr_[size_t(k)] + (1.0 - alphaStat) * pc;
            }
            const double A = A_[size_t(k)], B = B_[size_t(k)], C = Cr_[size_t(k)];
            const double sa = std::sqrt(A), sb = std::sqrt(B);
            const double p = std::fabs(sa - sb) / (sa + sb + kEps);
            const double r = std::max(-1.0, std::min(1.0, C / std::sqrt(A * B + kEps * kEps)));
            const double P = 1.0 - smooth(0.15, 0.55, p);
            const double Q = smooth(0.15, 0.65, r);
            // At high slider values, any L/R-balanced bin with positive coherence gets strong
            // center-cut even when overlapping stereo instruments/reverb lower r below 0.65.
            const double Qms = smooth(-0.05, 0.25, r);
            const double mask = P * std::max(Q, msBlend * Qms);
            D_[size_t(k)] = mask * smooth(1e-12, 1e-10, A + B);
            if (k >= monoK0_ && k <= monoK1_) {
                sumA += A; sumB += B; sumC += C;
            }
        }
        statsInit_ = true;

        // --- Frequency (3-bin) + asymmetric time smoothing, band protection AFTER smoothing ---
        for (int k = 0; k < kBins; ++k) {
            const double dm = D_[size_t(k > 0 ? k - 1 : 0)];
            const double dp = D_[size_t(k < kBins - 1 ? k + 1 : kBins - 1)];
            const double F = 0.25 * dm + 0.5 * D_[size_t(k)] + 0.25 * dp;
            const double a = (F > T_[size_t(k)]) ? aAtk : aRel;
            T_[size_t(k)] = a * T_[size_t(k)] + (1.0 - a) * F;
        }

        // --- Mono safeguard ---
        updateMonoGuard(dt, rmsL, rmsR, sumA, sumB, sumC);

        // --- Slider target ---
        const float gTarget = pctToGain(pct_.load(std::memory_order_relaxed));
        const float bTarget = monoBypass_ ? 0.f : 1.f;
        // Always synthesize (keeps the overlap-add complete, so raising the slider from 0 % never
        // exposes a partially overlapped center estimate). Cost: one extra 2048-pt FFT per hop.
        {
            // Hermitian cut spectrum: cut[k] = band * T * M, DC/Nyquist zero.
            std::fill(re_.begin(), re_.end(), 0.f);
            std::fill(im_.begin(), im_.end(), 0.f);
            for (int k = 1; k < kN / 2; ++k) {
                const double m = band_[size_t(k)] * T_[size_t(k)];
                const float cr = float(m * Mre_[size_t(k)]);
                const float ci = float(m * Mim_[size_t(k)]);
                re_[size_t(k)] = cr;
                im_[size_t(k)] = ci;
                re_[size_t(kN - k)] = cr;
                im_[size_t(kN - k)] = -ci;
            }
            fft_.transform(re_.data(), im_.data(), true);
            const float scale = 0.5f / float(kN); // synthesis window w/2 and 1/N inverse
            for (int n = 0; n < kN; ++n)
                ola_[size_t(n)] += re_[size_t(n)] * win_[size_t(n)] * scale;
        }

        // --- Emit the oldest H finalized frames (drop negative-time startup hops) ---
        if (hopsDone_ >= kN / kH - 1) {
            if (ringCount_ + kH > kOutCapFrames) { // caller is not draining: drop oldest
                ringRead_ = (ringRead_ + kH) % kOutCapFrames;
                ringCount_ -= kH;
                overflowFrames_ += kH;
            }
            const float gStep = 1.f / (0.040f * float(kFs));
            const float bStep = 1.f / (0.100f * float(kFs));
            int w = (ringRead_ + ringCount_) % kOutCapFrames;
            for (int n = 0; n < kH; ++n) {
                if (g_ < gTarget) g_ = std::min(gTarget, g_ + gStep);
                else if (g_ > gTarget) g_ = std::max(gTarget, g_ - gStep);
                if (b_ < bTarget) b_ = std::min(bTarget, b_ + bStep);
                else if (b_ > bTarget) b_ = std::max(bTarget, b_ - bStep);
                const float dl = histL_[size_t(n)], dr = histR_[size_t(n)];
                int16_t ol, orr;
                if (g_ == 0.f) {
                    // Settled/at zero: exact original PCM16 (no limiter, no reconstruction).
                    ol = int16_t(std::lrintf(dl * 32768.f));
                    orr = int16_t(std::lrintf(dr * 32768.f));
                } else {
                    const float s = b_ * g_ * ola_[size_t(n)];
                    ol = softClampI16(dl - s);
                    orr = softClampI16(dr - s);
                }
                outRing_[size_t(w) * 2] = ol;
                outRing_[size_t(w) * 2 + 1] = orr;
                w = (w + 1) % kOutCapFrames;
            }
            ringCount_ += kH;
        }
        ++hopsDone_;

        // --- Shift history and overlap-add accumulator by one hop ---
        std::memmove(histL_.data(), histL_.data() + kH, sizeof(float) * size_t(kN - kH));
        std::memmove(histR_.data(), histR_.data() + kH, sizeof(float) * size_t(kN - kH));
        std::memmove(ola_.data(), ola_.data() + kH, sizeof(float) * size_t(kN - kH));
        std::fill(ola_.begin() + (kN - kH), ola_.end(), 0.f);
    }

    void updateMonoGuard(double dt, double rmsL, double rmsR, double sumA, double sumB, double sumC) {
        constexpr double kSilence = 0.001; // -60 dBFS
        constexpr double kEps = 1e-14;
        const bool frozen = (rmsL < kSilence || rmsR < kSilence);
        if (!frozen) {
            if (!monoInit_) {
                sA_ = sumA; sB_ = sumB; sC_ = sumC;
                monoInit_ = true;
            } else {
                const double a = std::exp(-dt / 0.4);
                sA_ = a * sA_ + (1.0 - a) * sumA;
                sB_ = a * sB_ + (1.0 - a) * sumB;
                sC_ = a * sC_ + (1.0 - a) * sumC;
            }
            const double rho = sC_ / std::sqrt(sA_ * sB_ + kEps * kEps);
            rho_.store(float(rho), std::memory_order_relaxed);
            if (monoBypass_) {
                belowSec_ = (rho < 0.94) ? belowSec_ + dt : 0.0;
                aboveSec_ = (rho > 0.97) ? aboveSec_ + dt : 0.0;
                if (belowSec_ >= 0.35 - 1e-9) {
                    monoBypass_ = false;
                    monoDecided_ = true;
                    belowSec_ = aboveSec_ = 0.0;
                } else if (!monoDecided_ && aboveSec_ >= 0.5 - 1e-9) {
                    monoDecided_ = true; // initial state confirmed as mono
                }
            } else {
                aboveSec_ = (rho > 0.97) ? aboveSec_ + dt : 0.0;
                if (aboveSec_ >= 0.5 - 1e-9) {
                    monoBypass_ = true;
                    monoDecided_ = true;
                    aboveSec_ = belowSec_ = 0.0;
                }
            }
        }
        monoPub_.store(monoBypass_ && monoDecided_, std::memory_order_relaxed);
    }

    Radix2Fft fft_;
    std::vector<float> win_, histL_, histR_, re_, im_, ola_;
    std::vector<double> A_, B_, Cr_, D_, T_, band_, Mre_, Mim_;
    std::vector<int16_t> outRing_;
    int monoK0_ = 0, monoK1_ = 0;

    int acc_ = 0;
    long long hopsDone_ = 0;
    bool statsInit_ = false;
    int ringRead_ = 0, ringCount_ = 0;
    long long overflowFrames_ = 0;

    bool monoInit_ = false;
    double sA_ = 0.0, sB_ = 0.0, sC_ = 0.0;
    bool monoBypass_ = true, monoDecided_ = false;
    double aboveSec_ = 0.0, belowSec_ = 0.0;
    float b_ = 0.f;
    float g_ = 0.f;

    std::atomic<float> pct_{0.f};
    std::atomic<float> rho_{0.f};
    std::atomic<bool> monoPub_{false};
};

} // namespace vr
