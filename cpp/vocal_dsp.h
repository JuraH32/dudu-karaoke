#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <vector>

#include "afs_detector.h"

namespace vox {

static constexpr double kPi = 3.14159265358979323846;

inline float coefForMs(double ms, double fs) {
    return float(std::exp(-1.0 / std::max(1.0, ms * 1e-3 * fs)));
}

inline float dbToLin(double db) {
    return float(std::pow(10.0, db / 20.0));
}

struct Biquad {
    float b0 = 1.f, b1 = 0.f, b2 = 0.f, a1 = 0.f, a2 = 0.f, z1 = 0.f, z2 = 0.f;

    inline float process(float x) {
        const float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }

    void reset() { z1 = z2 = 0.f; }

    void set(double B0, double B1, double B2, double A0, double A1, double A2) {
        b0 = float(B0 / A0);
        b1 = float(B1 / A0);
        b2 = float(B2 / A0);
        a1 = float(A1 / A0);
        a2 = float(A2 / A0);
    }

    void highpass(double fs, double f0, double Q = 0.70710678) {
        f0 = std::clamp(f0, 20.0, fs * 0.45);
        const double w = 2.0 * kPi * f0 / fs;
        const double c = std::cos(w);
        const double al = std::sin(w) / (2.0 * Q);
        set((1.0 + c) * 0.5, -(1.0 + c), (1.0 + c) * 0.5, 1.0 + al, -2.0 * c, 1.0 - al);
    }

    void lowpass(double fs, double f0, double Q = 0.70710678) {
        f0 = std::clamp(f0, 20.0, fs * 0.45);
        const double w = 2.0 * kPi * f0 / fs;
        const double c = std::cos(w);
        const double al = std::sin(w) / (2.0 * Q);
        set((1.0 - c) * 0.5, 1.0 - c, (1.0 - c) * 0.5, 1.0 + al, -2.0 * c, 1.0 - al);
    }

    void peaking(double fs, double f0, double gainDb, double Q) {
        f0 = std::clamp(f0, 20.0, fs * 0.45);
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w = 2.0 * kPi * f0 / fs;
        const double c = std::cos(w);
        const double al = std::sin(w) / (2.0 * Q);
        set(1.0 + al * A, -2.0 * c, 1.0 - al * A, 1.0 + al / A, -2.0 * c, 1.0 - al / A);
    }

    void highShelf(double fs, double f0, double gainDb) {
        f0 = std::clamp(f0, 20.0, fs * 0.45);
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w = 2.0 * kPi * f0 / fs;
        const double c = std::cos(w);
        const double al = std::sin(w) * 0.5 * std::sqrt(2.0);
        const double sA = 2.0 * std::sqrt(A) * al;
        set(A * ((A + 1.0) + (A - 1.0) * c + sA),
            -2.0 * A * ((A - 1.0) + (A + 1.0) * c),
            A * ((A + 1.0) + (A - 1.0) * c - sA),
            (A + 1.0) - (A - 1.0) * c + sA,
            2.0 * ((A - 1.0) - (A + 1.0) * c),
            (A + 1.0) - (A - 1.0) * c - sA);
    }
};

struct DcBlocker {
    float R = 0.995f, x1 = 0.f, y1 = 0.f;
    void reset() { x1 = y1 = 0.f; }
    inline float process(float x) {
        const float y = x - x1 + R * y1;
        x1 = x;
        y1 = y;
        return y;
    }
};

// Adaptive vocal-band + spectral-ratio music-rejecting noise gate (0-sample dry latency, -60 dB floor)
// Tracks continuous cabin music floor and compares vocal formant band (350-3200 Hz) against
// out-of-band music energy (<220 Hz bass/kick + >4800 Hz cymbals/hats) so Spotify bleed stays muted
// even when digital mic gain is boosted high (+18..+24 dB).
struct NoiseGate {
    float openThr = dbToLin(-28.0);
    float closeThr = dbToLin(-36.0);
    float floorGain = dbToLin(-60.0);
    float adaptiveMarginLin = dbToLin(8.0);  // voice must exceed tracked music floor by +8.0 dB to open
    float bandRatioMin = 0.78f;              // reject pure sub-bass (<110Hz) / cymbal (>5.5kHz) bleed without cutting chest voice
    float atk = 0.f, rel = 0.f, gOpen = 0.f, gClose = 0.f;
    float floorRise = 0.f, floorFall = 0.f, outAtk = 0.f, outRel = 0.f, voiceDomCoef = 0.f;
    float env = 0.f, floorEnv = 0.f, outEnv = 0.f, g = 0.f;
    float voiceDom = 0.f; // ~120 ms smoothed fraction of samples where the voice band dominates
    int holdSamples = 0, holdLeft = 0;
    std::atomic<bool> open{false};
    float voiceFloor = 0.f, recoveryCoef = 0.f;
    int voiceMemory = 0, voiceMemoryMax = 0;
    bool floorContaminated = false;
    bool enabled = true;
    bool musicReject = true;
    Biquad scHp, scLp, lowLp, highHp;

    void prepare(double fs) {
        atk = coefForMs(1.5, fs);
        rel = coefForMs(85.0, fs);
        gOpen = coefForMs(1.5, fs);
        gClose = coefForMs(95.0, fs);
        floorRise = coefForMs(500.0, fs);
        floorFall = coefForMs(150.0, fs);
        outAtk = coefForMs(10.0, fs);
        outRel = coefForMs(160.0, fs);
        voiceDomCoef = coefForMs(120.0, fs);
        voiceMemoryMax = int(3.0 * fs);
        recoveryCoef = coefForMs(45.0, fs);
        voiceMemory = 0;
        floorContaminated = false;
        holdSamples = int(0.35 * fs); // smooth 350 ms hold across breaths & 2-singer handoffs
        scHp.highpass(fs, 280.0);
        scLp.lowpass(fs, 3500.0);
        lowLp.lowpass(fs, 110.0);   // true car sub/kick bass only (keeps 120-280 Hz chest voice safe!)
        highHp.highpass(fs, 5500.0);
        env = 0.f;
        floorEnv = openThr * 0.4f;
        outEnv = 0.f;
        voiceDom = 0.f;
        g = floorGain;
        holdLeft = 0;
        open = false;
    }

    void setThresholdDb(float db) {
        openThr = dbToLin(db);
        closeThr = dbToLin(db - 8.0);
    }

    void resetState() {
        scHp.reset();
        scLp.reset();
        lowLp.reset();
        highHp.reset();
        env = 0.f;
        floorEnv = openThr * 0.4f;
        outEnv = 0.f;
        voiceDom = 0.f;
        voiceMemory = 0;
        floorContaminated = false;
        g = floorGain;
        holdLeft = 0;
        open.store(false, std::memory_order_relaxed);
    }

    inline float process(float x) {
        if (!enabled) {
            open.store(true, std::memory_order_relaxed);
            voiceMemory = 0;
            g = 1.f;
            return x;
        }
        bool isOpen = open.load(std::memory_order_relaxed);
        // 1. Vocal formant band (350-3200 Hz)
        const float sc = scLp.process(scHp.process(x));
        const float a = std::fabs(sc);
        env = a > env ? (atk * env + (1.f - atk) * a) : (rel * env + (1.f - rel) * a);

        float effOpen = openThr;
        float effClose = closeThr;
        bool spectralOk = true;

        if (musicReject) {
            // 2. Out-of-band music energy (<220 Hz bass/kick + >4800 Hz hi-hats/cymbals)
            const float o = std::fabs(lowLp.process(x)) + std::fabs(highHp.process(x));
            outEnv = o > outEnv ? (outAtk * outEnv + (1.f - outAtk) * o)
                                : (outRel * outEnv + (1.f - outRel) * o);

            // In-band (voice) vs out-of-band (bass/cymbal) balance. Computed BEFORE the floor update:
            // it decides whether an open gate is being held by a singer or by music bleed.
            spectralOk = (env >= outEnv * bandRatioMin);
            voiceDom = voiceDomCoef * voiceDom + (1.f - voiceDomCoef) * (spectralOk ? 1.f : 0.f);

            // 3. Slow ambient music-floor tracker:
            //    - below the floor: decay smoothly (floorFall);
            //    - closed gate: adapt cleanly upward to cabin music bleed (floorRise);
            //    - open gate held by out-of-band-dominated content (music bleed): keep adapting;
            //    - open gate on voice (spectralOk): FREEZE. The floor must never learn the singers,
            //      otherwise it ratchets the close threshold above a sustained 2-mic duet and cuts it.
            // Remember a floor proven to admit this singer, before a burst can raise it.
            // Expire on silence or after 3 s. Cold-start music has no baseline to restore.
            if (voiceMemory > 0) --voiceMemory;
            if (env < closeThr) voiceMemory = 0;
            if (!voiceMemory) floorContaminated = false;
            if (isOpen && spectralOk && voiceDom > 0.85f &&
                env > std::max(openThr, floorEnv * adaptiveMarginLin)) {
                voiceFloor = floorEnv;
                voiceMemory = voiceMemoryMax;
                floorContaminated = false;
            } else if (voiceMemory && voiceDom < 0.5f) {
                floorContaminated = true;
            }
            if (floorContaminated && spectralOk && voiceDom > 0.8f &&
                env >= openThr && floorEnv > voiceFloor) {
                floorEnv += (1.f - recoveryCoef) * (voiceFloor - floorEnv);
            } else if (env < floorEnv) {
                floorEnv = floorFall * floorEnv + (1.f - floorFall) * env;
            } else if (!isOpen || !spectralOk) {
                floorEnv = floorRise * floorEnv + (1.f - floorRise) * env;
            }

            const float adaptOpen = floorEnv * adaptiveMarginLin;
            if (adaptOpen > effOpen) {
                effOpen = adaptOpen;
                // +3 dB above the tracked music floor so steady music closes cleanly. While the
                // voice band dominates, the close threshold may NEVER exceed the configured open
                // threshold: no ratchet above the singers. Only bleed whose out-of-band energy
                // (bass/cymbals) dominates most of the time (voiceDom low) keeps the uncapped
                // floor+3 dB, so loud steady music that slipped the gate open still closes it.
                // (voiceDom is smoothed because spectralOk flickers on borderline music.)
                const float adaptClose = adaptOpen * dbToLin(-5.0);
                effClose = (voiceDom > 0.75f) ? std::min(adaptClose, openThr) : adaptClose;
            }
        }

        if (env > effOpen && spectralOk) {
            isOpen = true;
            holdLeft = holdSamples;
        } else if (env < effClose) {
            if (holdLeft > 0) --holdLeft;
            else isOpen = false;
        } else if (isOpen) {
            holdLeft = holdSamples;
        }
        open.store(isOpen, std::memory_order_relaxed);
        const float target = isOpen ? 1.0f : floorGain;
        const float k = target > g ? gOpen : gClose;
        g = k * g + (1.f - k) * target;
        return x * g;
    }
};

// Zero-latency feed-forward soft-knee vocal compressor (Giannoulis/Massberg/Reiss)
// Keeps singing audible over car road noise & Spotify without adding 1 sample of latency!
struct VocalCompressor {
    bool enabled = true;
    float thrDb = -24.f;
    float ratio = 3.0f;
    float kneeDb = 8.0f;
    float makeupDb = 4.5f;
    float aA = 0.f, aR = 0.f;
    float gs = 0.f; // smoothed gain reduction (<= 0 dB)

    void prepare(double fs) {
        aA = coefForMs(3.0, fs);
        aR = coefForMs(150.0, fs);
        gs = 0.f;
    }

    inline float process(float x) {
        if (!enabled) return x;
        const float xdb = 20.f * std::log10(std::fabs(x) + 1e-6f);
        const float over = xdb - thrDb;
        const float invR = 1.f / std::max(1.f, ratio) - 1.f;
        float gc;
        if (2.f * over < -kneeDb) {
            gc = 0.f;
        } else if (2.f * over > kneeDb) {
            gc = invR * over;
        } else {
            const float u = over + 0.5f * kneeDb;
            gc = invR * (u * u) / (2.f * kneeDb);
        }
        gs = (gc < gs) ? (aA * gs + (1.f - aA) * gc) : (aR * gs + (1.f - aR) * gc);
        return x * std::exp2((gs + makeupDb) * 0.16609640f);
    }
};

struct Comb {
    std::vector<float> buf;
    int idx = 0;
    float fb = 0.84f, damp = 0.25f, lp = 0.f;
    void clear() { std::fill(buf.begin(), buf.end(), 0.f); idx = 0; lp = 0.f; }
    inline float process(float x) {
        const float y = buf[idx];
        lp = y * (1.f - damp) + lp * damp;
        buf[idx] = x + lp * fb;
        if (++idx >= int(buf.size())) idx = 0;
        return y;
    }
};

struct Allpass {
    std::vector<float> buf;
    int idx = 0;
    void clear() { std::fill(buf.begin(), buf.end(), 0.f); idx = 0; }
    inline float process(float x) {
        const float b = buf[idx];
        const float y = -x + b;
        buf[idx] = x + b * 0.5f;
        if (++idx >= int(buf.size())) idx = 0;
        return y;
    }
};

// Parallel mono Freeverb + variable-delay slapback echo (0 samples dry latency!)
struct Reverb {
    Comb c[8];
    Allpass ap[4];
    std::vector<float> pre;
    std::vector<float> slap; // 300 ms ring buffer for variable slapback (25..280 ms)
    int preIdx = 0;
    int slapWriteIdx = 0;
    int slapDelaySamples = 4560; // default 95 ms @ 48 kHz
    Biquad hp, lp, slapLp;
    float wet = dbToLin(-14.0);
    float slapWet = 0.f;
    float slapFb = 0.18f;
    float revReturn = 0.f, slapReturn = 0.f, rampStep = 0.f;
    double fs_ = 48000.0;

    void prepare(double fs, double room = 0.5, double damp = 0.35, double preDelayMs = 15.0) {
        fs_ = (fs > 0.0) ? fs : 48000.0;
        rampStep = float(1.0 / (0.015 * fs_));
        revReturn = slapReturn = 0.f;
        const int cl[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        const int al[4] = {556, 441, 341, 225};
        for (int i = 0; i < 8; ++i) {
            c[i].buf.assign(std::max<size_t>(16, size_t(cl[i] * fs_ / 44100.0)), 0.f);
            c[i].fb = float(0.70 + 0.28 * room);
            c[i].damp = float(damp);
            c[i].idx = 0;
            c[i].lp = 0.f;
        }
        for (int i = 0; i < 4; ++i) {
            ap[i].buf.assign(std::max<size_t>(16, size_t(al[i] * fs_ / 44100.0)), 0.f);
            ap[i].idx = 0;
        }
        pre.assign(std::max<size_t>(1, size_t(preDelayMs * 1e-3 * fs_)), 0.f);
        slap.assign(std::max<size_t>(64, size_t(0.30 * fs_)), 0.f);
        preIdx = 0;
        slapWriteIdx = 0;
        setSlapDelayMs(95.0f);
        hp.highpass(fs_, 200.0);
        lp.lowpass(fs_, 6000.0);
        slapLp.lowpass(fs_, 3500.0);
    }

    void setRoom(float room) {
        float fb = float(0.70 + 0.28 * std::clamp(room, 0.f, 0.95f));
        for (auto& cb : c) cb.fb = fb;
    }

    void setSlapDelayMs(float ms) {
        int cap = int(slap.size());
        if (cap < 32) return;
        slapDelaySamples = std::clamp(int(std::lround(ms * 1e-3 * fs_)), 16, cap - 2);
    }

    void clearReverb() {
        for (auto& cb : c) cb.clear();
        for (auto& a : ap) a.clear();
        std::fill(pre.begin(), pre.end(), 0.f);
        hp.reset(); lp.reset();
        revReturn = 0.f;
    }

    void clearSlap() {
        std::fill(slap.begin(), slap.end(), 0.f);
        slapLp.reset();
        slapReturn = 0.f;
    }

    void clear() { clearReverb(); clearSlap(); }

    inline float process(float x) {
        float out = 0.f;
        if (wet > 0.002f) {
            const float d = pre[preIdx];
            pre[preIdx] = x;
            if (++preIdx >= int(pre.size())) preIdx = 0;
            const float in = lp.process(hp.process(d)) * 0.015f;
            float s = 0.f;
            for (auto& cb : c) s += cb.process(in);
            for (auto& a : ap) s = a.process(s);
            revReturn = std::min(1.f, revReturn + rampStep);
            out += s * wet * revReturn;
        }
        if (slapWet > 0.002f && !slap.empty()) {
            const int cap = int(slap.size());
            int rIdx = slapWriteIdx - slapDelaySamples;
            if (rIdx < 0) rIdx += cap;
            const float sd = slap[rIdx];
            slap[slapWriteIdx] = slapLp.process(x + sd * slapFb);
            if (++slapWriteIdx >= cap) slapWriteIdx = 0;
            slapReturn = std::min(1.f, slapReturn + rampStep);
            out += sd * slapWet * slapReturn;
        }
        return out;
    }
};

// Fast linear-ratio crest-factor + RMS runaway howl guard (no per-sample log10f!)
struct HowlGuard {
    float rmsCoef = 0.f, slowCoef = 0.f, pkRel = 0.f;
    float ms2 = 0.f, slow2 = 0.f, pk = 0.f;
    float rmsFloorLin = dbToLin(-22.0);
    float runFloorLin = dbToLin(-8.0);
    float duckLin = dbToLin(-9.0);
    float cfRatioNormal = dbToLin(4.0);      // 10^(4.0/20) = 1.585
    float cfRatioMusic = dbToLin(3.3);       // 10^(3.3/20) = 1.462 (pure mathematical feedback sine only, never 2-mic harmonies!)
    int susHowl = 0, susRun = 0;
    int howlN = 0, runN = 0, cfRunN = 0;
    std::atomic<bool> howling{false};
    bool enabled = true;
    bool musicFriendly = false;
    std::atomic<bool> muteLatched{false};
    float duck = 1.f, duckTarget = 1.f, duckCoef = 0.f;

    void prepare(double fs) {
        rmsCoef = coefForMs(10.0, fs);
        slowCoef = coefForMs(2000.0, fs);
        pkRel = coefForMs(50.0, fs);
        howlN = int(0.35 * fs);
        runN = int(0.35 * fs);
        cfRunN = int(0.75 * fs);
        duckCoef = coefForMs(20.0, fs);
        ms2 = slow2 = pk = 0.f;
        susHowl = susRun = 0;
        howling.store(false, std::memory_order_relaxed);
        duck = 1.f;
        muteLatched.store(false, std::memory_order_relaxed); // a latched mute never survives a stream reopen
    }

    inline float process(float x) {
        if (!enabled) {
            howling.store(false, std::memory_order_relaxed);
            return muteLatched.load(std::memory_order_relaxed) ? 0.f : x;
        }
        const float x2 = x * x;
        ms2 = rmsCoef * ms2 + (1.f - rmsCoef) * x2;
        slow2 = slowCoef * slow2 + (1.f - slowCoef) * x2;
        const float a = std::fabs(x);
        pk = (a > pk) ? a : (pk * pkRel);
        const float rms = std::sqrt(ms2) + 1e-9f;
        const float cfRatio = musicFriendly ? cfRatioMusic : cfRatioNormal;
        const bool tonal = (pk < rms * cfRatio) && (rms > rmsFloorLin);
        susHowl = tonal ? std::min(susHowl, cfRunN) + 1 : 0;
        const bool jump = (ms2 > 15.85f * slow2) && (rms > runFloorLin);
        susRun = jump ? std::min(susRun, 2 * runN) + 1 : 0;
        howling.store(susHowl > howlN, std::memory_order_relaxed);
        if ((!musicFriendly && (susRun > runN || susHowl > cfRunN)) || (musicFriendly && susRun > runN * 2)) {
            muteLatched.store(true, std::memory_order_relaxed);
        }
        duckTarget = muteLatched.load(std::memory_order_relaxed) ? 0.f : (susHowl > howlN ? duckLin : 1.f);
        duck = duckCoef * duck + (1.f - duckCoef) * duckTarget;
        return x * duck;
    }

    void reset() {
        muteLatched.store(false, std::memory_order_relaxed);
        susHowl = susRun = 0;
        howling.store(false, std::memory_order_relaxed);
    }
};

struct Limiter {
    float thr = dbToLin(-3.0), ceiling = dbToLin(-1.0), env = 0.f, rel = 0.f;
    void prepare(double fs) { rel = coefForMs(80.0, fs); env = 0.f; }
    inline float process(float x) {
        const float a = std::fabs(x);
        env = (a > env) ? a : (env * rel);
        const float g = (env > thr) ? (thr / env) : 1.f;
        return ceiling * std::tanh((x * g) / ceiling);
    }
};

// ---------------------------------------------------------------------------------------------
// Anti-feedback SSB frequency shifter (Niemitalo 4+4 Hilbert all-pass pair). 0 samples of block
// latency: only frequency-dependent dispersion (<=0.3 ms above 1 kHz, ~1.4 ms at 200 Hz).
// ---------------------------------------------------------------------------------------------

// y = a2*(x + y[n-2]) - x[n-2]  ==  (a2 - z^-2) / (1 - a2 z^-2)
struct AP2 {
    float a2 = 0.f, x1 = 0.f, x2 = 0.f, y1 = 0.f, y2 = 0.f;
    inline float process(float x) {
        const float y = a2 * (x + y2) - x2;
        x2 = x1; x1 = x; y2 = y1; y1 = y;
        return y;
    }
    void reset() { x1 = x2 = y1 = y2 = 0.f; }
};

// 90 +/- 0.7 deg from 50 Hz..20 kHz at both 48 and 96 kHz (verified numerically)
struct HilbertPair {
    AP2 a[4], b[4];
    float aZ1 = 0.f;
    void init() {
        static constexpr double ka[4] = {0.6923878, 0.9360654322959, 0.9882295226860, 0.9987488452737};
        static constexpr double kb[4] = {0.4021921162426, 0.8561710882420, 0.9722909545651, 0.9952884791278};
        for (int i = 0; i < 4; ++i) {
            a[i].a2 = float(ka[i] * ka[i]); a[i].reset();
            b[i].a2 = float(kb[i] * kb[i]); b[i].reset();
        }
        aZ1 = 0.f;
    }
    void reset() { for (auto& s : a) s.reset(); for (auto& s : b) s.reset(); aZ1 = 0.f; }
    // I = in-phase, Q = I lagged by 90 deg  =>  I*cos - Q*sin shifts UP
    inline void process(float x, float& I, float& Q) {
        float u = x; for (auto& s : a) u = s.process(u);
        float v = x; for (auto& s : b) v = s.process(v);
        Q = aZ1; aZ1 = u; // path A + 1-sample delay
        I = v;
    }
};

struct QuadOsc { // drift-free complex phasor
    double c = 1.0, s = 0.0, dc = 1.0, ds = 0.0;
    int n = 0;
    void setHz(double hz, double fs) { const double w = 2.0 * kPi * hz / fs; dc = std::cos(w); ds = std::sin(w); }
    inline void step() {
        const double c2 = c * dc - s * ds;
        s = s * dc + c * ds;
        c = c2;
        if (++n >= 2048) { n = 0; const double g = 1.0 / std::sqrt(c * c + s * s); c *= g; s *= g; }
    }
};

// mode 0 = OFF, 1 = Full band, 2 = Split (only content above splitHz (1.1 kHz) is shifted; vocal F0 untouched).
// Split uses a Linkwitz-Riley 4 crossover (LP+HP sums flat when unshifted).
// 15 ms click-free crossfade on every toggle; Full<->Split switches fade out, swap, fade in.
struct FeedbackShifter {
    HilbertPair hil;
    QuadOsc osc;
    Biquad lp1, lp2, hp1, hp2;
    int mode = 0;    // active processing mode
    int reqMode = 0; // requested mode
    // 1.1 kHz split: above sung F0s / male 2nd harmonics (no 4 Hz LR4 crossover beating on held
    // notes, which nulled a 400 Hz note by 27 dB at the old 400 Hz split), and right where car
    // tweeter feedback clusters (1-4 kHz).
    double fs_ = 48000.0, shiftHz_ = 4.0, splitHz_ = 1100.0;
    float mix = 0.f, mixTgt = 0.f, mixCoef = 0.f;

    void prepare(double fs) {
        fs_ = (fs > 0.0) ? fs : 48000.0;
        hil.init();
        osc = QuadOsc{};
        osc.setHz(shiftHz_, fs_);
        setSplitHz(splitHz_);
        mixCoef = coefForMs(15.0, fs_);
        mix = mixTgt = 0.f;
        mode = 0;
    }
    void setSplitHz(double f) {
        splitHz_ = f;
        lp1.lowpass(fs_, f); lp2.lowpass(fs_, f);
        hp1.highpass(fs_, f); hp2.highpass(fs_, f);
    }
    void resetState() { hil.reset(); lp1.reset(); lp2.reset(); hp1.reset(); hp2.reset(); }
    // Audio thread (syncParams). Phase-continuous on shift changes.
    void set(int m, double shiftHz) {
        reqMode = std::clamp(m, 0, 2);
        shiftHz_ = std::clamp(shiftHz, 0.5, 12.0);
        osc.setHz(shiftHz_, fs_);
    }
    inline float process(float x) {
        if (reqMode == mode) {
            // Re-assert the target: a request that was reverted mid fade-out (e.g. Split -> OFF ->
            // Split within 50 ms) must fade back in instead of staying silently stuck at mix = 0.
            mixTgt = (mode == 0) ? 0.f : 1.f;
        } else {
            if (mode == 0) {           // OFF -> on: start from clean state at mix ~ 0
                resetState();
                mode = reqMode;
                mixTgt = 1.f;
            } else {                   // on -> OFF, or Full <-> Split: fade out first
                mixTgt = 0.f;
                if (mix < 1e-3f) {
                    mode = reqMode;
                    if (mode != 0) { resetState(); mixTgt = 1.f; }
                    else mix = 0.f;
                }
            }
        }
        if (mode == 0) return x;
        mix = mixCoef * mix + (1.f - mixCoef) * mixTgt;
        float src = x, lo = 0.f;
        if (mode == 2) {
            lo = lp2.process(lp1.process(x));
            src = hp2.process(hp1.process(x));
        }
        float I, Q;
        hil.process(src, I, Q);
        float sh = I * float(osc.c) - Q * float(osc.s);
        osc.step();
        if (mode == 2) sh += lo;
        return x + mix * (sh - x);
    }
};

// ---------------------------------------------------------------------------------------------
// Automatic multi-notch feedback suppressor, audio side: 11 peaking biquads (slots 0..2 static,
// 3..10 dynamic) driven by NotchCmd from AfsDetector. 0 samples latency. Gains ramp every 32
// samples (attack 240 dB/s, release 2 dB/s, 100 dB/s after resetNotches()).
// ---------------------------------------------------------------------------------------------
struct NotchBank {
    static constexpr int kN = NotchCmd::kN;
    static constexpr int kRampBlock = 32;
    struct Slot {
        float hz = 0.f, q = 30.f, curDb = 0.f, tgtDb = 0.f;
        double cw = 1.0, sw = 0.0;
        Biquad bq;
        bool live = false, fast = false, dirty = false;
    } s[kN];
    double fs_ = 48000.0;
    uint32_t seen_ = 0, seenFlush_ = 0;
    bool force_ = true;
    int liveCount = 0, rampCtr = 0;
    float atkStep = 0.f, relStep = 0.f, fastStep = 0.f;
    float mix = 1.f, mixTgt = 1.f, mixCoef = 0.f;

    void prepare(double fs) {
        fs_ = (fs > 0.0) ? fs : 48000.0;
        for (auto& n : s) n = Slot{};
        force_ = true;
        liveCount = 0;
        rampCtr = 0;
        const float blocksPerSec = float(fs_ / kRampBlock);
        atkStep = 240.f / blocksPerSec;
        relStep = 2.f / blocksPerSec;
        fastStep = 100.f / blocksPerSec; // flush: a maxed -20 dB notch is gone in 0.2 s
        mixCoef = coefForMs(15.0, fs_);
        mix = mixTgt;
    }

    void setEnabled(bool on) {
        mixTgt = on ? 1.f : 0.f;
        if (liveCount == 0) mix = mixTgt; // nothing audible to fade
    }

    // Audio thread, once per callback. Cheap when nothing changed (one acquire load).
    void poll(const NotchCmd& c) {
        const uint32_t sq = c.seq.load(std::memory_order_acquire);
        if (!force_ && sq == seen_) return;
        force_ = false;
        seen_ = sq;
        const uint32_t fl = c.flushSeq.load(std::memory_order_relaxed);
        const bool flush = (fl != seenFlush_);
        seenFlush_ = fl;
        for (int i = 0; i < kN; ++i) {
            Slot& n = s[i];
            const float hz = c.hz[i].load(std::memory_order_relaxed);
            const float tgt = c.tgtDb[i].load(std::memory_order_relaxed);
            const float q = std::clamp(c.q[i].load(std::memory_order_relaxed), 1.f, 60.f);
            if (hz > 20.f && hz < fs_ * 0.45 && tgt < -0.01f) {
                if (!n.live || std::fabs(hz - n.hz) > 0.5f) {
                    if (!n.live || std::fabs(hz - n.hz) > n.hz * 0.06f) { n.bq.reset(); n.curDb = 0.f; }
                    n.hz = hz;
                    const double w = 2.0 * kPi * hz / fs_;
                    n.cw = std::cos(w);
                    n.sw = std::sin(w);
                    n.live = true;
                    n.dirty = true;
                }
                n.tgtDb = std::max(tgt, -30.f);
                n.fast = false;
            } else {
                n.tgtDb = 0.f;
                if (flush) n.fast = true;
            }
            if (q != n.q) { n.q = q; n.dirty = true; }
        }
    }

    inline void ramp() {
        int live = 0;
        for (auto& n : s) {
            if (!n.live) continue;
            const float d = n.tgtDb - n.curDb;
            if (std::fabs(d) > 0.01f) {
                n.curDb += (d < 0.f) ? std::max(d, -atkStep) : std::min(d, n.fast ? fastStep : relStep);
                n.dirty = true;
            }
            if (n.tgtDb == 0.f && n.curDb > -0.05f) {
                n.live = false; n.hz = 0.f; n.curDb = 0.f; n.fast = false; n.bq.reset();
                continue;
            }
            if (n.dirty) {
                n.dirty = false;
                const double A = std::pow(10.0, n.curDb / 40.0);
                const double al = n.sw / (2.0 * n.q);
                n.bq.set(1.0 + al * A, -2.0 * n.cw, 1.0 - al * A, 1.0 + al / A, -2.0 * n.cw, 1.0 - al / A);
            }
            ++live;
        }
        liveCount = live;
    }

    inline float process(float x) {
        if (--rampCtr <= 0) { rampCtr = kRampBlock; ramp(); }
        if (liveCount == 0) return x;
        mix = mixCoef * mix + (1.f - mixCoef) * mixTgt;
        float y = x;
        for (auto& n : s) if (n.live) y = n.bq.process(y);
        return x + mix * (y - x);
    }
};

struct VocalParams {
    std::atomic<bool> enabled{false};
    std::atomic<bool> bypassDsp{false};
    std::atomic<bool> panicPending{false};     // consumed safely on audio thread!
    std::atomic<bool> resetHowlPending{false}; // consumed safely on audio thread!
    std::atomic<float> micGainDb{6.0f};
    std::atomic<float> masterGainDb{0.0f};
    std::atomic<float> dryGainDb{0.0f};      // -6 dB in Echo Mask preset
    std::atomic<float> reverbWet{0.18f};
    std::atomic<float> reverbRoom{0.50f};
    std::atomic<float> slapbackWet{0.0f};
    std::atomic<float> slapDelayMs{95.0f};
    std::atomic<float> slapFeedback{0.18f};
    std::atomic<float> hpfHz{120.0f};
    std::atomic<float> gateThrDb{-40.0f};
    std::atomic<bool> gateEnabled{true};
    std::atomic<float> eqPresDb{4.0f};
    std::atomic<float> eqAirDb{2.0f};
    std::atomic<bool> compEnabled{true};
    std::atomic<float> compThrDb{-24.0f};
    std::atomic<float> compRatio{3.0f};
    std::atomic<float> compMakeupDb{5.0f};
    std::atomic<bool> musicFriendly{true};
    std::atomic<bool> howlGuardOn{true};
    // ---- Anti-feedback (car cabin, 0-latency) ----
    std::atomic<int> freqShiftMode{2};        // 0=OFF, 1=Full band, 2=Split (>1.1 kHz only)
    std::atomic<float> freqShiftHz{4.0f};     // 0.5 .. 12 Hz
    std::atomic<bool> afsEnabled{true};       // automatic dynamic notch bank
    std::atomic<bool> cabinLpfOn{true};       // tweeter-to-mic howl LPF
    std::atomic<float> cabinLpfHz{7000.0f};
    std::atomic<bool> polarityInvert{false};  // x(-1) on input, ramped (click-free)
    // ---- Optional secondary USB mic & stereo output pan ----
    std::atomic<bool> mic2Enabled{true};
    std::atomic<float> mic2GainDb{0.0f};
    std::atomic<float> outputPan{0.0f};       // -1 = Left, 0 = Center, +1 = Right
    std::atomic<uint32_t> dirtySeq{1};
};

struct VocalChain {
    DcBlocker dc, dc2;
    Biquad hpf, hpf2, eqLow, eqPres, eqAir, cabinLpf;
    NotchBank notch;
    FeedbackShifter shifter;
    AfsDetector afs; // owns the tap ring + NotchCmd; thread started/stopped by the engine (jni_bridge)
    NoiseGate gate, gate2;
    VocalCompressor comp;
    Reverb rev;
    HowlGuard howl;
    Limiter limiter;

    double fs_ = 48000.0;
    uint32_t appliedSeq_ = 0;
    float inGainCur_ = 1.f, inGainTgt_ = 1.f;
    float inGain2Cur_ = 1.f, inGain2Tgt_ = 1.f;
    float masterCur_ = 0.f, masterTgt_ = 0.f;
    float dryGain_ = 1.f;
    float smoothCoef_ = 0.999f;
    bool bypassDsp_ = false;
    float dspReturn_ = 1.f;
    bool hpf4_ = false;
    bool cabinLpfOn_ = false;
    bool afsOn_ = false;
    bool wasEnabled_ = false;

    double sampleRate() const { return fs_; }

    void prepare(double fs) {
        fs_ = (fs > 0.0) ? fs : 48000.0;
        dc.reset();
        dc2.reset();
        hpf.highpass(fs_, 120.0);
        hpf2.highpass(fs_, 120.0);
        hpf2.reset();
        cabinLpf.lowpass(fs_, 7000.0);
        cabinLpf.reset();
        notch.prepare(fs_);
        shifter.prepare(fs_);
        eqLow.peaking(fs_, 250.0, -3.0, 1.0);
        eqPres.peaking(fs_, 3200.0, 4.0, 0.9);
        eqAir.highShelf(fs_, 10000.0, 2.0);
        gate.prepare(fs_);
        gate2.prepare(fs_);
        comp.prepare(fs_);
        rev.prepare(fs_);
        howl.prepare(fs_);
        limiter.prepare(fs_);
        smoothCoef_ = coefForMs(15.0, fs_);
        appliedSeq_ = 0;
        wasEnabled_ = false;
        inGainCur_ = inGainTgt_ = 1.f;
        inGain2Cur_ = inGain2Tgt_ = 1.f;
        bypassDsp_ = false;
        dspReturn_ = 1.f;
    }

    void syncParams(VocalParams& p) {
        // Thread-safe panic & reset consumption on audio thread (no UI-thread race!)
        if (p.panicPending.exchange(false, std::memory_order_acquire)) {
            howl.muteLatched.store(true, std::memory_order_relaxed);
            howl.duck = 0.f;
            rev.clear();
            masterCur_ = 0.f;
        }
        if (p.resetHowlPending.exchange(false, std::memory_order_acquire)) {
            howl.reset();
            howl.duck = 1.f;
        }
        const bool on = p.enabled.load(std::memory_order_relaxed);
        if (on && !wasEnabled_) {
            // Clear stale reverb/slapback delay lines (and idle filter ring-out) when transitioning OFF -> ON.
            rev.clear();
            if (masterCur_ < 1e-4f) {
                dc.reset();
                dc2.reset();
                gate.resetState();
                gate2.resetState();
                hpf.reset();
                hpf2.reset();
                eqLow.reset();
                eqPres.reset();
                eqAir.reset();
                cabinLpf.reset();
                shifter.resetState();
            }
        }
        wasEnabled_ = on;
        // Polarity flip folded into the smoothed input gain: ramps through 0 in ~15 ms (no click, 0 CPU)
        const float pol = p.polarityInvert.load(std::memory_order_relaxed) ? -1.f : 1.f;
        inGainTgt_ = dbToLin(p.micGainDb.load(std::memory_order_relaxed)) * pol;
        inGain2Tgt_ = p.mic2Enabled.load(std::memory_order_relaxed)
            ? (dbToLin(p.mic2GainDb.load(std::memory_order_relaxed)) * pol) : 0.f;
        masterTgt_ = on ? dbToLin(p.masterGainDb.load(std::memory_order_relaxed)) : 0.f;
        dryGain_ = dbToLin(p.dryGainDb.load(std::memory_order_relaxed));
        const bool bypass = p.bypassDsp.load(std::memory_order_relaxed);
        if (bypassDsp_ && !bypass) {
            // The entire filtered path was frozen, including the dry filters and shifter.
            clearSignalPath();
            dspReturn_ = 0.f;
        }
        bypassDsp_ = bypass;

        const uint32_t seq = p.dirtySeq.load(std::memory_order_acquire);
        if (seq != appliedSeq_) {
            appliedSeq_ = seq;
            const bool mf = p.musicFriendly.load(std::memory_order_relaxed);
            const float hpfFreq = std::max(p.hpfHz.load(std::memory_order_relaxed), mf ? 120.f : 60.f);
            if (mf) {
                // 4th-order Butterworth (24 dB/oct) vs car sub bass & handheld proximity boom
                if (!hpf4_) hpf2.reset();
                hpf.highpass(fs_, hpfFreq, 0.54119610);
                hpf2.highpass(fs_, hpfFreq, 1.30656296);
            } else {
                hpf.highpass(fs_, hpfFreq);
            }
            hpf4_ = mf;

            const bool lpfOn = p.cabinLpfOn.load(std::memory_order_relaxed);
            if (lpfOn) {
                if (!cabinLpfOn_) cabinLpf.reset();
                const float lpHz = std::clamp(p.cabinLpfHz.load(std::memory_order_relaxed), 2000.f, 18000.f);
                cabinLpf.lowpass(fs_, lpHz);
            }
            cabinLpfOn_ = lpfOn;

            shifter.set(p.freqShiftMode.load(std::memory_order_relaxed),
                        p.freqShiftHz.load(std::memory_order_relaxed));
            afsOn_ = p.afsEnabled.load(std::memory_order_relaxed);
            notch.setEnabled(afsOn_);
            eqPres.peaking(fs_, 3200.0, p.eqPresDb.load(std::memory_order_relaxed), 0.9);
            eqAir.highShelf(fs_, 10000.0, p.eqAirDb.load(std::memory_order_relaxed));
            const bool gateEn = p.gateEnabled.load(std::memory_order_relaxed);
            const float gateEffThr = p.gateThrDb.load(std::memory_order_relaxed) + (mf ? 4.f : 0.f);
            gate.enabled = gateEn;
            gate.musicReject = mf;
            gate.setThresholdDb(gateEffThr);
            gate2.enabled = gateEn;
            gate2.musicReject = mf;
            gate2.setThresholdDb(gateEffThr);

            comp.enabled = p.compEnabled.load(std::memory_order_relaxed);
            comp.thrDb = p.compThrDb.load(std::memory_order_relaxed);
            comp.ratio = p.compRatio.load(std::memory_order_relaxed);
            comp.makeupDb = p.compMakeupDb.load(std::memory_order_relaxed);

            const float rw = p.reverbWet.load(std::memory_order_relaxed);
            const float sw = p.slapbackWet.load(std::memory_order_relaxed);
            if (rw * 0.5f > 0.002f && rev.wet <= 0.002f) rev.clearReverb();
            if (sw > 0.002f && rev.slapWet <= 0.002f) rev.clearSlap();
            rev.wet = rw * 0.5f;
            rev.setRoom(p.reverbRoom.load(std::memory_order_relaxed));
            rev.slapWet = sw;
            rev.setSlapDelayMs(p.slapDelayMs.load(std::memory_order_relaxed));
            rev.slapFb = std::clamp(p.slapFeedback.load(std::memory_order_relaxed), 0.f, 0.55f);

            howl.enabled = p.howlGuardOn.load(std::memory_order_relaxed);
            howl.musicFriendly = mf;
        }
        notch.poll(afs.cmd);
    }

    void resetHowl() { howl.reset(); }
    bool isMuted() const { return howl.muteLatched.load(std::memory_order_relaxed); }
    bool isHowling() const { return howl.howling.load(std::memory_order_relaxed); }
    bool isGateOpen() const { return gate.open.load(std::memory_order_relaxed); }
    bool isGate2Open() const { return gate2.open.load(std::memory_order_relaxed); }

    void clearSignalPath() {
        dc.reset();
        dc2.reset();
        gate.resetState();
        gate2.resetState();
        hpf.reset();
        hpf2.reset();
        eqLow.reset();
        eqPres.reset();
        eqAir.reset();
        cabinLpf.reset();
        shifter.resetState();
        rev.clear();
        comp.gs = 0.f;
        for (auto& n : notch.s) n.bq.reset();
    }

    void resetFiltersAfterNonFinite() {
        clearSignalPath();
        limiter.env = 0.f;
        howl.ms2 = howl.slow2 = howl.pk = 0.f;
    }

    inline float process(float x) {
        if (!std::isfinite(x)) x = 0.f;
        inGainCur_ = smoothCoef_ * inGainCur_ + (1.f - smoothCoef_) * inGainTgt_;
        masterCur_ = smoothCoef_ * masterCur_ + (1.f - smoothCoef_) * masterTgt_;
        if (masterCur_ < 1e-6f && masterTgt_ == 0.f) return 0.f;

        float out;
        if (bypassDsp_) {
            out = limiter.process(howl.process(x * inGainCur_) * masterCur_);
        } else {
            float h = hpf.process(dc.process(x * inGainCur_));
            if (hpf4_) h = hpf2.process(h);
            if (afsOn_) afs.tap.push(h);  // post-HPF, pre-notch analysis tap
            h = notch.process(h);
            float d = gate.process(h);
            d = eqAir.process(eqPres.process(eqLow.process(d)));
            if (cabinLpfOn_) d = cabinLpf.process(d);
            d = comp.process(d);
            float y = d * dryGain_ + rev.process(d);
            y = shifter.process(y);
            if (dspReturn_ < 1.f) {
                dspReturn_ = std::min(1.f, dspReturn_ + rev.rampStep);
                y = dspReturn_ * y + (1.f - dspReturn_) * x * inGainCur_;
            }
            out = limiter.process(howl.process(y) * masterCur_);
        }
        if (!std::isfinite(out)) {
            resetFiltersAfterNonFinite();
            return 0.f;
        }
        return out;
    }

    /**
     * Dual USB Mic path: each mic runs its own DC blocker, smoothed gain, and independent NoiseGate
     * BEFORE summing into the shared downstream chain (HPF/AFS/EQ/Compressor/Reverb/Shifter/HowlGuard),
     * so an idle 2nd mic stays muted and adds zero cabin bleed or feedback loop gain.
     */
    inline float processDual(float x1, float x2) {
        x1 = std::isfinite(x1) ? std::clamp(x1, -4.f, 4.f) : 0.f;
        x2 = std::isfinite(x2) ? std::clamp(x2, -4.f, 4.f) : 0.f;
        inGainCur_ = smoothCoef_ * inGainCur_ + (1.f - smoothCoef_) * inGainTgt_;
        inGain2Cur_ = smoothCoef_ * inGain2Cur_ + (1.f - smoothCoef_) * inGain2Tgt_;
        masterCur_ = smoothCoef_ * masterCur_ + (1.f - smoothCoef_) * masterTgt_;
        if (masterCur_ < 1e-6f && masterTgt_ == 0.f) return 0.f;

        float out;
        if (bypassDsp_) {
            const float sum = x1 * inGainCur_ + x2 * inGain2Cur_;
            out = limiter.process(howl.process(sum) * masterCur_);
        } else {
            const float m1 = gate.process(dc.process(x1) * inGainCur_);
            const float m2 = gate2.process(dc2.process(x2) * inGain2Cur_);
            float h = hpf.process(m1 + m2);
            if (hpf4_) h = hpf2.process(h);
            if (afsOn_) afs.tap.push(h);  // post-HPF, pre-notch analysis tap
            h = notch.process(h);
            float d = eqAir.process(eqPres.process(eqLow.process(h)));
            if (cabinLpfOn_) d = cabinLpf.process(d);
            d = comp.process(d);
            float y = d * dryGain_ + rev.process(d);
            y = shifter.process(y);
            if (dspReturn_ < 1.f) {
                dspReturn_ = std::min(1.f, dspReturn_ + rev.rampStep);
                y = dspReturn_ * y + (1.f - dspReturn_) * (x1 * inGainCur_ + x2 * inGain2Cur_);
            }
            out = limiter.process(howl.process(y) * masterCur_);
        }
        if (!std::isfinite(out)) {
            resetFiltersAfterNonFinite();
            return 0.f;
        }
        return out;
    }
};

} // namespace vox
