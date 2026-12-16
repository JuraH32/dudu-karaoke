#pragma once
#include <algorithm>
#include <cmath>
#include <complex>
#include <cstdint>
#include <random>
#include <string>
#include <vector>

namespace lat {

using cpx = std::complex<float>;
static constexpr double kPi = 3.14159265358979323846;

// ---------- Iterative radix-2 complex FFT (in place) ----------
class Fft {
public:
    explicit Fft(int n) : n_(n), rev_(n), tw_(n / 2) {
        int lg = 0;
        while ((1 << lg) < n) ++lg;
        for (int i = 0; i < n; ++i) {
            int r = 0;
            for (int b = 0; b < lg; ++b) {
                if (i & (1 << b)) r |= 1 << (lg - 1 - b);
            }
            rev_[i] = r;
        }
        for (int k = 0; k < n / 2; ++k) {
            double a = -2.0 * kPi * k / n;
            tw_[k] = cpx(float(std::cos(a)), float(std::sin(a)));
        }
    }

    int size() const { return n_; }

    void forward(cpx* x) const { run(x, false); }

    void inverse(cpx* x) const {
        run(x, true);
        const float s = 1.0f / float(n_);
        for (int i = 0; i < n_; ++i) x[i] *= s;
    }

private:
    void run(cpx* x, bool inv) const {
        for (int i = 0; i < n_; ++i) {
            if (i < rev_[i]) std::swap(x[i], x[rev_[i]]);
        }
        for (int len = 2; len <= n_; len <<= 1) {
            const int half = len >> 1;
            const int step = n_ / len;
            for (int i = 0; i < n_; i += len) {
                for (int j = 0; j < half; ++j) {
                    const cpx w = tw_[j * step];
                    const float wr = w.real();
                    const float wi = inv ? -w.imag() : w.imag();
                    const cpx b = x[i + j + half];
                    const cpx v(b.real() * wr - b.imag() * wi, b.real() * wi + b.imag() * wr);
                    const cpx u = x[i + j];
                    x[i + j] = u + v;
                    x[i + j + half] = u - v;
                }
            }
        }
    }

    int n_;
    std::vector<int> rev_;
    std::vector<cpx> tw_;
};

inline int nextPow2(int v) {
    int n = 1;
    while (n < v) n <<= 1;
    return n;
}

// ---------- Signal generators ----------

// Exponential (log) sine sweep (Farina), default 300->7000 Hz, 250 ms, 10 ms half-Hann fades
inline std::vector<float> makeLogSweep(double fs, double f1, double f2, double T,
                                       double fadeMs, float amplitude) {
    const int L = int(std::lround(T * fs));
    const double K = T / std::log(f2 / f1);
    const int fade = std::max(1, int(fadeMs * 1e-3 * fs));
    std::vector<float> s(L);
    for (int n = 0; n < L; ++n) {
        const double t = n / fs;
        const double phase = 2.0 * kPi * f1 * K * (std::exp(t / K) - 1.0);
        double g = 1.0;
        if (n < fade) g = 0.5 - 0.5 * std::cos(kPi * n / fade);
        else if (n >= L - fade) g = 0.5 - 0.5 * std::cos(kPi * (L - 1 - n) / fade);
        s[n] = float(amplitude * g * std::sin(phase));
    }
    return s;
}

// OboeTester-style gated white noise burst (24-section pattern over 300 ms)
inline std::vector<float> makeGatedNoise(double fs, double T, float amplitude) {
    static const int pattern[24] = {1,0,0, 1,1,0,0,0, 1,1,1,0,0,0,0, 1,1,1,1,0,0,0,0,0};
    const int L = int(std::lround(T * fs));
    std::vector<float> s(L, 0.f);
    std::mt19937 rng(0x5EED1234u);
    std::uniform_real_distribution<float> dist(-1.f, 1.f);
    for (int n = 0; n < L; ++n) {
        int sec = std::min(23, int(24LL * n / std::max(1, L)));
        s[n] = pattern[sec] ? (amplitude * dist(rng)) : 0.f;
    }
    return s;
}

// Short windowed click pulse (for quick audible sanity check)
inline std::vector<float> makeClickPulse(double fs, float amplitude) {
    const int L = std::max(16, int(std::lround(0.004 * fs))); // 4 ms Hann-windowed 2 kHz burst
    std::vector<float> s(L, 0.f);
    for (int n = 0; n < L; ++n) {
        double w = 0.5 - 0.5 * std::cos(2.0 * kPi * n / (L - 1));
        double t = n / fs;
        s[n] = float(amplitude * w * std::sin(2.0 * kPi * 2000.0 * t));
    }
    return s;
}

// Time offset (s) of the k-th harmonic pre-echo in deconvolved ESS IR (negative = earlier)
inline double harmonicOffsetSec(double T, double f1, double f2, int k) {
    return -T * std::log(double(k)) / std::log(f2 / f1);
}

struct AnalyzerParams {
    double fs = 48000.0;
    double sweepF1 = 300.0;
    double sweepF2 = 7000.0;
    double sweepT = 0.25;
    double bandLo = 400.0;
    double bandHi = 6000.0;
    double bandTaper = 150.0;
    double minLagMs = 0.0;
    double maxLagMs = 1000.0;
    double faRelDb = 12.0;
    double faBackMs = 20.0;
    double regularization = 1e-3;
    int preRoll = 0;
    bool maskHarmonics = true;
};

struct SecondaryPeak {
    double deltaMs;
    double relDb;
};

struct LatencyResult {
    bool ok = false;
    std::string reason = "NO_SIGNAL";
    double firstArrivalSamples = -1.0;
    double maxPeakSamples = -1.0;
    double firstArrivalMs = 0.0;
    double maxPeakMs = 0.0;
    double faMinusMaxMs = 0.0;
    double pnrDb = 0.0;
    double uniquenessDb = 0.0;
    double rho = 0.0;
    double snrDb = 0.0;
    double clippedFraction = 0.0;
    double rxPeakDbfs = -200.0;
    double confidence = 0.0;
    std::vector<SecondaryPeak> secondary;
    std::vector<float> envelopeDb;  // 1 point per 1 ms (up to 1000 points) for CorrelogramView
    std::vector<float> zoomEnvDb;   // +-15 ms around FA at 0.1 ms resolution (301 points)
    double zoomStartMs = 0.0;
};

inline double sat01(double x) { return x < 0.0 ? 0.0 : (x > 1.0 ? 1.0 : x); }

inline double bandWindow(double f, const AnalyzerParams& p) {
    const double a = p.bandLo - p.bandTaper;
    const double b = p.bandLo;
    const double c = p.bandHi;
    const double d = p.bandHi + p.bandTaper;
    if (f <= a || f >= d) return 0.0;
    if (f < b) return 0.5 - 0.5 * std::cos(kPi * (f - a) / (b - a));
    if (f > c) return 0.5 + 0.5 * std::cos(kPi * (f - c) / (d - c));
    return 1.0;
}

inline double parabolicOffset(double em, double e0, double ep) {
    const double den = em - 2.0 * e0 + ep;
    return (std::fabs(den) < 1e-20) ? 0.0 : 0.5 * (em - ep) / den;
}

inline LatencyResult analyzeRoundTrip(const std::vector<float>& rx,
                                      const std::vector<float>& ref,
                                      const AnalyzerParams& p) {
    LatencyResult r;
    const int Lr = int(rx.size());
    const int Lt = int(ref.size());
    const double fs = p.fs;
    auto ms2n = [&](double ms) { return int(std::lround(ms * 1e-3 * fs)); };

    if (Lt < 16 || Lr < Lt + p.preRoll + 16 || fs <= 0.0) {
        r.reason = "RANGE";
        return r;
    }

    // Level & clip check
    double pk = 0.0;
    int clipped = 0;
    for (float v : rx) {
        double a = std::fabs(double(v));
        if (a > pk) pk = a;
        if (a >= 0.98) ++clipped;
    }
    r.clippedFraction = double(clipped) / double(Lr);
    r.rxPeakDbfs = 20.0 * std::log10(pk + 1e-12);

    // Regularised frequency-domain deconvolution -> analytic band-limited IR
    const int N = nextPow2(Lr + Lt - 1);
    Fft fft(N);
    std::vector<cpx> Y(N), R(N);
    for (int i = 0; i < Lr; ++i) Y[i] = cpx(rx[i], 0.f);
    for (int i = 0; i < Lt; ++i) R[i] = cpx(ref[i], 0.f);
    fft.forward(Y.data());
    fft.forward(R.data());

    double maxR2 = 0.0;
    for (int k = 0; k < N / 2; ++k) {
        maxR2 = std::max(maxR2, double(std::norm(R[k])));
    }
    const double eps = p.regularization * maxR2 + 1e-30;
    for (int k = 0; k < N; ++k) {
        if (k == 0 || k >= N / 2) {
            Y[k] = cpx(0.f, 0.f);
            continue;
        }
        const double w = bandWindow(k * fs / N, p);
        if (w == 0.0) {
            Y[k] = cpx(0.f, 0.f);
            continue;
        }
        const cpx g = Y[k] * std::conj(R[k]);
        Y[k] = g * float(2.0 * w / (double(std::norm(R[k])) + eps));
    }
    fft.inverse(Y.data());

    const int lagMax = Lr - Lt;
    std::vector<float> e(lagMax + 1);
    for (int l = 0; l <= lagMax; ++l) e[l] = std::abs(Y[l]);

    const int lo = std::max(0, p.preRoll + ms2n(p.minLagMs));
    const int hi = std::min(lagMax, p.preRoll + ms2n(p.maxLagMs));
    if (hi - lo < 8) {
        r.reason = "RANGE";
        return r;
    }

    int lpk = lo;
    float P = 0.f;
    for (int l = lo; l <= hi; ++l) {
        if (e[l] > P) { P = e[l]; lpk = l; }
    }
    if (P <= 0.f) return r;

    // Noise floor outside [lpk-120ms, lpk+250ms]
    std::vector<float> noise;
    const int exA = lpk - ms2n(120.0);
    const int exB = lpk + ms2n(250.0);
    for (int l = 0; l <= lagMax; ++l) {
        if (l < exA || l > exB) noise.push_back(e[l]);
    }
    double nRms = 1e-30, nP99 = 1e-30;
    if (noise.size() > 64) {
        double s2 = 0.0;
        for (float v : noise) s2 += double(v) * double(v);
        nRms = std::sqrt(s2 / double(noise.size()));
        size_t q = size_t(0.99 * double(noise.size() - 1));
        std::nth_element(noise.begin(), noise.begin() + q, noise.end());
        nP99 = noise[q];
    }

    // First arrival: earliest local max >= thr within faBackMs before global max
    const double thr = std::max(double(P) * std::pow(10.0, -p.faRelDb / 20.0),
                                nP99 * std::pow(10.0, 6.0 / 20.0));
    int lfa = lpk;
    for (int l = std::max(lo, lpk - ms2n(p.faBackMs)); l <= lpk; ++l) {
        if (e[l] >= thr) {
            while (l + 1 <= lpk && e[l + 1] >= e[l]) ++l;
            lfa = l;
            break;
        }
    }
    auto refine = [&](int l) {
        if (l <= 0 || l >= lagMax) return double(l);
        return double(l) + parabolicOffset(e[l - 1], e[l], e[l + 1]);
    };

    r.firstArrivalSamples = refine(lfa) - p.preRoll;
    r.maxPeakSamples = refine(lpk) - p.preRoll;
    r.firstArrivalMs = 1e3 * r.firstArrivalSamples / fs;
    r.maxPeakMs = 1e3 * r.maxPeakSamples / fs;
    r.faMinusMaxMs = r.maxPeakMs - r.firstArrivalMs;

    // Uniqueness: strongest competitor outside near zone & harmonic pre-echo masks
    const int nzA = lfa - ms2n(25.0);
    const int nzB = lfa + ms2n(80.0);
    float comp = 1e-30f;
    for (int l = 0; l <= lagMax; ++l) {
        if (l >= nzA && l <= nzB) continue;
        bool masked = false;
        if (p.maskHarmonics) {
            for (int k = 2; k <= 5 && !masked; ++k) {
                const int hk = lpk + int(std::lround(harmonicOffsetSec(p.sweepT, p.sweepF1, p.sweepF2, k) * fs));
                if (std::abs(l - hk) <= ms2n(3.0)) masked = true;
            }
        }
        if (!masked && e[l] > comp) comp = e[l];
    }
    r.pnrDb = 20.0 * std::log10(double(P) / nRms);
    r.uniquenessDb = 20.0 * std::log10(double(P) / double(comp));

    // OboeTester-like normalized correlation & SNR at FA lag
    {
        double sxy = 0.0, sxx = 0.0, syy = 0.0;
        for (int k = 0; k < Lt; ++k) {
            double x = rx[lfa + k];
            double y = ref[k];
            sxy += x * y;
            sxx += x * x;
            syy += y * y;
        }
        r.rho = (sxx > 0.0 && syy > 0.0) ? sxy / std::sqrt(sxx * syy) : 0.0;
        double bg = 0.0;
        for (int i = 0; i < p.preRoll; ++i) bg += double(rx[i]) * double(rx[i]);
        bg = (p.preRoll > 0) ? (bg / p.preRoll) : 1e-20;
        r.snrDb = 10.0 * std::log10((sxx / Lt + 1e-30) / (bg + 1e-30));
    }

    // Up to 6 secondary cabin reflection peaks (non-max-suppressed at 1 ms)
    {
        std::vector<std::pair<float, int>> cands;
        const int a = std::max(1, lfa - ms2n(25.0));
        const int b = std::min(lagMax - 1, lfa + ms2n(300.0));
        for (int l = a; l <= b; ++l) {
            if (e[l] > e[l - 1] && e[l] >= e[l + 1] && e[l] > thr * 0.5 && l != lfa) {
                cands.push_back({e[l], l});
            }
        }
        std::sort(cands.begin(), cands.end(), [](const auto& x, const auto& y) { return x.first > y.first; });
        std::vector<int> kept;
        for (const auto& c : cands) {
            bool nearKept = std::abs(c.second - lfa) < ms2n(1.0);
            for (int k : kept) {
                if (std::abs(k - c.second) < ms2n(1.0)) nearKept = true;
            }
            if (nearKept) continue;
            kept.push_back(c.second);
            r.secondary.push_back({1e3 * double(c.second - lfa) / fs, 20.0 * std::log10(double(c.first) / P)});
            if (kept.size() >= 6) break;
        }
    }

    // Full overview envelope (1 point per 1 ms)
    const int stepFull = std::max(1, ms2n(1.0));
    for (int l = lo; l <= hi; l += stepFull) {
        float m = 0.f;
        int end = std::min(hi + 1, l + stepFull);
        for (int j = l; j < end; ++j) m = std::max(m, e[j]);
        r.envelopeDb.push_back(float(20.0 * std::log10(double(m) / P + 1e-9)));
    }

    // Zoomed envelope (+-15 ms around FA at 0.1 ms resolution)
    const int zHalf = ms2n(15.0);
    const int zStep = std::max(1, ms2n(0.1));
    const int zLo = std::max(0, lfa - zHalf);
    const int zHi = std::min(lagMax, lfa + zHalf);
    r.zoomStartMs = 1e3 * double(zLo - p.preRoll) / fs;
    for (int l = zLo; l <= zHi; l += zStep) {
        float m = 0.f;
        int end = std::min(zHi + 1, l + zStep);
        for (int j = l; j < end; ++j) m = std::max(m, e[j]);
        r.zoomEnvDb.push_back(float(20.0 * std::log10(double(m) / P + 1e-9)));
    }

    // Confidence & reason code
    r.confidence = sat01((r.pnrDb - 15.0) / 20.0)
                 * sat01((r.uniquenessDb - 3.0) / 9.0)
                 * (r.clippedFraction > 1e-3 ? 0.5 : 1.0)
                 * (r.rxPeakDbfs < -50.0 ? 0.0 : 1.0);

    if (r.rxPeakDbfs < -50.0) r.reason = "NO_SIGNAL";
    else if (lpk <= lo + 1 || lpk >= hi - 1) r.reason = "RANGE";
    else if (r.clippedFraction > 1e-3) r.reason = "CLIPPED";
    else if (r.pnrDb < 20.0) r.reason = "LOW_SNR";
    else if (r.uniquenessDb < 6.0) r.reason = "AMBIGUOUS";
    else r.reason = "OK";

    r.ok = (r.confidence >= 0.5) && (r.reason == "OK" || r.reason == "CLIPPED");
    return r;
}

inline double median(std::vector<double> v) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    size_t n = v.size();
    return (n % 2) ? v[n / 2] : 0.5 * (v[n / 2 - 1] + v[n / 2]);
}

inline double iqr(std::vector<double> v) {
    if (v.size() < 2) return 0.0;
    std::sort(v.begin(), v.end());
    auto q = [&](double f) {
        double i = f * double(v.size() - 1);
        size_t a = size_t(i);
        double t = i - double(a);
        return (a + 1 < v.size()) ? (v[a] * (1.0 - t) + v[a + 1] * t) : v[a];
    };
    return q(0.75) - q(0.25);
}

struct SelfTestResult {
    bool passed = false;
    double digitalExpectedSamples = 12345.0;
    double digitalMeasuredSamples = 0.0;
    double cabinTrueMs = 250.300;
    double cabinMeasuredFaMs = 0.0;
    double cabinMeasuredMaxMs = 0.0;
    double cabinConfidence = 0.0;
    double analysisMs = 0.0;
};

inline SelfTestResult runDigitalSelfTest() {
    SelfTestResult st;
    const double fs = 48000.0;
    AnalyzerParams p;
    p.fs = fs;
    p.preRoll = int(0.2 * fs);
    auto ref = makeLogSweep(fs, p.sweepF1, p.sweepF2, p.sweepT, 10.0, 0.5f);
    const int Lr = p.preRoll + int(1.0 * fs) + int(ref.size()) + int(0.15 * fs);

    // 1. Exact digital delay self-test
    std::vector<float> rxDig(Lr, 0.f);
    const int K = 12345;
    for (size_t i = 0; i < ref.size(); ++i) rxDig[p.preRoll + K + i] = ref[i];
    auto rDig = analyzeRoundTrip(rxDig, ref, p);
    st.digitalMeasuredSamples = rDig.firstArrivalSamples;

    // 2. Synthetic car cabin with louder +1.7 ms reflection & speaker non-linearity
    std::vector<float> rx(Lr, 0.f);
    std::mt19937 rng(7);
    std::normal_distribution<float> gn(0.f, 1.f);
    std::vector<float> spk(ref.size());
    for (size_t i = 0; i < ref.size(); ++i) spk[i] = std::tanh(1.5f * ref[i]) / 1.5f;
    const int d0 = p.preRoll + int(std::lround(st.cabinTrueMs * 1e-3 * fs));
    struct Tap { double ms; float g; };
    std::vector<Tap> taps = {{0.0, 0.25f}, {1.7, 0.55f}, {3.1, 0.30f}, {6.5, 0.20f}};
    for (int k = 0; k < 1200; ++k) {
        double ms = 8.0 + 0.08 * k;
        taps.push_back({ms, float(0.10 * gn(rng) * std::pow(10.0, -3.0 * ms / 90.0))});
    }
    for (const auto& t : taps) {
        int d = d0 + int(std::lround(t.ms * 1e-3 * fs));
        for (size_t i = 0; i < spk.size() && d + int(i) < Lr; ++i) rx[d + i] += t.g * spk[i];
    }
    for (int i = 0; i < Lr; ++i) {
        rx[i] += 0.04f * float(std::sin(2 * kPi * 40 * i / fs) + std::sin(2 * kPi * 80 * i / fs)) + 0.004f * gn(rng);
    }

    timespec t0{}, t1{};
    clock_gettime(CLOCK_MONOTONIC, &t0);
    auto rCab = analyzeRoundTrip(rx, ref, p);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    st.analysisMs = double(t1.tv_sec - t0.tv_sec) * 1e3 + double(t1.tv_nsec - t0.tv_nsec) * 1e-6;
    st.cabinMeasuredFaMs = rCab.firstArrivalMs;
    st.cabinMeasuredMaxMs = rCab.maxPeakMs;
    st.cabinConfidence = rCab.confidence;
    st.passed = (std::fabs(st.digitalMeasuredSamples - st.digitalExpectedSamples) < 0.05)
             && (std::fabs(st.cabinMeasuredFaMs - st.cabinTrueMs) < 0.25)
             && rCab.ok;
    return st;
}

} // namespace lat
