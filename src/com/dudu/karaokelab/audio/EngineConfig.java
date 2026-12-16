package com.dudu.karaokelab.audio;

public class EngineConfig {
    // Backend types (must match cpp/audio_common.h BackendType)
    public static final int BACKEND_AAUDIO = 0;
    public static final int BACKEND_OPENSL = 1;
    public static final int BACKEND_USB_UAC_TO_AAUDIO = 2;
    public static final int BACKEND_USB_UAC_DUPLEX = 3;
    public static final int BACKEND_JAVA_FAST = 4;

    // Topology
    public static final int TOPO_DUAL_CALLBACK = 0;
    public static final int TOPO_FULL_DUPLEX = 1;

    // AAudio performance modes
    public static final int PERF_NONE = 10;
    public static final int PERF_LOW_LATENCY = 12;

    // AAudio sharing modes
    public static final int SHARING_EXCLUSIVE = 0;
    public static final int SHARING_SHARED = 1;

    // AAudio MMAP policies (AAudioTesting.h)
    public static final int MMAP_NEVER = 1;
    public static final int MMAP_AUTO = 2;
    public static final int MMAP_ALWAYS = 3;

    // Input presets (AAudio / MediaRecorder.AudioSource)
    public static final int PRESET_GENERIC = 1;
    public static final int PRESET_CAMCORDER = 5;
    public static final int PRESET_VOICE_RECOGNITION = 6;
    public static final int PRESET_VOICE_COMMUNICATION = 7;
    public static final int PRESET_UNPROCESSED = 9;
    public static final int PRESET_VOICE_PERFORMANCE = 10;

    // Output usages (AAudio / AudioAttributes)
    public static final int USAGE_MEDIA = 1;
    public static final int USAGE_NAV_GUIDANCE = 12;
    public static final int USAGE_SONIFICATION = 13;
    public static final int USAGE_GAME = 14;

    // Formats
    public static final int FORMAT_I16 = 1;
    public static final int FORMAT_FLOAT = 2;

    public int backend = BACKEND_AAUDIO;
    public int topology = TOPO_DUAL_CALLBACK;
    public int perfMode = PERF_LOW_LATENCY;
    public int sharingMode = SHARING_EXCLUSIVE;
    public int mmapPolicy = MMAP_AUTO;
    public int inputPreset = PRESET_VOICE_PERFORMANCE;
    public int outputUsage = USAGE_GAME;
    public int sampleRate = 0;       // 0 = native/unspecified
    public int format = FORMAT_FLOAT;
    public int inChannels = 1;
    public int outChannels = 2;
    public int bufferBursts = 2;
    public int inDeviceId = 0;       // 0 = default
    public int outDeviceId = 0;      // 0 = default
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
    public int usbInPktsPerUrb = 1;
    public int usbInNumUrbs = 12;

    public int usbOutEp = 0;
    public int usbOutMaxPkt = 0;
    public int usbOutChannels = 2;
    public int usbOutSubframeBytes = 2;
    public int usbOutSampleRate = 48000;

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
        c.format = format;
        c.inChannels = inChannels;
        c.outChannels = outChannels;
        c.bufferBursts = bufferBursts;
        c.inDeviceId = inDeviceId;
        c.outDeviceId = outDeviceId;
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
        c.usbInPktsPerUrb = usbInPktsPerUrb;
        c.usbInNumUrbs = usbInNumUrbs;
        c.usbOutEp = usbOutEp;
        c.usbOutMaxPkt = usbOutMaxPkt;
        c.usbOutChannels = usbOutChannels;
        c.usbOutSubframeBytes = usbOutSubframeBytes;
        c.usbOutSampleRate = usbOutSampleRate;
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
            case USAGE_GAME: return "GAME";
            case USAGE_NAV_GUIDANCE: return "NAV";
            case USAGE_SONIFICATION: return "SONIF";
            default: return "U" + u;
        }
    }

    public static String mmapName(int m) {
        switch (m) {
            case MMAP_NEVER: return "NEVER";
            case MMAP_AUTO: return "AUTO";
            case MMAP_ALWAYS: return "ALWAYS";
            default: return "M" + m;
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
        }
        if (backend != BACKEND_USB_UAC_TO_AAUDIO && backend != BACKEND_USB_UAC_DUPLEX) {
            sb.append("·").append(presetName(inputPreset));
        }
        if (backend != BACKEND_USB_UAC_DUPLEX) {
            sb.append("·").append(usageName(outputUsage));
        }
        sb.append("·").append(sampleRate == 0 ? "nat" : (sampleRate / 1000) + "k");
        sb.append("·b").append(bufferBursts);
        if (ak7739Bypass) sb.append("·DSP0");
        return sb.toString();
    }
}
