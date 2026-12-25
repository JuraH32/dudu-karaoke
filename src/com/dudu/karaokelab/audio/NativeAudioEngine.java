package com.dudu.karaokelab.audio;

public class NativeAudioEngine {
    static {
        System.loadLibrary("karaokelab");
    }

    public static native boolean nativeOpen(
        int backend, int topology, int perfMode, int sharingMode, int mmapPolicy,
        int inputPreset, int outputUsage, int sampleRate,
        int nativeRate, int nativeBurst, int openSlStreamType,
        int format, int inChannels, int outChannels, int inputChannelMode,
        int bufferBursts, int inDeviceId, int outDeviceId,
        float ringMarginMs, boolean autoTuneXruns,
        int usbFd, int usbInEp, int usbInMaxPkt, int usbInCh, int usbInSubframe,
        int usbInRate, int usbInBInterval, boolean usbIsUac2, boolean usbReapInCb,
        int usbOutEp, int usbOutMaxPkt, int usbOutCh, int usbOutSubframe, int usbOutRate, int usbOutBInterval,
        int bufferFrames, boolean exactBufferBursts,
        int usb2Fd, int usb2InEp, int usb2InMaxPkt, int usb2InCh, int usb2InSubframe,
        int usb2InRate, int usb2InBInterval, boolean usb2IsUac2
    );

    public static boolean open(EngineConfig c) {
        return nativeOpen(
            c.backend, c.topology, c.perfMode, c.sharingMode, c.mmapPolicy,
            c.inputPreset, c.outputUsage, c.sampleRate,
            c.nativeRate, c.nativeBurst, c.openSlStreamType,
            c.format, c.inChannels, c.outChannels, c.inputChannelMode,
            c.bufferBursts, c.inDeviceId, c.outDeviceId,
            c.ringMarginMs, c.autoTuneXruns,
            c.usbFd, c.usbInEp, c.usbInMaxPkt, c.usbInChannels, c.usbInSubframeBytes,
            c.usbInSampleRate, c.usbInBInterval, c.usbIsUac2, c.usbReapInCallback,
            c.usbOutEp, c.usbOutMaxPkt, c.usbOutChannels, c.usbOutSubframeBytes, c.usbOutSampleRate, c.usbOutBInterval,
            c.bufferFrames, c.exactBufferBursts,
            c.usb2Fd, c.usb2InEp, c.usb2InMaxPkt, c.usb2InChannels, c.usb2InSubframeBytes,
            c.usb2InSampleRate, c.usb2InBInterval, c.usb2IsUac2
        );
    }

    /**
     * E3 (USB Duplex) music mix: pushes interleaved 48 kHz stereo int16 PCM (AudioPlaybackCapture) into the
     * lock-free native music FIFO, mixed into the USB OUT stream after the vocal chain. Returns frames accepted.
     */
    public static native int nativePushMusicPcm(short[] interleavedStereo, int frames);
    /** Linear gain applied to captured music before mixing with the vocal (default 1.0). */
    public static native void nativeSetMusicMixGain(float linearGain);
    /** Drops any buffered music (applied on the USB OUT thread at its next packet). */
    public static native void nativeClearMusicPcm();

    public static boolean pushMusicPcm(short[] pcm, int frames) {
        return nativePushMusicPcm(pcm, frames) == frames;
    }

    public static native boolean nativeStart();
    public static native void nativeStop();
    public static native void nativeClose();

    public static native void nativeSetKaraokeEnabled(boolean enabled);
    public static native void nativeSetInputChannelMode(int mode);
    /** Controls optional 2nd USB mic input and zero-latency stereo output pan (-1=L, 0=C, +1=R). */
    public static native void nativeSetMic2AndPan(boolean mic2Enabled, float mic2GainDb, float outputPan);
    /** Returns [in2Peak, in2Rms, gate2Open ? 1 : 0, mic2Active ? 1 : 0]. */
    public static native void nativeGetMic2Meters(float[] out4);
    public static native void nativeSetVocalParams(
        boolean bypassDsp, float micGainDb, float masterGainDb, float dryGainDb,
        float reverbWet, float reverbRoom,
        float slapbackWet, float slapDelayMs, float slapFeedback,
        float hpfHz, float gateThrDb, boolean gateEnabled,
        float eqPresDb, float eqAirDb,
        boolean compEnabled, float compThrDb, float compRatio, float compMakeupDb,
        boolean musicFriendly, boolean howlGuardOn
    );
    /**
     * Car-cabin anti-feedback A/B controls (all zero added latency).
     * @param freqShiftMode  0 = OFF, 1 = full-band, 2 = split-band (only >1.1 kHz shifted; F0 pitch kept)
     * @param freqShiftHz    SSB shift, 0.5 .. 12 Hz (default 4)
     * @param afsEnabled     automatic dynamic notch feedback suppressor (8 dynamic notches)
     * @param cabinLpfOn     cabin low-pass (tweeter-to-mic howl), default on
     * @param cabinLpfHz     cabin low-pass corner, 2000 .. 18000 Hz (default 7000)
     * @param polarityInvert flip mic polarity (ramped, click-free)
     */
    public static native void nativeSetAntiFeedbackParams(
        int freqShiftMode, float freqShiftHz, boolean afsEnabled,
        boolean cabinLpfOn, float cabinLpfHz, boolean polarityInvert
    );
    /** Clears every AFS notch (static + dynamic). Safe while audio runs. */
    public static native void nativeResetAfsNotches();
    /** e.g. "0 notches" or "2 notches: 215Hz(-9dB), 3180Hz(-12dB)" (+ " [AFS off]" when disabled). */
    public static native String nativeGetAfsStatus();

    public static native void nativePanicMute();
    public static native void nativeResetHowl();

    public static native void nativeGetMeters(float[] out20);
    public static native String nativeGetTelemetryJson();

    public static native String nativeRunSingleLatencyTest(
        int signalType, double distMeters, double cabinTempC,
        int chanMask, float txGainDb, double maxLagMs
    );

    public static native float[] nativeGenerateSignal(int signalType, double fs);

    public static native String nativeAnalyzeExternalCapture(
        float[] rx, float[] ref, double fs, int preRoll,
        int signalType, double maxLagMs, double rtOffsetMs,
        double lOutRepMs, double lInRepMs, double distMeters, double cabinTempC,
        double burstMs, int xrunDelta
    );

    public static native void nativePrepareJavaVocal(double fs);
    public static native void nativeProcessJavaVocal(float[] monoBuf, int count);

    public static native String nativeRunDigitalSelfTest();
    public static native int nativeReattachUsbDriver(int fd, int ifaceNum);
    public static native boolean nativeHasMMapApi();
    // ---------------- Live vocal remover (separate 48 kHz replay path; 0 ms added to F1) ----------------

    /** Clears all STFT / mask / mono-guard state (keeps the slider position). */
    public static native void nativeVocalRemoverReset();
    /** Removal amount 0..100 % (0 = exact delayed original; lock-free, any thread). */
    public static native void nativeVocalRemoverSetPct(float pct);
    /**
     * Processes interleaved 48 kHz stereo PCM16. Accepts any chunk size (e.g. 480 frames); output lags
     * the input by 1536 frames (+ hop accumulation). outStereo should hold >= inFrames + 512 frames.
     * @return number of stereo frames written to outStereo
     */
    public static native int nativeVocalRemoverProcess(short[] inStereo, int inFrames, short[] outStereo);
    /** True while the mono safeguard bypasses removal (source is effectively mono). */
    public static native boolean nativeVocalRemoverIsMonoBypassed();
}
