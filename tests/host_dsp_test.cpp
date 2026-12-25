#include "../cpp/audio_common.h"
#include "../cpp/latency_dsp.h"
#include "../cpp/vocal_dsp.h"
#include "../cpp/engine_base.h"
#include "../cpp/vocal_remover.h"
#include <array>
#include <cassert>
#include <initializer_list>
#include <cmath>
#include <cstdio>
#include <chrono>
#include <memory>
#include <random>
#include <thread>
#include <vector>

// Hann-windowed DTFT magnitude (dB) of x at an arbitrary frequency (fine spectral probe).
static double dtftDb(const std::vector<float>& x, double f, double fs) {
    const size_t n = x.size();
    const double w = 2.0 * M_PI * f / fs;
    double re = 0.0, im = 0.0, sw = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const double win = 0.5 - 0.5 * std::cos(2.0 * M_PI * double(i) / double(n));
        re += win * x[i] * std::cos(w * double(i));
        im -= win * x[i] * std::sin(w * double(i));
        sw += win;
    }
    return 20.0 * std::log10(2.0 * std::sqrt(re * re + im * im) / sw + 1e-15);
}

// Frequency of the strongest DTFT bin in [f0, f1] (0.05 Hz grid).
static double peakHz(const std::vector<float>& x, double f0, double f1, double fs) {
    double best = -1e9, bf = f0;
    for (double f = f0; f <= f1; f += 0.05) {
        const double d = dtftDb(x, f, fs);
        if (d > best) { best = d; bf = f; }
    }
    return bf;
}

// Car Karaoke preset as pushed by MainActivity.pushVocalParams() (mic +14 dB, HPF 170, Spotify Mix ON,
// Split +4 Hz shifter, AFS, cabin LPF). gateThr/makeup/presence vary between the old and new defaults.
static void carPreset(vox::VocalParams& p, float gateThrDb, float makeupDb, float presDb) {
    p.enabled.store(true);
    p.micGainDb.store(14.f);
    p.masterGainDb.store(0.f);
    p.dryGainDb.store(0.f);
    p.reverbWet.store(0.f);
    p.slapbackWet.store(0.f);
    p.hpfHz.store(170.f);
    p.gateThrDb.store(gateThrDb);
    p.gateEnabled.store(true);
    p.eqPresDb.store(presDb);
    p.eqAirDb.store(0.f);
    p.compEnabled.store(true);
    p.compThrDb.store(-22.f);
    p.compRatio.store(3.2f);
    p.compMakeupDb.store(makeupDb);
    p.musicFriendly.store(true);
    p.howlGuardOn.store(true);
    p.freqShiftMode.store(2);
    p.freqShiftHz.store(4.f);
    p.afsEnabled.store(true);
    p.cabinLpfOn.store(true);
    p.cabinLpfHz.store(7000.f);
    p.dirtySeq.fetch_add(1);
}

struct GateRun { double firstOpenS; long closedSamples; double minGain; int notches; double lastClosedS = -1; };

// Runs `src` through a fresh 96 kHz VocalChain with E2 pacing (96-frame syncParams, AFS pump every
// 1440 samples) and reports gate closures / minimum gate gain from `measureFromS` on.
template <class Src>
static GateRun runCarChain(float gateThrDb, float makeupDb, float presDb, double seconds, double measureFromS, Src src) {
    const double fs = 96000.0;
    auto vc = std::make_unique<vox::VocalChain>();
    vc->prepare(fs);
    vox::VocalParams p;
    carPreset(p, gateThrDb, makeupDb, presDb);
    vc->syncParams(p);
    vc->afs.configure(fs);
    GateRun r{-1.0, 0, 1.0, 0};
    const int n = int(seconds * fs);
    for (int i = 0; i < n; ++i) {
        if (i % 96 == 0) vc->syncParams(p);
        if (i % 1440 == 0) vc->afs.pump();
        vc->process(src(double(i) / fs));
        if (r.firstOpenS < 0.0 && vc->gate.open) r.firstOpenS = double(i) / fs;
        if (!vc->gate.open) r.lastClosedS = double(i) / fs;
        if (double(i) / fs >= measureFromS) {
            if (!vc->gate.open) ++r.closedSamples;
            r.minGain = std::min(r.minGain, double(vc->gate.g));
        }
    }
    r.notches = vc->afs.activeNotchCount();
    return r;
}

// Feeds a sequence of {Hz, seconds, amplitude} sine segments (phase-continuous) into an AFS tap,
// pumping every 10 ms like the worker thread would.
static void afsPlayTones(vox::AfsDetector& a, double fs, std::initializer_list<std::array<double, 3>> seq, double& ph) {
    const int blk = int(fs / 100.0);
    for (const auto& sg : seq) {
        const int n = int(sg[1] * fs);
        for (int i = 0; i < n; ++i) {
            ph += 2.0 * M_PI * sg[0] / fs;
            a.tap.push(float(sg[2] * std::sin(ph)));
            if ((i + 1) % blk == 0) a.pump();
        }
        a.pump();
    }
}

// Exercise live meter reads and snapshots across many wraps under ThreadSanitizer.
static void testTelemetry() {
    auto st = std::make_unique<kl::SharedEngineState>();
    st->resetRuntime(48000, 96000, 48, 48);
    st->vocalParams.enabled = true;
    st->vocalParams.afsEnabled = false;
    std::atomic<bool> done{false};
    std::thread audio([&] {
        float block[96]{};
        for (int i = 0; i < 6000; ++i) {
            for (int j = 0; j < 48; ++j) block[j] = float(0.2 * std::sin((i * 48 + j) * 0.2));
            st->captureRing.writeMono(block, 48, i * 48);
            if (i % 100 != 0) st->liveRing.write(block, 48);
            st->resampler.process(st->liveRing, block, 96, 96000);
            st->vocalChain.syncParams(st->vocalParams);
            for (float& x : block) x = st->vocalChain.process(x);
            st->txCbLog.push({i, i + 1, i * 3});
        }
        done.store(true, std::memory_order_release);
    });
    std::thread publisher([&] {
        for (int i = 0; i < 50000; ++i) st->txHwLog.push({i, i * 7});
    });
    std::vector<float> capture;
    int snapshots = 0;
    do {
        (void)st->vocalChain.isGateOpen();
        (void)st->vocalChain.isHowling();
        assert(st->resampler.lastRatio.load() > 0 && st->resampler.margin.load() >= 48);
        assert(st->resampler.underruns.load() >= 0);
        assert(st->liveRing.availableToRead() <= st->liveRing.capacity());
        const auto start = std::max<int64_t>(0, st->captureRing.latestFrame() - (262144 - 1024));
        if (st->captureRing.copyRange(start, 96, capture)) {
            for (int i = 0; i < 96; ++i)
                assert(std::fabs(capture[i] - 0.2 * std::sin((start + i) * 0.2)) < 1e-6);
        }
        for (const auto& stamp : st->txHwLog.snapshot())
            assert(stamp.timeNs == stamp.framePos * 7);
        for (const auto& stamp : st->txCbLog.snapshot())
            assert(stamp.count == stamp.frame + 1 && stamp.tEntryNs == stamp.frame * 3);
        ++snapshots;
        std::this_thread::yield();
    } while (!done.load(std::memory_order_acquire));
    audio.join();
    publisher.join();
    assert(st->txHwLog.snapshot().size() == 512 && st->txCbLog.snapshot().size() == 4096);

    // A close/reopen during pre-roll must leave the replacement session untouched.
    st->tel.running = true;
    st->tel.actualRateIn = st->tel.actualRateOut = 48000;
    std::string result;
    std::thread trial([&] {
        result = kl::runAcousticTrial(*st, kl::SIG_CLICK_TRAIN, 1, 20, 3, -20, 100);
    });
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    while (!st->testActive.load(std::memory_order_acquire) && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    {
        std::lock_guard<std::mutex> lock(st->lifecycleMutex);
        st->invalidateTrials();
        st->cfg.backend = kl::BACKEND_OPENSL;
        st->resetRuntime(48000, 48000, 48, 48);
    }
    trial.join();
    assert(result.find("ENGINE_CHANGED") != std::string::npos && !st->chirpArmed.load());
    std::printf("[Telemetry] %d snapshots, concurrent wraps and trial cancellation passed\n", snapshots);
}

int main(int argc, char** argv) {
    testTelemetry();
    if (argc == 2 && std::strcmp(argv[1], "--telemetry-only") == 0) return 0;
    assert(kl::pcm32(1.f) == INT32_MAX && kl::pcm32(-1.f) == INT32_MIN);
    assert(kl::pcm32(2.f) == INT32_MAX && kl::pcm32(-2.f) == INT32_MIN);
    assert(kl::pcm32(0.5f) == 1073741824 && kl::pcm32(-0.5f) == -1073741824);
    vox::HowlGuard guard;
    guard.prepare(96000);
    guard.ms2 = 1.f;
    guard.susHowl = std::numeric_limits<int>::max();
    guard.process(1.f);
    assert(guard.susHowl == guard.cfRunN + 1 && guard.howling.load());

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
                lockedPpm, dr.fillEma, dr.margin.load(), (long long)dr.underruns, (long long)dr.trims);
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

    // 4d. A latched mute must never survive a stream reopen (VocalChain::prepare -> HowlGuard::prepare).
    vp.panicPending.store(true);
    vc.syncParams(vp);
    assert(vc.isMuted());
    vc.prepare(48000.0);
    assert(!vc.isMuted());
    std::printf("[Test 4d] Latched mute cleared by prepare() (stream reopen): muted=%d\n", vc.isMuted());

    // 5. Adaptive ring-margin decay: an underrun-grown margin must decay back to baseMargin
    //    (hold 10 s with zero underruns, then -4 frames per clean second, floored at baseMargin).
    {
        kl::SpscRing<float> r5(32768);
        kl::DriftResampler d5;
        d5.reset(48000.0, 48000.0, 48.0, 48.0);
        const double base = d5.margin;
        std::vector<float> in5(4096, 0.05f), out5(192);
        auto feed = [&](int frames) { r5.write(in5.data(), size_t(frames)); };
        // Prime, then starve once to force an underrun (margin grows by >= 24 frames).
        feed(400);
        d5.process(r5, out5.data(), 192, 48000.0);
        d5.process(r5, out5.data(), 192, 48000.0);
        d5.process(r5, out5.data(), 192, 48000.0); // underrun here
        const double grown = d5.margin;
        assert(d5.underruns >= 1 && grown >= base + 24.0);
        // Now 30 s of perfectly paced input (192 in / 192 out per 4 ms callback).
        double marginAt9s = -1.0, marginAt12s = -1.0;
        int64_t u0 = d5.underruns;
        for (int cb = 0; cb < 7500; ++cb) {
            feed(192);
            d5.process(r5, out5.data(), 192, 48000.0);
            if (cb == 2250) marginAt9s = d5.margin;   // 9 s
            if (cb == 3000) marginAt12s = d5.margin;  // 12 s
        }
        std::printf("[Test 5] Margin decay: base=%.1f grown=%.1f @9s=%.1f @12s=%.1f @30s=%.1f underruns(after)=%lld\n",
                    base, grown, marginAt9s, marginAt12s, d5.margin.load(), (long long)(d5.underruns - u0));
        assert(d5.underruns == u0);               // clean run
        assert(marginAt9s == grown);              // held for the first 10 s
        assert(marginAt12s < grown);              // decaying after the hold
        assert(marginAt12s >= grown - 2.0 * 4.0 - 1e-9); // ~-4 frames per clean second
        assert(d5.margin == base);                // floored at baseMargin, never below

        // Decay must never push below baseMargin when nothing was grown.
        kl::DriftResampler d5b;
        d5b.reset(48000.0, 48000.0, 48.0, 48.0);
        kl::SpscRing<float> r5b(32768);
        for (int cb = 0; cb < 5000; ++cb) { r5b.write(in5.data(), 192); d5b.process(r5b, out5.data(), 192, 48000.0); }
        assert(d5b.margin == d5b.baseMargin);
    }

    // 6. E3 stereo music FIFO: prime threshold, zero-blocking underrun, 50 ms trim, consumer-side clear.
    {
        kl::SharedEngineState es;
        std::vector<int16_t> pcm(480 * 2);
        for (int i = 0; i < 480; ++i) { pcm[size_t(i) * 2] = 16384; pcm[size_t(i) * 2 + 1] = -16384; }
        std::vector<float> mus(256 * 2);
        es.musicClearReq.store(false);
        assert(es.pullMusicStereo(mus.data(), 48) == 0);         // empty -> nothing, no block
        es.pushMusicPcm(pcm.data(), 240);
        assert(es.pullMusicStereo(mus.data(), 48) == 0);         // below 10 ms prime -> still vocal only
        es.pushMusicPcm(pcm.data(), 480);
        int got = es.pullMusicStereo(mus.data(), 48);
        assert(got == 48 && std::fabs(mus[0] - 0.5f) < 1e-4f && std::fabs(mus[1] + 0.5f) < 1e-4f);
        // Overfill: 12 x 480 = 5760 frames pushed into a 4096-frame ring -> drops counted, then trim to 30 ms.
        for (int k = 0; k < 12; ++k) es.pushMusicPcm(pcm.data(), 480);
        assert(es.musicDroppedFrames.load() > 0);
        es.pullMusicStereo(mus.data(), 48);
        size_t fillFrames = es.musicRing.availableToRead() / 2;
        assert(es.musicTrims.load() == 1 && fillFrames == size_t(kl::SharedEngineState::kMusicTrimToFrames - 48));
        // Clear request is applied on the consumer side.
        es.musicClearReq.store(true);
        assert(es.pullMusicStereo(mus.data(), 48) == 0 && es.musicRing.availableToRead() == 0);
        std::printf("[Test 6] Music FIFO: prime/trim/clear OK (dropped=%lld trims=%lld)\n",
                    (long long)es.musicDroppedFrames.load(), (long long)es.musicTrims.load());

        // 7. Chirp test must not fill liveRing; resume drops stale input and re-primes.
        es.testActive.store(true);
        assert(es.liveRingPausedForTest());
        es.testActive.store(false);
        std::vector<float> junk(1000, 0.1f);
        es.liveRing.write(junk.data(), junk.size());
        es.resampler.primed = true;
        es.resumeLiveAfterTest();
        assert(es.liveRing.availableToRead() == 0 && !es.resampler.primed);
        std::printf("[Test 7] Chirp live-ring pause/resume OK\n");
    }

    // 8. Adaptive music-rejecting gate: stays closed on steady loud cabin music bleed
    //    (bass + mids + hi-hats), snaps open on close-miked vocal, then closes cleanly.
    {
        vox::NoiseGate g;
        g.prepare(48000.0);
        g.musicReject = true;
        g.setThresholdDb(-30.0f);
        auto musicSample = [](int i) {
            double t = i / 48000.0;
            return float(0.08 * std::sin(2 * M_PI * 100.0 * t)
                       + 0.05 * std::sin(2 * M_PI * 900.0 * t)
                       + 0.06 * std::sin(2 * M_PI * 7000.0 * t));
        };
        // Let ambient floor adapt to 3.0s of music bleed, verify tail is muted
        float musicTailMax = 0.f;
        for (int i = 0; i < 48000 * 3; ++i) {
            float y = g.process(musicSample(i));
            if (i > 48000 * 2 + 38400) musicTailMax = std::max(musicTailMax, std::fabs(y));
        }
        assert(!g.open && musicTailMax < 0.002f);

        // Layer close-miked sustained 2-mic vocal (+14 dB over music mid-band) for 5.0s -> must stay continuously open!
        float vocalPeak = 0.f;
        int closedDuringVocal = 0;
        for (int i = 0; i < 240000; ++i) {
            double t = i / 48000.0;
            float vox = float(0.28 * std::sin(2 * M_PI * 520.0 * t) + 0.14 * std::sin(2 * M_PI * 1560.0 * t));
            float y = g.process(musicSample(i) + vox);
            if (i > 2400) {
                vocalPeak = std::max(vocalPeak, std::fabs(y));
                if (!g.open) ++closedDuringVocal;
            }
        }
        assert(g.open && closedDuringVocal == 0 && vocalPeak > 0.25f);

        // Vocal stops -> must close back down within 0.7s
        for (int i = 0; i < 33600; ++i) g.process(musicSample(i));
        assert(!g.open);
        std::printf("[Test 8] Adaptive music-reject gate OK (musicTailMax=%.5f vocalPeak=%.3f)\n",
                    musicTailMax, vocalPeak);
    }

    // 8c. Idle-mic music bleed: loud bass/cymbal-heavy cabin music arriving in beats (so the floor tracker
    //     alone cannot reject it), nobody singing. The current defaults must keep the gate shut; the
    //     former ones (-30 dB, ratio 0.60) let it open. Thresholds include the +4 dB of Spotify Mix.
    {
        auto openFraction = [](float thrDb, float ratio) {
            vox::NoiseGate g;
            g.prepare(48000.0);
            g.musicReject = true;
            g.setThresholdDb(thrDb);
            if (ratio > 0.f) g.bandRatioMin = ratio;
            long open = 0;
            const int n = 48000 * 6;
            for (int i = 0; i < n; ++i) {
                const double t = i / 48000.0;
                const double beat = std::fmod(t, 0.5) < 0.25 ? 1.0 : 0.02;
                g.process(float(beat * (0.30 * std::sin(2 * M_PI * 70.0 * t) + 0.08 * std::sin(2 * M_PI * 900.0 * t)
                                      + 0.20 * std::sin(2 * M_PI * 8000.0 * t))));
                if (i > 48000 && g.open) ++open;
            }
            return double(open) / double(n - 48000);
        };
        const double now = openFraction(-22.f, 0.f), old = openFraction(-26.f, 0.60f);
        std::printf("[Test 8c] Idle-mic music bleed: gate open %.1f %% of the time (old defaults: %.1f %%)\n",
                    100.0 * now, 100.0 * old);
        assert(now == 0.0 && old > 0.2);
    }

    // 8b. REGRESSION (duet gate ratchet): the music-floor tracker learned the singers' own voice
    //     while the gate was open and pushed effClose ABOVE the configured threshold, cutting both
    //     mics mid-note. Astra's exact steady synthetic duet (old code: closed ~1 s in, 70-73 % of
    //     the time, -56 dB) and Opus's loud 4 s chorus -> soft verse (old code: verse 87 % gated).
    {
        auto duet = [](double a) {
            return [a](double t) {
                const double w = 2.0 * M_PI * t;
                return float(a * (std::sin(w * 220) + std::sin(w * 440) + 0.5 * std::sin(w * 660) +
                                  std::sin(w * 290) + std::sin(w * 580) + 0.5 * std::sin(w * 870)));
            };
        };
        // 8d. Continuous duet with four equal treble tones from 1 to 3 s. Give
        // the spectral envelope 400 ms to recover, then check every sample.
        assert(vox::NoiseGate{}.bandRatioMin == 0.78f);
        const GateRun burst = runCarChain(-26.f, 1.5f, 0.f, 8.0, 3.4, [sing = duet(0.008)](double t) {
            const double w = 2.0 * M_PI * t;
            const double treble = (t >= 1.0 && t < 3.0) ? 0.0125 * (std::sin(w * 8200) +
                std::sin(w * 8320) + std::sin(w * 8440) + std::sin(w * 8560)) : 0.0;
            return float(sing(t) + treble);
        });
        std::printf("[Test 8d] After treble burst: last closed @ %.3f s, closed samples from 3.4 s=%ld min gain=%.3f notches=%d\n",
                    burst.lastClosedS, burst.closedSamples, burst.minGain, burst.notches);
        assert(burst.firstOpenS >= 0.0 && burst.firstOpenS < 1.0);
        assert(burst.closedSamples == 0 && burst.minGain > 0.99 && burst.notches == 0);

        // Sung vowel: 4 harmonics, +-1 % 5.5 Hz vibrato, +-3 dB 3 Hz syllabic swell (never silent).
        auto voice = [](double t, double f0, double amp, double off) {
            const double ph = 2.0 * M_PI * f0 * t - (0.01 * f0 / 5.5) * std::cos(2.0 * M_PI * 5.5 * t + off);
            const double am = 1.0 + 0.3 * std::sin(2.0 * M_PI * 3.0 * t + off);
            return amp * am * (std::sin(ph) + 0.6 * std::sin(2 * ph) + 0.4 * std::sin(3 * ph) + 0.25 * std::sin(4 * ph));
        };
        // 4 s two-singer chorus at ~-16 dBFS raw peak, 150 ms handoff, then one singer at ~-28 dBFS.
        auto chorusToVerse = [voice](double t) {
            const double chorus = vox::dbToLin(-16.0) / 2.6, verse = vox::dbToLin(-28.0) / 2.6;
            const double xf = std::clamp((t - 4.0) / 0.15, 0.0, 1.0);
            return float((1.0 - xf) * (voice(t, 220.0, chorus, 0.0) + voice(t, 277.0, chorus, 1.3)) +
                         xf * voice(t, 247.0, verse, 0.7));
        };
        struct Cfg { const char* name; float thr, makeup, pres; };
        const Cfg cfgs[3] = {{"old Car -24 dB", -24.f, 5.0f, 1.5f}, {"Car -30 dB", -30.f, 1.5f, 0.0f},
                             {"default Car -26 dB", -26.f, 1.5f, 0.0f}};
        for (const Cfg& c : cfgs) {
            for (double a : {0.008, 0.012, 0.018}) {
                const GateRun r = runCarChain(c.thr, c.makeup, c.pres, 3.0, 0.25, duet(a));
                std::printf("[Test 8b] Duet a=%.3f (%s): opened @ %.3f s | closed samples after 0.25 s = %ld | min gate gain %.3f | notches %d\n",
                            a, c.name, r.firstOpenS, r.closedSamples, r.minGain, r.notches);
                assert(r.firstOpenS >= 0.0 && r.firstOpenS < 0.25);
                assert(r.closedSamples == 0);   // gate open 100 % of vocal time
                assert(r.minGain > 0.99);       // 0 dropouts
                assert(r.notches == 0);         // and the AFS never notched the duet
            }
            const GateRun r = runCarChain(c.thr, c.makeup, c.pres, 8.0, 0.05, chorusToVerse);
            std::printf("[Test 8b] Loud 4 s chorus -> soft verse (%s): closed samples = %ld | min gate gain %.3f | notches %d\n",
                        c.name, r.closedSamples, r.minGain, r.notches);
            assert(r.closedSamples == 0 && r.minGain > 0.99 && r.notches == 0);
        }
    }


    // 9. FeedbackShifter (Niemitalo Hilbert SSB): +4 Hz full-band, image rejection, split-band pitch safety
    {
        const double fs = 48000.0;
        const int nSkip = 24000, nAna = 96000; // skip 0.5 s crossfade/settle, analyse 2 s (0.5 Hz bins)
        auto run = [&](int mode, const std::vector<std::pair<double, double>>& tones) {
            vox::FeedbackShifter sh;
            sh.prepare(fs);
            sh.set(mode, 4.0);
            std::vector<float> out;
            out.reserve(nAna);
            for (int i = 0; i < nSkip + nAna; ++i) {
                double x = 0.0;
                for (auto& t : tones) x += t.second * std::sin(2.0 * M_PI * t.first * i / fs);
                const float y = sh.process(float(x));
                if (i >= nSkip) out.push_back(y);
            }
            return out;
        };
        auto full = run(1, {{1000.0, 0.5}});
        const double pk = peakHz(full, 990.0, 1010.0, fs);
        const double imgRej = dtftDb(full, pk, fs) - dtftDb(full, 996.0, fs);
        const double carrierRej = dtftDb(full, pk, fs) - dtftDb(full, 1000.0, fs);
        std::printf("[Test 9a] Full-band +4 Hz: 1000 Hz -> peak %.2f Hz | 996 Hz image -%.1f dB | 1000 Hz residual -%.1f dB\n",
                    pk, imgRej, carrierRej);
        assert(std::fabs(pk - 1004.0) < 0.3);
        assert(imgRej >= 45.0);

        // Split crossover is 1.1 kHz: 200 Hz (sung F0) stays put, 3 kHz (tweeter howl band) shifts.
        auto split = run(2, {{200.0, 0.3}, {3000.0, 0.3}});
        const double pkLo = peakHz(split, 190.0, 210.0, fs);
        const double pkHi = peakHz(split, 2990.0, 3010.0, fs);
        const double loKeep = dtftDb(split, 200.0, fs) - dtftDb(split, 204.0, fs);
        const double hiShift = dtftDb(split, 3004.0, fs) - dtftDb(split, 3000.0, fs);
        const double loLevel = dtftDb(split, 200.0, fs);
        std::printf("[Test 9b] Split-band (>1.1 kHz): 200 Hz -> peak %.2f Hz (204 Hz -%.1f dB, level %.1f dBFS) | 3000 Hz -> peak %.2f Hz (3000 Hz -%.1f dB)\n",
                    pkLo, loKeep, loLevel, pkHi, hiShift);
        assert(std::fabs(pkLo - 200.0) < 0.3);
        assert(loKeep >= 20.0);
        assert(std::fabs(loLevel - 20.0 * std::log10(0.3)) < 1.5);
        assert(std::fabs(pkHi - 3004.0) < 0.3);
        assert(hiShift >= 30.0);

        // OFF path is bit-exact passthrough, and toggling never produces a click (|dy| bounded)
        vox::FeedbackShifter sh;
        sh.prepare(fs);
        sh.set(0, 4.0);
        bool exact = true;
        for (int i = 0; i < 4800; ++i) { float x = 0.3f * std::sin(0.05f * i); exact &= (sh.process(x) == x); }
        assert(exact);
        float prev = 0.f, maxStep = 0.f;
        for (int i = 0; i < 48000; ++i) {
            if (i == 9600) sh.set(1, 4.0);
            if (i == 19200) sh.set(2, 6.0);
            if (i == 28800) sh.set(0, 6.0);
            const float y = sh.process(0.3f * std::sin(2.0f * float(M_PI) * 440.f * i / 48000.f));
            if (i > 0) maxStep = std::max(maxStep, std::fabs(y - prev));
            prev = y;
        }
        std::printf("[Test 9c] OFF bit-exact=%d | toggle max |dy|=%.4f (440 Hz sine max 0.0173)\n", exact, maxStep);
        assert(maxStep < 0.03f);

        // 9d. REGRESSION (rapid toggle): Split -> OFF for 50 ms -> Split used to leave reqMode == mode
        //     with mixTgt stuck at 0 (fade-out interrupted): the shifter silently disengaged.
        {
            const double fs96 = 96000.0;
            auto settle = [&](vox::FeedbackShifter& s, double sec) {
                for (int i = 0; i < int(sec * fs96); ++i) s.process(0.3f * std::sin(2.0f * float(M_PI) * 3000.f * float(i) / float(fs96)));
            };
            vox::FeedbackShifter t;
            t.prepare(fs96);
            t.set(2, 4.0); settle(t, 0.5);
            t.set(0, 4.0); settle(t, 0.05);
            t.set(2, 4.0); settle(t, 1.0);
            const bool offOnOk = (t.mode == 2 && t.mix > 0.9999f && t.mixTgt == 1.f);
            std::printf("[Test 9d] Split -> OFF(50 ms) -> Split: mode=%d mix=%.6f mixTgt=%.1f\n", t.mode, t.mix, t.mixTgt);
            assert(offOnOk);
            t.set(1, 4.0); settle(t, 0.03);   // Split -> Full, reverted before the fade-out completes
            t.set(2, 4.0); settle(t, 1.0);
            std::printf("[Test 9d] Split -> Full(30 ms) -> Split: mode=%d mix=%.6f\n", t.mode, t.mix);
            assert(t.mode == 2 && t.mix > 0.9999f);
            t.set(0, 4.0); settle(t, 0.5);    // a completed OFF still bypasses bit-exactly
            assert(t.mode == 0 && t.process(0.25f) == 0.25f);

            // 400 Hz held note in Split mode: the old 400 Hz LR4 crossover summed unshifted + shifted
            // halves -> 4 Hz beating with ~27 dB nulls. With the 1.1 kHz split it must be < 1 dB.
            auto tremoloDb = [&](double splitHz) {
                vox::FeedbackShifter u;
                u.prepare(fs96);
                if (splitHz > 0.0) u.setSplitHz(splitHz);
                u.set(2, 4.0);
                const int win = 960, skip = int(0.5 * fs96), nWin = 200; // 10 ms windows (4 cycles), 2 s
                double lo = 1e9, hi = 0.0;
                int n = 0;
                for (int w = -skip / win; w < nWin; ++w) {
                    double e = 0.0;
                    for (int i = 0; i < win; ++i, ++n) {
                        const float y = u.process(0.3f * std::sin(2.0f * float(M_PI) * 400.f * float(n) / float(fs96)));
                        e += double(y) * y;
                    }
                    if (w >= 0) { const double r = std::sqrt(e / win); lo = std::min(lo, r); hi = std::max(hi, r); }
                }
                return 20.0 * std::log10(hi / std::max(lo, 1e-12));
            };
            const double tremNew = tremoloDb(0.0), tremOld = tremoloDb(400.0);
            std::printf("[Test 9d] 400 Hz note in Split: 4 Hz tremolo %.2f dB @ default %.0f Hz split (old 400 Hz split: %.1f dB)\n",
                        tremNew, vox::FeedbackShifter{}.splitHz_, tremOld);
            assert(vox::FeedbackShifter{}.splitHz_ == 1100.0);
            assert(tremNew < 1.0);
            assert(tremOld > 20.0); // the measurement does see the old bug
        }
    }

    // 10. AfsDetector + NotchBank: catch a pure 2400 Hz ring fast, never notch a harmonic sung vowel
    {
        const double fs = 48000.0;
        const int blk = 480; // 10 ms callbacks
        vox::AfsDetector afs;
        afs.configure(fs);
        vox::NotchBank bank;
        bank.prepare(fs);
        double detectT = -1.0;
        double sIn = 0.0, sOut = 0.0;
        const int nBlocks = 100; // 1 s
        for (int b = 0; b < nBlocks; ++b) {
            for (int i = 0; i < blk; ++i) {
                const int n = b * blk + i;
                const float x = 0.3f * std::sin(2.0f * float(M_PI) * 2400.f * float(n) / 48000.f);
                afs.tap.push(x);
                const float y = bank.process(x);
                if (b >= nBlocks - 10) { sIn += double(x) * x; sOut += double(y) * y; }
            }
            afs.pump();
            bank.poll(afs.cmd);
            if (detectT < 0.0 && afs.detections.load() > 0) detectT = (b + 1) * blk / fs;
        }
        const double attDb = 10.0 * std::log10(sOut / sIn);
        const std::string summ = afs.getActiveNotchesSummary();
        std::printf("[Test 10a] 2400 Hz ring: detected @ %.0f ms (%.1f Hz) | 2400 Hz attenuation %.1f dB | notches: %s\n",
                    detectT * 1000.0, afs.lastDetectHz.load(), attDb, summ.c_str());
        assert(detectT > 0.0 && detectT <= 0.25);
        assert(std::fabs(afs.lastDetectHz.load() - 2400.f) < 3.f);
        assert(attDb <= -8.0);
        assert(afs.activeNotchCount() == 1);

        // Reset clears everything; the bank fades back to unity quickly.
        afs.resetNotches();
        bank.poll(afs.cmd);
        for (int i = 0; i < 48000 / 4; ++i) bank.process(0.f);
        assert(afs.activeNotchCount() == 0 && bank.liveCount == 0);
        assert(afs.getActiveNotchesSummary() == "None");

        // Harmonic vocal tone (300/600/900/1200 Hz) with slight vibrato: must NOT be notched.
        vox::AfsDetector afs2;
        afs2.configure(fs);
        double ph = 0.0;
        for (int b = 0; b < 300; ++b) { // 3 s
            for (int i = 0; i < blk; ++i) {
                const int n = b * blk + i;
                const double f0 = 300.0;
                ph += 2.0 * M_PI * f0 / fs;
                (void)n;
                const float x = float(0.12 * (std::sin(ph) + std::sin(2 * ph) + std::sin(3 * ph) + std::sin(4 * ph)));
                afs2.tap.push(x);
            }
            afs2.pump();
        }
        std::printf("[Test 10b] Harmonic vowel 300+600+900+1200 Hz (3 s): detections=%d notches=%s frames=%lld\n",
                    afs2.detections.load(), afs2.getActiveNotchesSummary().c_str(),
                    (long long)afs2.framesAnalyzed.load());
        assert(afs2.detections.load() == 0 && afs2.activeNotchCount() == 0);
        assert(afs2.framesAnalyzed.load() > 250);

        // Threaded lifecycle: real worker thread detects in (near) real time, stop() never hangs.
        vox::AfsDetector afs3;
        for (int k = 0; k < 20; ++k) { assert(afs3.start(fs)); afs3.stop(); }
        assert(afs3.start(fs) && afs3.isRunning());
        int n3 = 0;
        for (int b = 0; b < 60 && afs3.detections.load() == 0; ++b) {
            for (int i = 0; i < blk; ++i, ++n3)
                afs3.tap.push(0.3f * std::sin(2.0f * float(M_PI) * 1250.f * float(n3) / 48000.f));
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }
        auto t0 = std::chrono::steady_clock::now();
        afs3.stop();
        const double stopMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        std::printf("[Test 10c] Worker thread: detections=%d (%s) | stop() took %.2f ms\n",
                    afs3.detections.load(), afs3.getActiveNotchesSummary().c_str(), stopMs);
        assert(afs3.detections.load() >= 1 && !afs3.isRunning() && stopMs < 100.0);

        // VocalChain integration: tap/notch wired post-HPF and driven through syncParams.
        vox::VocalChain vc10;
        vc10.prepare(fs);
        vox::VocalParams vp10;
        vp10.enabled.store(true);
        vp10.howlGuardOn.store(false);
        vp10.freqShiftMode.store(0);
        vp10.dirtySeq.fetch_add(1);
        vc10.syncParams(vp10);
        vc10.afs.configure(fs);
        for (int b = 0; b < 50; ++b) {
            for (int i = 0; i < blk; ++i)
                vc10.process(0.05f * std::sin(2.0f * float(M_PI) * 3150.f * float(b * blk + i) / 48000.f));
            vc10.afs.pump();
            vc10.syncParams(vp10);
        }
        std::printf("[Test 10d] VocalChain AFS: %s\n", kl::SharedEngineState::afsStatusString(vc10.afs, true).c_str());
        assert(vc10.afs.activeNotchCount() == 1 && vc10.notch.liveCount == 1);

        // H2 below the PHPR veto threshold isolates pitch modulation.
        for (int rate : {48000, 96000}) {
            auto a = std::make_unique<vox::AfsDetector>();
            a->configure(rate);
            double phase = 0.0;
            const double h2 = vox::dbToLin(-30.0);
            for (int i = 0; i < 2 * rate; ++i) {
                phase += 2 * M_PI * 440.0 * (1 + 0.01 * std::sin(2 * M_PI * 5.5 * i / rate)) / rate;
                a->tap.push(float(0.2 * (std::sin(phase) + h2 * std::sin(2 * phase))));
                if ((i + 1) % (rate / 100) == 0) a->pump();
            }
            std::printf("[Test 10f] %d Hz vibrato vetoes=%d detections=%d\n",
                        rate, a->vibratoVetoes.load(), a->detections.load());
            assert(a->vibratoVetoes.load() > 0 && a->detections.load() == 0 && a->activeNotchCount() == 0);
            for (double hz : {2400.0, 925.78125}) { // second tone exactly halfway between FFT bins
                a->configure(rate);
                phase = 0.0;
                afsPlayTones(*a, rate, {{hz, 0.12, 0.2}}, phase);
                assert(a->activeNotchCount() == 1 && std::fabs(a->lastDetectHz.load() - hz) < 1.0);
            }
        }

        // 10e. REGRESSIONS: AFS false vocal notching, stale reset, and the onHowl dead zone.
        static_assert(vox::NotchCmd::kN == 11 && vox::NotchCmd::kStatic == 3, "3 static + 8 dynamic slots");
        static_assert(vox::AfsDetector::kPhprDb >= 24.f && vox::AfsDetector::kDepthMaxDb <= -20.f, "AFS tuning");
        {
            const double fs96 = 96000.0;
            // (1) Sustained "oo" / head-voice melody: H2 at -18 dB, +-1 % 5.5 Hz vibrato, 12 x 0.8 s
            //     notes 347..523 Hz. Old PHPR 16 dB: 9 detections, 5 notches at -14 dB on the voice.
            auto oo = std::make_unique<vox::AfsDetector>();
            oo->configure(fs96);
            const double notes[12] = {347, 389, 438, 487, 499, 438, 389, 347, 392, 440, 494, 523};
            double ph = 0.0;
            long n = 0;
            const double h2 = vox::dbToLin(-18.0);
            for (double f0 : notes) {
                for (int i = 0; i < int(0.8 * fs96); ++i, ++n) {
                    const double f = f0 * (1.0 + 0.01 * std::sin(2.0 * M_PI * 5.5 * double(n) / fs96));
                    ph += 2.0 * M_PI * f / fs96;
                    oo->tap.push(float(0.2 * (std::sin(ph) + h2 * std::sin(2.0 * ph))));
                    if ((n + 1) % 960 == 0) oo->pump();
                }
            }
            std::printf("[Test 10e] Sustained \"oo\" melody (H2 -18 dB, 5.5 Hz vibrato, 9.6 s @ 96 kHz): detections=%d notches=%s frames=%lld\n",
                        oo->detections.load(), oo->getActiveNotchesSummary().c_str(), (long long)oo->framesAnalyzed.load());
            assert(oo->framesAnalyzed.load() > 800);
            assert(oo->detections.load() == 0 && oo->activeNotchCount() == 0);

            // (2) resetNotches() with buffered pre-reset tone: queue 8192 samples of 1500 Hz (Astra's
            //     repro), optionally analyse part of it, reset, pump with NO new audio -> no notch may
            //     come back (old code resurrected a -9 dB notch from the stale tap/FFT history).
            for (int pre : {0, 4096}) {
                auto rs = std::make_unique<vox::AfsDetector>();
                rs->configure(48000.0);
                double p2 = 0.0;
                for (int i = 0; i < 8192; ++i) {
                    p2 += 2.0 * M_PI * 1500.0 / 48000.0;
                    rs->tap.push(float(0.3 * std::sin(p2)));
                    if (pre && i == pre) rs->pump();
                }
                rs->resetNotches();
                for (int k = 0; k < 3; ++k) rs->pump();
                const int resurrected = rs->activeNotchCount();
                // The detector is still alive after the flush: fresh post-reset feedback is caught.
                afsPlayTones(*rs, 48000.0, {{1500.0, 0.3, 0.3}}, p2);
                std::printf("[Test 10e] Reset with %d buffered samples (%d analysed first): resurrected notches=%d | post-reset 1500 Hz -> %s\n",
                            8192, pre, resurrected, rs->getActiveNotchesSummary().c_str());
                assert(resurrected == 0);
                assert(rs->activeNotchCount() == 1);
            }

            // (3) Maxed slot + persistent nearby howl: 1250 Hz rings until its notch is maxed, then the
            //     howl sits at 1265 Hz (21 cents, inside the notch's coverage). Old code: silent return,
            //     the notch never moved. Now it must re-centre toward 1265 Hz and widen (Q < 30).
            {
                auto mx = std::make_unique<vox::AfsDetector>();
                mx->configure(fs96);
                double p3 = 0.0;
                afsPlayTones(*mx, fs96, {{1250.0, 1.5, 0.3}}, p3);
                const float depth0 = mx->cmd.tgtDb[3].load();
                afsPlayTones(*mx, fs96, {{1265.0, 1.5, 0.3}}, p3);
                const float hz1 = mx->cmd.hz[3].load(), q1 = mx->cmd.q[3].load(), d1 = mx->cmd.tgtDb[3].load();
                std::printf("[Test 10e] Maxed slot: 1250 Hz -> %.0f dB; howl moves to 1265 Hz -> slot %.1f Hz Q %.1f %.0f dB | recenters=%d notches=%s\n",
                            depth0, hz1, q1, d1, mx->recenters.load(), mx->getActiveNotchesSummary().c_str());
                assert(depth0 == vox::AfsDetector::kDepthMaxDb);
                assert(hz1 > 1260.f && q1 < 30.f && q1 >= vox::AfsDetector::kMinQ && d1 == vox::AfsDetector::kDepthMaxDb);
                assert(mx->recenters.load() >= 1 && mx->activeNotchCount() == 1);
            }

            // (4) Dead zone (Opus sim5): live slots 1257 (max), 1287 (max), 1318 (-9 dB); the howl sits
            //     at 1312 Hz. Old code matched the FIRST slot within 40 cents (1287, maxed) and did
            //     nothing, so the 1318 notch 8 cents away never deepened -> sustained howl.
            {
                auto dz = std::make_unique<vox::AfsDetector>();
                dz->configure(fs96);
                double p4 = 0.0;
                afsPlayTones(*dz, fs96, {{1257.0, 1.5, 0.3}, {1287.0, 1.5, 0.3}, {1318.0, 0.2, 0.3}}, p4);
                const std::string before = dz->getActiveNotchesSummary();
                afsPlayTones(*dz, fs96, {{1312.0, 1.5, 0.3}}, p4);
                int nearSlot = -1;
                float nearC = 1e9f;
                for (int i = vox::NotchCmd::kStatic; i < vox::NotchCmd::kN; ++i) {
                    const float h = dz->cmd.hz[i].load();
                    if (h <= 0.f) continue;
                    const float c = 1200.f * std::fabs(std::log2(1312.f / h));
                    if (c < nearC) { nearC = c; nearSlot = i; }
                }
                std::printf("[Test 10e] Dead zone: %s + howl @1312 Hz -> %s (nearest slot %.1f cents away, %.0f dB)\n",
                            before.c_str(), dz->getActiveNotchesSummary().c_str(), nearC,
                            nearSlot >= 0 ? dz->cmd.tgtDb[nearSlot].load() : 0.f);
                assert(nearSlot >= 0 && nearC < 10.f);
                assert(dz->cmd.tgtDb[nearSlot].load() <= -15.f); // deepened well past the first -9 dB step
            }
        }
    }

    // 11. Real-time STFT center-cut vocal remover (separate 48 kHz replay path, never F1).
    {
        using vr::VocalRemover;
        const double fs = 48000.0;
        const int lat = VocalRemover::kLatencyFrames;
        // Runs interleaved int16 input through the remover in (possibly varying) chunk sizes.
        auto runChunks = [](VocalRemover& v, const std::vector<int16_t>& in, const std::vector<int>& chunks) {
            const int frames = int(in.size() / 2);
            std::vector<int16_t> out;
            out.reserve(in.size());
            std::vector<int16_t> buf(size_t(8192 + VocalRemover::kH) * 2);
            int pos = 0, ci = 0;
            while (pos < frames) {
                const int n = std::min(frames - pos, chunks[size_t(ci++ % int(chunks.size()))]);
                const int got = v.processInterleavedI16(in.data() + size_t(pos) * 2, n, buf.data(), int(buf.size() / 2));
                out.insert(out.end(), buf.begin(), buf.begin() + size_t(got) * 2);
                pos += n;
            }
            return out;
        };
        auto chan = [](const std::vector<int16_t>& x, int c, size_t from, size_t to) {
            std::vector<float> y;
            for (size_t i = from; i < to && 2 * i + 1 < x.size(); ++i) y.push_back(float(x[2 * i + size_t(c)]) / 32768.f);
            return y;
        };
        auto toI16 = [](double v) { return int16_t(std::lrint(std::max(-32768.0, std::min(32767.0, v * 32768.0)))); };

        // 11a. WOLA unity + exact 0 % bypass (delayed original, bit-exact, chunk-size invariant).
        const double wolaErr = VocalRemover::wolaUnityMaxError();
        std::mt19937 rng(1234);
        std::normal_distribution<double> gn(0.0, 0.15);
        const int nA = 48000 * 2;
        std::vector<int16_t> xa(size_t(nA) * 2);
        for (int i = 0; i < nA; ++i) {
            const double t = i / fs;
            xa[size_t(2 * i)] = toI16(0.3 * std::sin(2 * M_PI * 440 * t) + gn(rng));
            xa[size_t(2 * i + 1)] = toI16(0.3 * std::sin(2 * M_PI * 440 * t + 0.4) + gn(rng));
        }
        auto vA = std::make_unique<VocalRemover>();
        vA->setPct(0.f);
        vA->reset();
        auto ya = runChunks(*vA, xa, {480, 317, 1, 1024, 2000, 480});
        const int outA = int(ya.size() / 2);
        long long mism = 0;
        for (int i = 0; i < outA; ++i)
            if (ya[size_t(2 * i)] != xa[size_t(2 * i)] || ya[size_t(2 * i + 1)] != xa[size_t(2 * i + 1)]) ++mism;
        // Chunk-size invariance at 100 %: 480-frame reads vs odd-sized reads give identical output.
        auto vB = std::make_unique<VocalRemover>();
        auto vC = std::make_unique<VocalRemover>();
        vB->setPct(100.f); vB->reset();
        vC->setPct(100.f); vC->reset();
        auto yb = runChunks(*vB, xa, {480});
        auto yc = runChunks(*vC, xa, {317, 29, 1500});
        const bool chunkInv = (yb == yc) && !yb.empty();
        std::printf("[Test 11a] VocalRemover WOLA unity err=%.2e | 0%% bypass: %d frames out (lat %d), mismatches=%lld | chunk-invariant=%d\n",
                    wolaErr, outA, lat, mism, int(chunkInv));
        assert(wolaErr < 1e-12);
        assert(outA >= nA - lat - VocalRemover::kH && outA <= nA - lat && mism == 0);
        assert(chunkInv);

        // 11b. Dry centered vocal (1 kHz) + centered bass (100 Hz) + L-only 600 Hz + R-only 1800 Hz @ 100 %.
        const int nB = 48000 * 4;
        std::vector<int16_t> xb(size_t(nB) * 2);
        for (int i = 0; i < nB; ++i) {
            const double t = i / fs;
            const double vocal = 0.20 * std::sin(2 * M_PI * 1000 * t);
            const double bass = 0.20 * std::sin(2 * M_PI * 100 * t);
            const double gl = 0.15 * std::sin(2 * M_PI * 600 * t);
            const double gr = 0.15 * std::sin(2 * M_PI * 1800 * t);
            xb[size_t(2 * i)] = toI16(vocal + bass + gl);
            xb[size_t(2 * i + 1)] = toI16(vocal + bass + gr);
        }
        auto vD = std::make_unique<VocalRemover>();
        vD->setPct(100.f);
        vD->reset();
        auto yd = runChunks(*vD, xb, {480});
        const size_t m0 = size_t(48000 * 2), m1 = m0 + 48000; // measure 2..3 s (output timeline == input timeline)
        auto inL = chan(xb, 0, m0, m1), inR = chan(xb, 1, m0, m1);
        auto outL = chan(yd, 0, m0, m1), outR = chan(yd, 1, m0, m1);
        assert(outL.size() == inL.size());
        const double vocL = dtftDb(outL, 1000, fs) - dtftDb(inL, 1000, fs);
        const double vocR = dtftDb(outR, 1000, fs) - dtftDb(inR, 1000, fs);
        const double bassL = dtftDb(outL, 100, fs) - dtftDb(inL, 100, fs);
        const double bassR = dtftDb(outR, 100, fs) - dtftDb(inR, 100, fs);
        const double g600 = dtftDb(outL, 600, fs) - dtftDb(inL, 600, fs);
        const double g1800 = dtftDb(outR, 1800, fs) - dtftDb(inR, 1800, fs);
        std::printf("[Test 11b] Center 1 kHz vocal: L %.1f dB R %.1f dB | bass 100 Hz: L %+.2f R %+.2f dB | L-only 600 Hz %+.2f dB | R-only 1800 Hz %+.2f dB | mono=%d rho=%.2f\n",
                    vocL, vocR, bassL, bassR, g600, g1800, int(vD->isMonoBypassed()), vD->monoRho());
        assert(vocL <= -18.0 && vocR <= -18.0);
        assert(std::fabs(bassL) <= 2.0 && std::fabs(bassR) <= 2.0);
        assert(std::fabs(g600) <= 2.0 && std::fabs(g1800) <= 2.0);
        assert(!vD->isMonoBypassed());

        // 11c. Mono safeguard: pure mono (L == R) for 1.5 s -> bypass, output stays audible (dry).
        auto monoSample = [](double t) {
            return 0.15 * std::sin(2 * M_PI * 300 * t) + 0.15 * std::sin(2 * M_PI * 1000 * t) + 0.1 * std::sin(2 * M_PI * 2500 * t);
        };
        const int nM = int(48000 * 1.5);
        std::vector<int16_t> xm(size_t(nM) * 2);
        for (int i = 0; i < nM; ++i) xm[size_t(2 * i)] = xm[size_t(2 * i + 1)] = toI16(monoSample(i / fs));
        auto vE = std::make_unique<VocalRemover>();
        vE->setPct(100.f);
        vE->reset();
        auto ym = runChunks(*vE, xm, {480});
        const bool monoBypass = vE->isMonoBypassed();
        const size_t e0 = size_t(48000 * 0.7), e1 = ym.size() / 2;
        const double lvl1k = dtftDb(chan(ym, 0, e0, e1), 1000, fs) - dtftDb(chan(xm, 0, e0, e1), 1000, fs);
        // Stereo (2 s) -> mono (2.5 s): engaged removal must hand over to bypass and become audible again.
        const int nS = 48000 * 2, nT = nS + 48000 * 5 / 2;
        std::vector<int16_t> xt(size_t(nT) * 2);
        for (int i = 0; i < nT; ++i) {
            const double t = i / fs;
            if (i < nS) {
                xt[size_t(2 * i)] = toI16(0.2 * std::sin(2 * M_PI * 1000 * t) + 0.15 * std::sin(2 * M_PI * 600 * t));
                xt[size_t(2 * i + 1)] = toI16(0.2 * std::sin(2 * M_PI * 1000 * t) + 0.15 * std::sin(2 * M_PI * 1800 * t));
            } else {
                xt[size_t(2 * i)] = xt[size_t(2 * i + 1)] = toI16(monoSample(t));
            }
        }
        auto vF = std::make_unique<VocalRemover>();
        vF->setPct(100.f);
        vF->reset();
        std::vector<int16_t> xs(xt.begin(), xt.begin() + size_t(nS) * 2);
        std::vector<int16_t> xr(xt.begin() + size_t(nS) * 2, xt.end());
        auto ys = runChunks(*vF, xs, {480});
        const bool stereoEngaged = !vF->isMonoBypassed();
        auto yr = runChunks(*vF, xr, {480});
        ys.insert(ys.end(), yr.begin(), yr.end());
        const size_t t0 = size_t(nT - 48000 / 2 - lat), t1 = ys.size() / 2;
        const double lvlT = dtftDb(chan(ys, 0, t0, t1), 1000, fs) - dtftDb(chan(xt, 0, t0, t1), 1000, fs);
        std::printf("[Test 11c] Mono 1.5 s: bypass=%d rho=%.3f 1 kHz level %+.2f dB | stereo->mono: engaged=%d -> bypass=%d, 1 kHz %+.2f dB\n",
                    int(monoBypass), vE->monoRho(), lvl1k, int(stereoEngaged), int(vF->isMonoBypassed()), lvlT);
        assert(monoBypass && std::fabs(lvl1k) <= 1.0);
        assert(stereoEngaged && vF->isMonoBypassed() && std::fabs(lvlT) <= 1.0);
    }

    // 12. VocalChain P1-3 hygiene: OFF->ON clears reverb/slapback tail; NaN/Inf input stays finite.
    {
        const double fs = 48000.0;
        auto vc = std::make_unique<vox::VocalChain>();
        vc->prepare(fs);
        vox::VocalParams p;
        p.enabled.store(true);
        p.micGainDb.store(0.f);
        p.masterGainDb.store(0.f);
        p.dryGainDb.store(0.f);
        p.reverbWet.store(0.4f);
        p.reverbRoom.store(0.8f);
        p.slapbackWet.store(0.3f);
        p.slapDelayMs.store(80.f);
        p.slapFeedback.store(0.35f);
        p.gateEnabled.store(false);
        p.compEnabled.store(false);
        p.dirtySeq.fetch_add(1);
        vc->syncParams(p);

        // Excite reverb & slapback with 0.3 s of 800 Hz tone
        for (int i = 0; i < int(fs * 0.3); ++i) {
            vc->process(0.4f * std::sin(float(2.0 * M_PI * 800.0 * i / fs)));
        }
        // Toggle OFF and drain master ramp
        p.enabled.store(false);
        vc->syncParams(p);
        for (int i = 0; i < int(fs * 0.25); ++i) vc->process(0.f);

        // Toggle back ON with silent input: must have ZERO stale reverb/slapback tail burst!
        p.enabled.store(true);
        vc->syncParams(p);
        float maxTail = 0.f;
        for (int i = 0; i < int(fs * 0.2); ++i) {
            float y = vc->process(0.f);
            assert(std::isfinite(y));
            maxTail = std::max(maxTail, std::fabs(y));
        }

        // Inject NaN & +Inf: output must always be finite and recover to clean audio
        float yNan = vc->process(std::numeric_limits<float>::quiet_NaN());
        float yInf = vc->process(std::numeric_limits<float>::infinity());
        assert(std::isfinite(yNan) && std::isfinite(yInf));
        float maxClean = 0.f;
        for (int i = 0; i < 4800; ++i) {
            float y = vc->process(0.2f * std::sin(float(2.0 * M_PI * 500.0 * i / fs)));
            assert(std::isfinite(y));
            maxClean = std::max(maxClean, std::fabs(y));
        }
        std::printf("[Test 12] VocalChain OFF->ON tail=%.6f (expect ~0) | post-NaN recovery peak=%.3f\n",
                    maxTail, maxClean);
        assert(maxTail < 1e-4f);
        assert(maxClean > 0.05f);
    }

    // 12b. Each wet branch must restart cleanly even while the other stays enabled.
    for (int mode : {0, 1, 2}) {
        constexpr int rate = 96000;
        auto chain = std::make_unique<vox::VocalChain>();
        chain->prepare(rate);
        vox::VocalParams p;
        p.enabled = true;
        p.micGainDb = p.masterGainDb = 0.f;
        p.gateEnabled = p.compEnabled = p.afsEnabled = p.howlGuardOn = false;
        p.freqShiftMode = 0;
        p.reverbWet = 0.4f;
        p.slapbackWet = 0.3f;
        chain->syncParams(p);
        for (int i = 0; i < rate * 3 / 10; ++i)
            chain->process(float(0.4 * std::sin(2 * M_PI * 800 * i / rate)));
        if (mode == 0) p.reverbWet = 0.f;
        if (mode == 1) p.slapbackWet = 0.f;
        if (mode == 2) p.bypassDsp = true;
        ++p.dirtySeq;
        chain->syncParams(p);
        for (int i = 0; i < rate * 2; ++i) chain->process(0.f);
        p.reverbWet = 0.4f;
        p.slapbackWet = 0.3f;
        p.bypassDsp = false;
        ++p.dirtySeq;
        chain->syncParams(p);
        float peak = 0.f;
        for (int i = 0; i < rate / 4; ++i) peak = std::max(peak, std::fabs(chain->process(0.f)));
        std::printf("[Test 12b] mode=%d return peak=%.7f\n", mode, peak);
        assert(peak < 1e-4f);
    }

    // 13. Dual USB Mic: independent per-mic noise gates, independent Mic 2 gain, and clean mute.
    {
        constexpr int rate = 96000;
        auto chain = std::make_unique<vox::VocalChain>();
        chain->prepare(rate);
        vox::VocalParams p;
        p.enabled = true;
        p.musicFriendly = true;
        p.gateEnabled = true;
        p.gateThrDb = -26.f;
        p.micGainDb = 0.f;
        p.mic2Enabled = true;
        p.mic2GainDb = 0.f;
        p.masterGainDb = 0.f;
        p.compEnabled = false;
        p.afsEnabled = false;
        p.howlGuardOn = false;
        p.freqShiftMode = 0;
        p.reverbWet = 0.f;
        p.slapbackWet = 0.f;
        ++p.dirtySeq;
        chain->syncParams(p);

        // Case A: Mic 1 sings a voice tone, Mic 2 receives idle cabin bass + hi-hat music bleed.
        for (int i = 0; i < rate; ++i) {
            const double t = double(i) / double(rate);
            const float voice1 = float(0.15 * std::sin(2.0 * M_PI * 520.0 * t));
            const float bleed2 = float(0.05 * std::sin(2.0 * M_PI * 75.0 * t)
                                     + 0.04 * std::sin(2.0 * M_PI * 8200.0 * t));
            chain->processDual(voice1, bleed2);
        }
        const bool g1A = chain->isGateOpen(), g2A = chain->isGate2Open();
        assert(g1A && !g2A);

        // Case B: Measure Mic 1 alone vs Mic 1 + Mic 2 @ -6 dB vs Mic 2 disabled.
        auto measureRms = [&](float a1, float a2, bool en2, float g2Db) {
            p.mic2Enabled = en2;
            p.mic2GainDb = g2Db;
            ++p.dirtySeq;
            chain->syncParams(p);
            double s2 = 0.0;
            const int total = rate / 2;
            for (int i = 0; i < total; ++i) {
                const double t = double(i) / double(rate);
                const float x1 = a1 * std::sin(float(2.0 * M_PI * 520.0 * t));
                const float x2 = a2 * std::sin(float(2.0 * M_PI * 980.0 * t));
                const float y = chain->processDual(x1, x2);
                if (i >= total / 2) s2 += double(y) * double(y);
            }
            return std::sqrt(s2 / double(total / 2));
        };
        const double rmsBoth = measureRms(0.15f, 0.15f, true, -6.0f);
        assert(chain->isGateOpen() && chain->isGate2Open());
        const double rmsMic2Off = measureRms(0.15f, 0.15f, false, -6.0f);
        assert(rmsBoth > rmsMic2Off * 1.08);
        std::printf("[Test 13] Dual-mic: CaseA g1=%d g2=%d | rmsBoth=%.4f rmsMic2Off=%.4f (ratio=%.3f)\n",
                    int(g1A), int(g2A), rmsBoth, rmsMic2Off, rmsBoth / std::max(1e-9, rmsMic2Off));
    }

    std::printf("ALL R2 HOST C++ DSP TESTS PASSED!\n");
    return 0;
}
