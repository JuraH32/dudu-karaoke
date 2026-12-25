package com.dudu.karaokelab.audio;

public class EngineConfig {
    public static final int BACKEND_AAUDIO = 0;
    public static final int BACKEND_OPENSL = 1;
    public static final int BACKEND_USB_UAC_TO_AAUDIO = 2;
    public static final int BACKEND_USB_UAC_DUPLEX = 3;
    public static final int BACKEND_JAVA_FAST = 4;

    public static final int TOPO_DUAL_CALLBACK = 0;
    public static final int TOPO_FULL_DUPLEX = 1;

    public static final int PERF_NONE = 10;
    public static final int PERF_LOW_LATENCY = 12;

    public static final int SHARING_EXCLUSIVE = 0;
    public static final int SHARING_SHARED = 1;

    public static final int MMAP_NEVER = 1;
    public static final int MMAP_AUTO = 2;
    public static final int MMAP_ALWAYS = 3;

    public static final int PRESET_GENERIC = 1;
    public static final int PRESET_CAMCORDER = 5;
    public static final int PRESET_VOICE_RECOGNITION = 6;
    public static final int PRESET_VOICE_COMMUNICATION = 7;
    public static final int PRESET_UNPROCESSED = 9;
    public static final int PRESET_VOICE_PERFORMANCE = 10;

    public static final int USAGE_MEDIA = 1;
    public static final int USAGE_ALARM = 4;
    public static final int USAGE_NOTIFICATION = 5;
    public static final int USAGE_NAV_GUIDANCE = 12;
    public static final int USAGE_SONIFICATION = 13;
    public static final int USAGE_GAME = 14;

    // OpenSL ES stream types (SL_ANDROID_STREAM_*)
    public static final int SL_STREAM_VOICE = 0;
    public static final int SL_STREAM_SYSTEM = 1;
    public static final int SL_STREAM_RING = 2;
    public static final int SL_STREAM_MEDIA = 3;
    public static final int SL_STREAM_ALARM = 4;
    public static final int SL_STREAM_NOTIFICATION = 5;

    public static final int FORMAT_I16 = 1;
    public static final int FORMAT_FLOAT = 2;

    // Input channel mixing mode
    public static final int CH_MODE_AUTO = 0;
    public static final int CH_MODE_L = 1;
    public static final int CH_MODE_R = 2;
    public static final int CH_MODE_SUM = 3;

    public int backend = BACKEND_AAUDIO;
    public int topology = TOPO_DUAL_CALLBACK;
    public int perfMode = PERF_LOW_LATENCY;
    public int sharingMode = SHARING_EXCLUSIVE;
    public int mmapPolicy = MMAP_AUTO;
    public int inputPreset = PRESET_VOICE_PERFORMANCE;
    public int outputUsage = USAGE_NAV_GUIDANCE; // STREAM_SYSTEM in STRATEGY_MEDIA -> independent of Spotify STREAM_MUSIC!
    public int sampleRate = 0;
    public int nativeRate = 48000;
    public int nativeBurst = 192;
    public int openSlStreamType = SL_STREAM_MEDIA;
    public int format = FORMAT_FLOAT;
    public int inChannels = 1;
    public int outChannels = 2;
    public int inputChannelMode = CH_MODE_AUTO;
    public int bufferBursts = 1; // Proven 0-xrun & 28 ms lower latency on DUDU7!
    /** E2: >0 = explicit AAudio OUT buffer size in frames, honoured exactly (no 2x FastMixer clamp). */
    public int bufferFrames = 0;
    /** E2: true = honour bufferBursts exactly (explicit 1x burst soak testing); false = implicit 1x clamps to 2x on FastMixer. */
    public boolean exactBufferBursts = false;
    public int inDeviceId = 0;
    public int outDeviceId = 0;
    public float ringMarginMs = 1.0f;
    public String inDeviceLabel = "Default";
    public String outDeviceLabel = "Default";
    public boolean autoTuneXruns = false;
    public boolean usbReapInCallback = true;
    public boolean ak7739Bypass = false;

    // Direct USB UAC fields populated when claiming USB device
    public int usbFd = -1;
    public int usbInEp = 0;
    public int usbInMaxPkt = 0;
    public int usbInChannels = 1;
    public int usbInSubframeBytes = 2;
    public int usbInSampleRate = 48000;
    public int usbInBInterval = 1;
    public boolean usbIsUac2 = false;

    public int usbOutEp = 0;
    public int usbOutMaxPkt = 0;
    public int usbOutChannels = 2;
    public int usbOutSubframeBytes = 2;
    public int usbOutSampleRate = 48000;
    public int usbOutBInterval = 1;

    // Secondary Direct USB UAC capture input (optional Dual USB Mic)
    public int usb2Fd = -1;
    public int usb2InEp = 0;
    public int usb2InMaxPkt = 0;
    public int usb2InChannels = 1;
    public int usb2InSubframeBytes = 2;
    public int usb2InSampleRate = 48000;
    public int usb2InBInterval = 1;
    public boolean usb2IsUac2 = false;

    public EngineConfig copy() {
        EngineConfig c = new EngineConfig();
        c.backend = backend;
        c.topology = topology;
        c.perfMode = perfMode;
        c.sharingMode = sharingMode;
        c.mmapPolicy = mmapPolicy;
        c.inputPreset = inputPreset;
        c.outputUsage = outputUsage;
        c.sampleRate = sampleRate;
        c.nativeRate = nativeRate;
        c.nativeBurst = nativeBurst;
        c.openSlStreamType = openSlStreamType;
        c.format = format;
        c.inChannels = inChannels;
        c.outChannels = outChannels;
        c.inputChannelMode = inputChannelMode;
        c.bufferBursts = bufferBursts;
        c.bufferFrames = bufferFrames;
        c.exactBufferBursts = exactBufferBursts;
        c.inDeviceId = inDeviceId;
        c.outDeviceId = outDeviceId;
        c.ringMarginMs = ringMarginMs;
        c.inDeviceLabel = inDeviceLabel;
        c.outDeviceLabel = outDeviceLabel;
        c.autoTuneXruns = autoTuneXruns;
        c.usbReapInCallback = usbReapInCallback;
        c.ak7739Bypass = ak7739Bypass;
        c.usbFd = usbFd;
        c.usbInEp = usbInEp;
        c.usbInMaxPkt = usbInMaxPkt;
        c.usbInChannels = usbInChannels;
        c.usbInSubframeBytes = usbInSubframeBytes;
        c.usbInSampleRate = usbInSampleRate;
        c.usbInBInterval = usbInBInterval;
        c.usbIsUac2 = usbIsUac2;
        c.usbOutEp = usbOutEp;
        c.usbOutMaxPkt = usbOutMaxPkt;
        c.usbOutChannels = usbOutChannels;
        c.usbOutSubframeBytes = usbOutSubframeBytes;
        c.usbOutSampleRate = usbOutSampleRate;
        c.usbOutBInterval = usbOutBInterval;
        c.usb2Fd = usb2Fd;
        c.usb2InEp = usb2InEp;
        c.usb2InMaxPkt = usb2InMaxPkt;
        c.usb2InChannels = usb2InChannels;
        c.usb2InSubframeBytes = usb2InSubframeBytes;
        c.usb2InSampleRate = usb2InSampleRate;
        c.usb2InBInterval = usb2InBInterval;
        c.usb2IsUac2 = usb2IsUac2;
        return c;
    }

    public static String backendName(int b) {
        switch (b) {
            case BACKEND_AAUDIO: return "AAudio";
            case BACKEND_OPENSL: return "OpenSL";
            case BACKEND_USB_UAC_TO_AAUDIO: return "USB-UAC→AAudio";
            case BACKEND_USB_UAC_DUPLEX: return "USB-UAC Duplex";
            case BACKEND_JAVA_FAST: return "Java Fast";
            default: return "Unknown(" + b + ")";
        }
    }

    public static String presetName(int p) {
        switch (p) {
            case PRESET_GENERIC: return "MIC";
            case PRESET_CAMCORDER: return "CAMCORDER";
            case PRESET_VOICE_RECOGNITION: return "VOICE_REC";
            case PRESET_VOICE_COMMUNICATION: return "VOICE_COMM";
            case PRESET_UNPROCESSED: return "UNPROC";
            case PRESET_VOICE_PERFORMANCE: return "VOICE_PERF";
            default: return "P" + p;
        }
    }

    public static String usageName(int u) {
        switch (u) {
            case USAGE_MEDIA: return "MEDIA";
            case USAGE_ALARM: return "ALARM";
            case USAGE_NOTIFICATION: return "NOTIF";
            case USAGE_GAME: return "GAME";
            case USAGE_NAV_GUIDANCE: return "NAV";
            case USAGE_SONIFICATION: return "SONIF";
            default: return "U" + u;
        }
    }

    public static String slStreamName(int s) {
        switch (s) {
            case SL_STREAM_VOICE: return "VOICE";
            case SL_STREAM_SYSTEM: return "SYS";
            case SL_STREAM_RING: return "RING";
            case SL_STREAM_MEDIA: return "MEDIA";
            case SL_STREAM_ALARM: return "ALARM";
            case SL_STREAM_NOTIFICATION: return "NOTIF";
            default: return "S" + s;
        }
    }

    public String shortSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append(backendName(backend));
        if (backend == BACKEND_AAUDIO) {
            sb.append("·").append(sharingMode == SHARING_EXCLUSIVE ? "Excl" : "Shrd");
            if (perfMode == PERF_NONE) sb.append("·PerfNONE");
            if (mmapPolicy == MMAP_NEVER) sb.append("·NoMMAP");
            else if (mmapPolicy == MMAP_ALWAYS) sb.append("·MMAP!");
            if (topology == TOPO_FULL_DUPLEX) sb.append("·FD");
        } else if (backend == BACKEND_OPENSL) {
            sb.append("·").append(slStreamName(openSlStreamType));
        }
        if (backend != BACKEND_USB_UAC_TO_AAUDIO && backend != BACKEND_USB_UAC_DUPLEX) {
            sb.append("·").append(presetName(inputPreset));
        }
        if (backend != BACKEND_USB_UAC_DUPLEX && backend != BACKEND_OPENSL) {
            sb.append("·").append(usageName(outputUsage));
        }
        sb.append("·").append(sampleRate == 0 ? "nat" : (sampleRate / 1000) + "k");
        sb.append("·b").append(bufferBursts);
        if (bufferFrames > 0) sb.append("·").append(bufferFrames).append("fr!");
        else if (exactBufferBursts) sb.append("!");
        if (ak7739Bypass) sb.append("·DSP0");
        return sb.toString();
    }
}
