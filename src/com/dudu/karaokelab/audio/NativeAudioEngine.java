package com.dudu.karaokelab.audio;

public class NativeAudioEngine {
    static {
        System.loadLibrary("karaokelab");
    }

    public static native boolean nativeOpen(
        int backend, int topology, int perfMode, int sharingMode, int mmapPolicy,
        int inputPreset, int outputUsage, int sampleRate, int format,
        int inChannels, int outChannels, int bufferBursts,
        int inDeviceId, int outDeviceId, boolean autoTuneXruns,
        int usbFd, int usbInEp, int usbInMaxPkt, int usbInCh, int usbInSubframe,
        int usbInRate, int usbInPktsPerUrb, int usbInNumUrbs, boolean usbReapInCb,
        int usbOutEp, int usbOutMaxPkt, int usbOutCh, int usbOutSubframe, int usbOutRate
    );

    public static boolean open(EngineConfig c) {
        return nativeOpen(
            c.backend, c.topology, c.perfMode, c.sharingMode, c.mmapPolicy,
            c.inputPreset, c.outputUsage, c.sampleRate, c.format,
            c.inChannels, c.outChannels, c.bufferBursts,
            c.inDeviceId, c.outDeviceId, c.autoTuneXruns,
            c.usbFd, c.usbInEp, c.usbInMaxPkt, c.usbInChannels, c.usbInSubframeBytes,
            c.usbInSampleRate, c.usbInPktsPerUrb, c.usbInNumUrbs, c.usbReapInCallback,
            c.usbOutEp, c.usbOutMaxPkt, c.usbOutChannels, c.usbOutSubframeBytes, c.usbOutSampleRate
        );
    }

    public static native boolean nativeStart();
    public static native void nativeStop();
    public static native void nativeClose();

    public static native void nativeSetKaraokeEnabled(boolean enabled);
    public static native void nativeSetVocalParams(
        boolean bypassDsp, float micGainDb, float masterGainDb,
        float reverbWet, float slapbackWet, float hpfHz,
        float gateThrDb, boolean gateEnabled,
        float eqPresDb, float eqAirDb,
        boolean musicFriendly, boolean howlGuardOn
    );
    public static native void nativePanicMute();
    public static native void nativeResetHowl();

    public static native void nativeGetMeters(float[] out16);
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
}
