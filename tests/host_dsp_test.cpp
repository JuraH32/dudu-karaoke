#include "../cpp/audio_common.h"
#include "../cpp/latency_dsp.h"
#include "../cpp/vocal_dsp.h"
#include <cassert>
#include <cmath>
#include <cstdio>

int main() {
    // 1. Digital & synthetic car-cabin deconvolution self-test
    auto st = lat::runDigitalSelfTest();
    std::printf("[Test 1] SelfTest passed=%d | digital=%.3f/%.0f | cabin FA=%.3fms (true %.3f) MAX=%.3fms | conf=%.2f | FFT=%.1fms\n",
                st.passed, st.digitalMeasuredSamples, st.digitalExpectedSamples,
                st.cabinMeasuredFaMs, st.cabinTrueMs, st.cabinMeasuredMaxMs,
                st.cabinConfidence, st.analysisMs);
    assert(st.passed);

    // 2. Clock drift resampler stress test: USB mic running +120 ppm fast vs 48 kHz DAC over 60 seconds
    kl::SpscRing<float> ring(16384);
    kl::DriftResampler dr;
    const double fsOut = 48000.0;
    const double fsIn = 48000.0 * (1.0 + 120e-6);
    dr.reset(fsOut, fsOut, 192.0); // Start with nominal 1.0 ratio, let PI lock onto +120 ppm!
    double inAccum = 0.0;
    std::vector<float> inChunk(512), outChunk(192);
    for (int cb = 0; cb < 15000; ++cb) { // 15000 * 4 ms = 60 seconds
        inAccum += 192.0 * (fsIn / fsOut);
        int nIn = int(inAccum);
        inAccum -= nIn;
        for (int i = 0; i < nIn; ++i) inChunk[i] = 0.25f * std::sin(float(cb * 192 + i) * 0.05f);
        ring.write(inChunk.data(), size_t(nIn));
        dr.process(ring, outChunk.data(), 192, fsOut);
    }
    double lockedPpm = (dr.lastRatio - 1.0) * 1e6;
    std::printf("[Test 2] DriftResampler 60s @ +120ppm: locked=%.1f ppm | fillEma=%.1f (target 192) | underruns=%lld | trims=%lld\n",
                lockedPpm, dr.fillEma, (long long)dr.underruns, (long long)dr.trims);
    assert(dr.underruns == 0);
    assert(dr.trims == 0);
    assert(std::fabs(lockedPpm - 120.0) < 15.0);
    assert(std::fabs(dr.fillEma - 192.0) < 15.0);

    // 3. VocalChain zero-latency howl guard vs voice-like signal test
    vox::VocalChain vc;
    vc.prepare(48000.0);
    vox::VocalParams vp;
    vp.enabled.store(true);
    vp.musicFriendly.store(false);
    vp.dirtySeq.fetch_add(1);
    vc.syncParams(vp);

    // 3a. Voice-like harmonic signal (20 harmonics) should NOT trigger howl mute
    for (int i = 0; i < 48000 * 2; ++i) {
        float x = 0.f;
        for (int h = 1; h <= 12; ++h) x += (0.04f / h) * std::sin(2.0f * float(vox::kPi) * 180.f * h * i / 48000.f);
        vc.process(x);
    }
    std::printf("[Test 3a] Voice-like 2s: muted=%d howling=%d\n", vc.isMuted(), vc.isHowling());
    assert(!vc.isMuted());

    // 3b. Pure sustained 2.5 kHz feedback tone MUST trigger howl mute
    float maxOut = 0.f;
    for (int i = 0; i < 48000; ++i) {
        float x = 0.6f * std::sin(2.0f * float(vox::kPi) * 2500.f * i / 48000.f);
        maxOut = std::max(maxOut, std::fabs(vc.process(x)));
    }
    std::printf("[Test 3b] Feedback sine 1s: maxOut=%.3f (<=0.891) muted=%d\n", maxOut, vc.isMuted());
    assert(vc.isMuted());
    assert(maxOut <= 0.895f);

    std::printf("ALL HOST C++ DSP TESTS PASSED!\n");
    return 0;
}
