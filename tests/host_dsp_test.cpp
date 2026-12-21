#include "../cpp/audio_common.h"
#include "../cpp/latency_dsp.h"
#include "../cpp/vocal_dsp.h"
#include "../cpp/engine_base.h"
#include "../cpp/vocal_remover.h"
#include <cassert>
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
                    base, grown, marginAt9s, marginAt12s, d5.margin, (long long)(d5.underruns - u0));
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

        auto split = run(2, {{200.0, 0.3}, {1500.0, 0.3}});
        const double pkLo = peakHz(split, 190.0, 210.0, fs);
        const double pkHi = peakHz(split, 1490.0, 1510.0, fs);
        const double loKeep = dtftDb(split, 200.0, fs) - dtftDb(split, 204.0, fs);
        const double hiShift = dtftDb(split, 1504.0, fs) - dtftDb(split, 1500.0, fs);
        const double loLevel = dtftDb(split, 200.0, fs);
        std::printf("[Test 9b] Split-band: 200 Hz -> peak %.2f Hz (204 Hz -%.1f dB, level %.1f dBFS) | 1500 Hz -> peak %.2f Hz (1500 Hz -%.1f dB)\n",
                    pkLo, loKeep, loLevel, pkHi, hiShift);
        assert(std::fabs(pkLo - 200.0) < 0.3);
        assert(loKeep >= 20.0);
        assert(std::fabs(loLevel - 20.0 * std::log10(0.3)) < 1.5);
        assert(std::fabs(pkHi - 1504.0) < 0.3);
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

    std::printf("ALL R2 HOST C++ DSP TESTS PASSED!\n");
    return 0;
}
