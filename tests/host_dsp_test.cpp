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

    // 2. Min-Fill Servo + Crossfaded Catch-Up Skip stress test (+120 ppm clock drift + simulated 120 ms stall!)
    kl::SpscRing<float> ring(32768);
    kl::DriftResampler dr;
    const double fsOut = 48000.0;
    const double fsIn = 48000.0 * (1.0 + 120e-6);
    dr.reset(fsOut, fsOut, 48.0, 48.0); // 1 ms margin, 48-frame USB bursts!
    double inAccum = 0.0;
    std::vector<float> inChunk(8192), outChunk(192);
    for (int cb = 0; cb < 8000; ++cb) { // 32 seconds
        inAccum += 192.0 * (fsIn / fsOut);
        int nIn = int(inAccum);
        inAccum -= nIn;
        for (int i = 0; i < nIn; ++i) inChunk[i] = 0.25f * std::sin(float(cb * 192 + i) * 0.05f);
        ring.write(inChunk.data(), size_t(nIn));
        // Inject a huge 120 ms stall backlog at t=10s (cb=2500) and verify fast catch-up!
        if (cb == 2500) {
            std::vector<float> stall(5760, 0.01f);
            ring.write(stall.data(), stall.size());
        }
        dr.process(ring, outChunk.data(), 192, fsOut);
    }
    double lockedPpm = (dr.lastRatio - 1.0) * 1e6;
    std::printf("[Test 2] Min-Fill Servo + Stall Catch-Up: locked=%.1f ppm | fillEma=%.1f (margin=%.1f) | underruns=%lld | trims=%lld\n",
                lockedPpm, dr.fillEma, dr.margin, (long long)dr.underruns, (long long)dr.trims);
    assert(dr.underruns == 0);
    assert(dr.trims >= 1);          // Caught up from the 120 ms stall!
    assert(dr.fillEma < 120.0);     // Stayed super low latency (<2.5 ms)!

    // 2b. Regression test: huge startup backlog before first primed callback must NOT underrun!
    kl::SpscRing<float> ring2(32768);
    kl::DriftResampler dr2;
    dr2.reset(48000.0, 48000.0, 48.0, 48.0);
    std::vector<float> startupBacklog(4000, 0.1f);
    ring2.write(startupBacklog.data(), startupBacklog.size());
    bool okFirst = dr2.process(ring2, outChunk.data(), 192, 48000.0);
    std::printf("[Test 2b] Startup backlog prime: ok=%d underruns=%lld trims=%lld rem=%zu\n",
                okFirst, (long long)dr2.underruns, (long long)dr2.trims, ring2.availableToRead());
    assert(okFirst && dr2.underruns == 0 && dr2.trims == 0);

    // 3. ChannelMixer test (right-only mic + dual-mic wireless receiver)
    kl::ChannelMixer mixer;
    std::vector<float> stereoRightOnly(256 * 2, 0.f);
    std::vector<float> monoOut(256, 0.f);
    for (int i = 0; i < 256; ++i) stereoRightOnly[i * 2 + 1] = 0.5f * std::sin(float(i) * 0.1f);
    mixer.mixInterleavedFloat(stereoRightOnly.data(), 256, 2, 0 /*AUTO*/, monoOut.data());
    float pk = 0.f;
    for (float v : monoOut) pk = std::max(pk, std::fabs(v));
    std::printf("[Test 3] ChannelMixer AUTO on right-only stereo mic: peak=%.3f (expected ~0.500)\n", pk);
    assert(pk > 0.45f);

    // 4. VocalChain zero-latency compressor + howl guard + race-free panic test
    vox::VocalChain vc;
    vc.prepare(48000.0);
    vox::VocalParams vp;
    vp.enabled.store(true);
    vp.musicFriendly.store(false);
    vp.compEnabled.store(true);
    vp.dirtySeq.fetch_add(1);
    vc.syncParams(vp);

    for (int i = 0; i < 48000 * 2; ++i) {
        float x = 0.f;
        for (int h = 1; h <= 12; ++h) x += (0.04f / h) * std::sin(2.0f * float(vox::kPi) * 180.f * h * i / 48000.f);
        vc.process(x);
    }
    std::printf("[Test 4a] Voice-like 2s w/ 3:1 compressor: muted=%d howling=%d\n", vc.isMuted(), vc.isHowling());
    assert(!vc.isMuted());

    float maxOut = 0.f;
    for (int i = 0; i < 48000; ++i) {
        float x = 0.6f * std::sin(2.0f * float(vox::kPi) * 2500.f * i / 48000.f);
        maxOut = std::max(maxOut, std::fabs(vc.process(x)));
    }
    std::printf("[Test 4b] Feedback sine 1s: maxOut=%.3f (<=0.895) muted=%d\n", maxOut, vc.isMuted());
    assert(vc.isMuted());
    assert(maxOut <= 0.895f);

    // 4c. Thread-safe panicPending & resetHowlPending test
    vp.resetHowlPending.store(true);
    vc.syncParams(vp);
    assert(!vc.isMuted());
    vp.panicPending.store(true);
    vc.syncParams(vp);
    assert(vc.isMuted());
    vp.resetHowlPending.store(true);
    vc.syncParams(vp);
    assert(!vc.isMuted());

    std::printf("ALL R2 HOST C++ DSP TESTS PASSED!\n");
    return 0;
}
