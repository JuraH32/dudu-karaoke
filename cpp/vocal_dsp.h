#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <vector>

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

// Vocal-band sidechain noise gate (300-3500 Hz detector, full-band audio, -60 dB floor)
// Rejects Spotify bass/kick/hi-hats & car rumble so cabin music bleed never opens the gate!
struct NoiseGate {
    float openThr = dbToLin(-26.0);
    float closeThr = dbToLin(-32.0);
    float floorGain = dbToLin(-60.0);
    float atk = 0.f, rel = 0.f, gOpen = 0.f, gClose = 0.f;
    float env = 0.f, g = 0.f;
    int holdSamples = 0, holdLeft = 0;
    bool open = false;
    bool enabled = true;
    Biquad scHp, scLp;

    void prepare(double fs) {
        atk = coefForMs(2.0, fs);
        rel = coefForMs(70.0, fs);
        gOpen = coefForMs(4.0, fs);
        gClose = coefForMs(110.0, fs);
        holdSamples = int(0.16 * fs);
        scHp.highpass(fs, 300.0);
        scLp.lowpass(fs, 3500.0);
        env = 0.f;
        g = floorGain;
        holdLeft = 0;
        open = false;
    }

    void setThresholdDb(float db) {
        openThr = dbToLin(db);
        closeThr = dbToLin(db - 6.0);
    }

    inline float process(float x) {
        if (!enabled) { open = true; g = 1.f; return x; }
        // Band-limit detector ONLY (300-3500 Hz vocal formants) so kick/bass/hi-hats don't trigger gate!
        const float sc = scLp.process(scHp.process(x));
        const float a = std::fabs(sc);
        env = a > env ? (atk * env + (1.f - atk) * a) : (rel * env + (1.f - rel) * a);
        if (env > openThr) {
            open = true;
            holdLeft = holdSamples;
        } else if (env < closeThr) {
            if (holdLeft > 0) --holdLeft;
            else open = false;
        } else if (open) {
            holdLeft = holdSamples;
        }
        const float target = open ? 1.0f : floorGain;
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
    double fs_ = 48000.0;

    void prepare(double fs, double room = 0.5, double damp = 0.35, double preDelayMs = 15.0) {
        fs_ = (fs > 0.0) ? fs : 48000.0;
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

    void clear() {
        for (auto& cb : c) cb.clear();
        for (auto& a : ap) a.clear();
        std::fill(pre.begin(), pre.end(), 0.f);
        std::fill(slap.begin(), slap.end(), 0.f);
        hp.reset(); lp.reset(); slapLp.reset();
    }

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
            out += s * wet;
        }
        if (slapWet > 0.002f && !slap.empty()) {
            const int cap = int(slap.size());
            int rIdx = slapWriteIdx - slapDelaySamples;
            if (rIdx < 0) rIdx += cap;
            const float sd = slap[rIdx];
            slap[slapWriteIdx] = slapLp.process(x + sd * slapFb);
            if (++slapWriteIdx >= cap) slapWriteIdx = 0;
            out += sd * slapWet;
        }
        return out;
    }
};

// Fast linear-ratio crest-factor + RMS runaway howl guard (no per-sample log10f!)
struct HowlGuard {
    float rmsCoef = 0.f, slowCoef = 0.f, pkRel = 0.f;
    float ms2 = 0.f, slow2 = 0.f, pk = 0.f;
    float rmsFloorLin = dbToLin(-28.0);
    float runFloorLin = dbToLin(-12.0);
    float duckLin = dbToLin(-12.0);
    float cfRatioNormal = dbToLin(5.0);      // 10^(5/20) = 1.778
    float cfRatioMusic = dbToLin(4.2);       // 10^(4.2/20) = 1.622
    int susHowl = 0, susRun = 0;
    int howlN = 0, runN = 0, cfRunN = 0;
    bool howling = false;
    bool enabled = true;
    bool musicFriendly = false;
    std::atomic<bool> muteLatched{false};
    float duck = 1.f, duckTarget = 1.f, duckCoef = 0.f;

    void prepare(double fs) {
        rmsCoef = coefForMs(10.0, fs);
        slowCoef = coefForMs(2000.0, fs);
        pkRel = coefForMs(50.0, fs);
        howlN = int(0.15 * fs);
        runN = int(0.25 * fs);
        cfRunN = int(0.45 * fs);
        duckCoef = coefForMs(20.0, fs);
        ms2 = slow2 = pk = 0.f;
        susHowl = susRun = 0;
        howling = false;
        duck = 1.f;
    }

    inline float process(float x) {
        if (!enabled) {
            howling = false;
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
        susHowl = tonal ? (susHowl + 1) : 0;
        const bool jump = (ms2 > 15.85f * slow2) && (rms > runFloorLin);
        susRun = jump ? (susRun + 1) : 0;
        howling = (susHowl > howlN);
        if (susRun > runN || (!musicFriendly && susHowl > cfRunN) || (musicFriendly && susHowl > cfRunN * 2)) {
            muteLatched.store(true, std::memory_order_relaxed);
        }
        duckTarget = muteLatched.load(std::memory_order_relaxed) ? 0.f : (howling ? duckLin : 1.f);
        duck = duckCoef * duck + (1.f - duckCoef) * duckTarget;
        return x * duck;
    }

    void reset() {
        muteLatched.store(false, std::memory_order_relaxed);
        susHowl = susRun = 0;
        howling = false;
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
    std::atomic<uint32_t> dirtySeq{1};
};

struct VocalChain {
    DcBlocker dc;
    Biquad hpf, eqLow, eqPres, eqAir;
    NoiseGate gate;
    VocalCompressor comp;
    Reverb rev;
    HowlGuard howl;
    Limiter limiter;

    double fs_ = 48000.0;
    uint32_t appliedSeq_ = 0;
    float inGainCur_ = 1.f, inGainTgt_ = 1.f;
    float masterCur_ = 0.f, masterTgt_ = 0.f;
    float dryGain_ = 1.f;
    float smoothCoef_ = 0.999f;
    bool bypassDsp_ = false;
    bool reverbOn_ = true;

    void prepare(double fs) {
        fs_ = (fs > 0.0) ? fs : 48000.0;
        dc.reset();
        hpf.highpass(fs_, 120.0);
        eqLow.peaking(fs_, 250.0, -3.0, 1.0);
        eqPres.peaking(fs_, 3200.0, 4.0, 0.9);
        eqAir.highShelf(fs_, 10000.0, 2.0);
        gate.prepare(fs_);
        comp.prepare(fs_);
        rev.prepare(fs_);
        howl.prepare(fs_);
        limiter.prepare(fs_);
        smoothCoef_ = coefForMs(15.0, fs_);
        appliedSeq_ = 0;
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
        inGainTgt_ = dbToLin(p.micGainDb.load(std::memory_order_relaxed));
        masterTgt_ = on ? dbToLin(p.masterGainDb.load(std::memory_order_relaxed)) : 0.f;
        dryGain_ = dbToLin(p.dryGainDb.load(std::memory_order_relaxed));
        bypassDsp_ = p.bypassDsp.load(std::memory_order_relaxed);

        const uint32_t seq = p.dirtySeq.load(std::memory_order_acquire);
        if (seq != appliedSeq_) {
            appliedSeq_ = seq;
            const bool mf = p.musicFriendly.load(std::memory_order_relaxed);
            const float hpfFreq = std::max(p.hpfHz.load(std::memory_order_relaxed), mf ? 120.f : 60.f);
            hpf.highpass(fs_, hpfFreq);
            eqPres.peaking(fs_, 3200.0, p.eqPresDb.load(std::memory_order_relaxed), 0.9);
            eqAir.highShelf(fs_, 10000.0, p.eqAirDb.load(std::memory_order_relaxed));
            gate.enabled = p.gateEnabled.load(std::memory_order_relaxed);
            gate.setThresholdDb(p.gateThrDb.load(std::memory_order_relaxed) + (mf ? 4.f : 0.f));

            comp.enabled = p.compEnabled.load(std::memory_order_relaxed);
            comp.thrDb = p.compThrDb.load(std::memory_order_relaxed);
            comp.ratio = p.compRatio.load(std::memory_order_relaxed);
            comp.makeupDb = p.compMakeupDb.load(std::memory_order_relaxed);

            const float rw = p.reverbWet.load(std::memory_order_relaxed);
            const float sw = p.slapbackWet.load(std::memory_order_relaxed);
            const bool wantRev = (rw > 0.005f) || (sw > 0.005f);
            if (wantRev && !reverbOn_) rev.clear(); // prevent stale reverb tail burst
            reverbOn_ = wantRev;
            rev.wet = rw * 0.5f;
            rev.setRoom(p.reverbRoom.load(std::memory_order_relaxed));
            rev.slapWet = sw;
            rev.setSlapDelayMs(p.slapDelayMs.load(std::memory_order_relaxed));
            rev.slapFb = std::clamp(p.slapFeedback.load(std::memory_order_relaxed), 0.f, 0.55f);

            howl.enabled = p.howlGuardOn.load(std::memory_order_relaxed);
            howl.musicFriendly = mf;
        }
    }

    void resetHowl() { howl.reset(); }
    bool isMuted() const { return howl.muteLatched.load(std::memory_order_relaxed); }
    bool isHowling() const { return howl.howling; }
    bool isGateOpen() const { return gate.open; }

    inline float process(float x) {
        inGainCur_ = smoothCoef_ * inGainCur_ + (1.f - smoothCoef_) * inGainTgt_;
        masterCur_ = smoothCoef_ * masterCur_ + (1.f - smoothCoef_) * masterTgt_;
        if (masterCur_ < 1e-6f && masterTgt_ == 0.f) return 0.f;

        if (bypassDsp_) {
            return limiter.process(howl.process(x * inGainCur_) * masterCur_);
        }
        float d = gate.process(hpf.process(dc.process(x * inGainCur_)));
        d = eqAir.process(eqPres.process(eqLow.process(d)));
        d = comp.process(d);
        float y = d * dryGain_ + (reverbOn_ ? rev.process(d) : 0.f);
        return limiter.process(howl.process(y) * masterCur_);
    }
};

} // namespace vox
