package com.dudu.karaokelab.usb;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.util.Log;
import com.dudu.karaokelab.audio.EngineConfig;
import com.dudu.karaokelab.audio.NativeAudioEngine;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Unrooted USB Audio Class (UAC1 / UAC2) descriptor parser, smart mic scorer (avoids DVR cams!),
 * capture Feature Unit unmute/gain/AGC initializer, and direct usbdevfs interface claimer.
 */
public class UsbAudioHelper {
    private static final String TAG = "UsbAudioHelper";
    public static final String ACTION_USB_PERMISSION = "com.dudu.karaokelab.USB_PERMISSION";
    private static final String PREFS = "dudu_karaoke_usb";
    private static final String KEY_PREFERRED_DEV = "preferred_vid_pid";

    public static class StreamAlt {
        public int ifaceNum;
        public int altSetting;
        public boolean isInput;
        public boolean isUac2;
        public int channels;
        public int subframeBytes;
        public int bitResolution;
        public int endpointAddr;
        public int maxPacketSize;
        public int bInterval;
        public int syncType;
        public int terminalLink;
        public int clockSourceId;
        public boolean epRateControlSupported;
        public List<Integer> discreteRates = new ArrayList<>();
        public int minRate = 0, maxRate = 0;

        public int chooseRate(int preferred) {
            if (!discreteRates.isEmpty()) {
                if (discreteRates.contains(preferred)) return preferred;
                if (discreteRates.contains(48000)) return 48000;
                if (discreteRates.contains(44100)) return 44100;
                return discreteRates.get(discreteRates.size() - 1);
            }
            if (minRate > 0 && maxRate >= minRate) {
                if (preferred >= minRate && preferred <= maxRate) return preferred;
                if (48000 >= minRate && 48000 <= maxRate) return 48000;
                return maxRate;
            }
            return preferred > 0 ? preferred : 48000;
        }

        public String summary() {
            return (isInput ? "IN" : "OUT") + " if" + ifaceNum + "/alt" + altSetting
                + (isUac2 ? " UAC2" : " UAC1")
                + " ep=0x" + Integer.toHexString(endpointAddr)
                + " " + channels + "ch " + (subframeBytes * 8) + "b"
                + " maxPkt=" + maxPacketSize + " int=" + bInterval
                + " rates=" + (discreteRates.isEmpty() ? (minRate + "-" + maxRate) : discreteRates.toString());
        }
    }

    public static class ParsedUsbAudio {
        public UsbDevice device;
        public boolean isUac2;
        public int acIfaceNum = -1;
        public List<StreamAlt> inputs = new ArrayList<>();
        public List<StreamAlt> outputs = new ArrayList<>();
        public List<Integer> featureUnits = new ArrayList<>();
        // Graph maps to trace capture Feature Unit (OT -> bSourceID -> FU)
        public Map<Integer, Integer> unitToSource = new HashMap<>();
        public Map<Integer, Integer> terminalToClock = new HashMap<>();
        public Map<Integer, Integer> selectorToClock = new HashMap<>();
        /** wTerminalType of every Input/Output Terminal (0x0101 = USB streaming). */
        public Map<Integer, Integer> terminalTypes = new HashMap<>();
        public Set<Integer> outputTerminals = new HashSet<>();
        public int firstClockSourceId = -1;
        public String rawHexSnippet = "";

        public static final int TT_USB_STREAMING = 0x0101;

        /**
         * Returns the Feature Unit on the capture chain feeding the IN streaming Output Terminal, or -1.
         * SAFETY: there is deliberately NO fallback to "the first Feature Unit". On e.g. TI PCM2902
         * (08bb:2902) the only FU (#3) sits on the playback chain and controls DAC volume/mute; writing
         * mic gain/unmute to it can blast headphone/AUX OUT to 0 dB. An FU is only returned if it is
         * reached by walking bSourceID back from the capture terminal AND is not on any playback chain.
         */
        public int findCaptureFeatureUnit(int streamingOutputTerminalId) {
            if (streamingOutputTerminalId <= 0 || !outputTerminals.contains(streamingOutputTerminalId)) return -1;
            Integer otType = terminalTypes.get(streamingOutputTerminalId);
            if (otType != null && otType != TT_USB_STREAMING) return -1; // not a capture (USB-streaming) OT
            Set<Integer> playback = playbackChainUnits();
            int cur = streamingOutputTerminalId;
            for (int depth = 0; depth < 8; depth++) {
                Integer src = unitToSource.get(cur);
                if (src == null || src == cur) break;
                if (featureUnits.contains(src)) return playback.contains(src) ? -1 : src;
                cur = src;
            }
            return -1;
        }

        /** Every unit reachable (via bSourceID) from a non-streaming Output Terminal = speaker/headphone/line-out. */
        public Set<Integer> playbackChainUnits() {
            Set<Integer> out = new HashSet<>();
            for (int ot : outputTerminals) {
                Integer type = terminalTypes.get(ot);
                if (type == null || type == TT_USB_STREAMING) continue;
                int cur = ot;
                for (int depth = 0; depth < 8; depth++) {
                    Integer src = unitToSource.get(cur);
                    if (src == null || !out.add(src)) break;
                    cur = src;
                }
            }
            return out;
        }

        public StreamAlt pickBestInput(int preferredRate) {
            StreamAlt best = null;
            int bestScore = -1;
            for (StreamAlt a : inputs) {
                int score = 0;
                if (a.subframeBytes == 2) score += 20;
                else if (a.subframeBytes == 3) score += 15;
                if (a.channels == 1) score += 10;
                else if (a.channels == 2) score += 9;
                if (a.chooseRate(preferredRate) == 48000) score += 25;
                else if (a.chooseRate(preferredRate) == 44100) score += 15;
                if (score > bestScore) { bestScore = score; best = a; }
            }
            return best;
        }

        public StreamAlt pickBestOutput(int preferredRate) {
            StreamAlt best = null;
            int bestScore = -1;
            for (StreamAlt a : outputs) {
                int score = 0;
                if (a.subframeBytes == 2) score += 20;
                if (a.channels == 2) score += 15;
                if (a.chooseRate(preferredRate) == 48000) score += 25;
                if (score > bestScore) { bestScore = score; best = a; }
            }
            return best;
        }
    }

    private final Context ctx;
    private final UsbManager usbManager;
    private final SharedPreferences prefs;
    private final Object claimLock = new Object();

    private UsbDeviceConnection activeConn;
    private UsbDevice activeDevice;
    private int activeAcIfaceNum = -1;
    private int activeCaptureFuId = -1;
    private boolean activeIsUac2 = false;
    private int activeCaptureChannels = 1;
    private volatile float hwGainMinDb = -20f, hwGainMaxDb = 20f, hwGainCurDb = 0f;
    private volatile boolean hwGainSupported = false;
    private volatile boolean hwBoostSupported = false;
    private volatile boolean hwBoostEnabled = false;
    private final List<UsbInterface> claimedInterfaces = new ArrayList<>();

    // Secondary capture slot (optional 2nd USB mic on another port, tracked by getDeviceName())
    private UsbDeviceConnection activeConn2;
    private UsbDevice activeDevice2;
    private int activeAcIfaceNum2 = -1;
    private int activeCaptureFuId2 = -1;
    private boolean activeIsUac2_2 = false;
    private int activeCaptureChannels2 = 1;
    private volatile float hwGainMinDb2 = -20f, hwGainMaxDb2 = 20f, hwGainCurDb2 = 0f;
    private volatile boolean hwGainSupported2 = false;
    private volatile boolean hwBoostSupported2 = false;
    private volatile boolean hwBoostEnabled2 = false;
    private final List<UsbInterface> claimedInterfaces2 = new ArrayList<>();

    public UsbAudioHelper(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.usbManager = (UsbManager) this.ctx.getSystemService(Context.USB_SERVICE);
        this.prefs = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String deviceKey(UsbDevice d) {
        return String.format(Locale.US, "%04X:%04X", d.getVendorId(), d.getProductId());
    }

    public void setPreferredDevice(UsbDevice d) {
        if (d != null) prefs.edit().putString(KEY_PREFERRED_DEV, deviceKey(d)).apply();
    }

    public String getPreferredDeviceKey() {
        return prefs.getString(KEY_PREFERRED_DEV, "");
    }

    /**
     * P0-6: Lists all USB Audio devices sorted by mic suitability score
     * (penalizes DVR/dashcam USB_CLASS_VIDEO devices, boosts mic/wireless/karaoke names & saved choice!).
     */
    public List<UsbDevice> listAudioDevices() {
        List<UsbDevice> out = new ArrayList<>();
        if (usbManager == null) return out;
        for (UsbDevice d : usbManager.getDeviceList().values()) {
            if (isUsbAudioDevice(d)) out.add(d);
        }
        String saved = getPreferredDeviceKey();
        Collections.sort(out, (a, b) -> Integer.compare(scoreDevice(b, saved), scoreDevice(a, saved)));
        return out;
    }

    public UsbDevice pickBestMicDevice() {
        List<UsbDevice> list = listAudioDevices();
        return list.isEmpty() ? null : list.get(0);
    }

    /** Returns the highest-scoring USB audio device distinct from primary (by device path), or null. */
    public UsbDevice pickSecondaryMicDevice(UsbDevice primary) {
        if (primary == null) return null;
        String primName = primary.getDeviceName();
        for (UsbDevice d : listAudioDevices()) {
            if (d.getDeviceName().equals(primName)) continue;
            if (hasAudioInInterface(d)) return d;
        }
        return null;
    }

    private static boolean hasAudioInInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface ifc = d.getInterface(i);
            if (ifc.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO && ifc.getInterfaceSubclass() == 2) {
                for (int e = 0; e < ifc.getEndpointCount(); e++) {
                    if (ifc.getEndpoint(e).getDirection() == UsbConstants.USB_DIR_IN
                        && ifc.getEndpoint(e).getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public UsbDevice getActiveDevice2() {
        synchronized (claimLock) { return activeDevice2; }
    }

    public String getSecondaryDeviceLabel() {
        synchronized (claimLock) {
            if (activeDevice2 == null) return "none";
            String name = activeDevice2.getProductName() != null ? activeDevice2.getProductName() : deviceKey(activeDevice2);
            return name + (hwGainSupported2 ? String.format(Locale.US, " (PGA %.0f dB)", hwGainCurDb2) : "");
        }
    }

    public int scoreDevice(UsbDevice d, String savedKey) {
        int score = 10;
        if (!savedKey.isEmpty() && savedKey.equals(deviceKey(d))) score += 100;
        boolean hasVideo = false;
        boolean hasAudioInEp = false;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface ifc = d.getInterface(i);
            if (ifc.getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) hasVideo = true;
            if (ifc.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO && ifc.getInterfaceSubclass() == 2) {
                for (int e = 0; e < ifc.getEndpointCount(); e++) {
                    if (ifc.getEndpoint(e).getDirection() == UsbConstants.USB_DIR_IN
                        && ifc.getEndpoint(e).getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
                        hasAudioInEp = true;
                    }
                }
            }
        }
        if (hasVideo) score -= 50; // Penalize USB DVR dashcams & 360 cameras!
        if (hasAudioInEp) score += 20;
        String name = ((d.getProductName() != null ? d.getProductName() : "") + " "
            + (d.getManufacturerName() != null ? d.getManufacturerName() : "")).toLowerCase(Locale.US);
        if (name.matches(".*(mic|wireless|karaoke|uhf|receiver|ktv|rode|fifine|yeti|shure|boya|dji|lark|c-media|pnp).*")) {
            score += 30;
        }
        return score;
    }

    public static boolean isUsbAudioDevice(UsbDevice d) {
        if (d.getDeviceClass() == UsbConstants.USB_CLASS_AUDIO) return true;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            if (d.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO) return true;
        }
        return false;
    }

    public boolean hasPermission(UsbDevice d) {
        return usbManager != null && d != null && usbManager.hasPermission(d);
    }

    public void requestPermission(UsbDevice d) {
        if (usbManager == null || d == null) return;
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(ctx.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 1001, intent, flags);
        usbManager.requestPermission(d, pi);
    }

    public ParsedUsbAudio inspectDevice(UsbDevice d) {
        ParsedUsbAudio p = new ParsedUsbAudio();
        p.device = d;
        if (usbManager == null || d == null || !usbManager.hasPermission(d)) return p;
        UsbDeviceConnection conn = usbManager.openDevice(d);
        if (conn == null) return p;
        try {
            byte[] raw = conn.getRawDescriptors();
            if (raw != null) parseRawDescriptors(raw, p);
        } finally {
            conn.close();
        }
        return p;
    }

    public static void parseRawDescriptors(byte[] d, ParsedUsbAudio p) {
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < Math.min(d.length, 160); i++) {
            hex.append(String.format("%02X ", d[i] & 0xFF));
        }
        p.rawHexSnippet = hex.toString().trim();

        int curIfNum = -1, curAlt = 0, curClass = 0, curSub = 0, curProto = 0;
        StreamAlt curStream = null;
        boolean curFormatIsPcm = true;
        int i = 0;
        while (i + 1 < d.length) {
            int len = d[i] & 0xFF;
            int type = d[i + 1] & 0xFF;
            if (len < 2 || i + len > d.length) break;

            if (type == 0x04 && len >= 9) { // INTERFACE
                curIfNum = d[i + 2] & 0xFF;
                curAlt = d[i + 3] & 0xFF;
                curClass = d[i + 5] & 0xFF;
                curSub = d[i + 6] & 0xFF;
                curProto = d[i + 7] & 0xFF;
                curStream = null;
                curFormatIsPcm = true;
                if (curClass == 1 && curSub == 1) {
                    p.acIfaceNum = curIfNum;
                    if (curProto == 0x20) p.isUac2 = true;
                } else if (curClass == 1 && curSub == 2 && curAlt > 0) {
                    curStream = new StreamAlt();
                    curStream.ifaceNum = curIfNum;
                    curStream.altSetting = curAlt;
                    curStream.isUac2 = (curProto == 0x20) || p.isUac2;
                }
            } else if (type == 0x24 && curClass == 1 && curSub == 1 && len >= 4) { // AC CS_INTERFACE
                int sub = d[i + 2] & 0xFF;
                if (sub == 0x01 && len >= 5) { // HEADER
                    int bcd = (d[i + 3] & 0xFF) | ((d[i + 4] & 0xFF) << 8);
                    if (bcd >= 0x0200) p.isUac2 = true;
                } else if (sub == 0x02 && len >= 6) { // INPUT_TERMINAL (wTerminalType = d[4..5])
                    int tid = d[i + 3] & 0xFF;
                    p.terminalTypes.put(tid, (d[i + 4] & 0xFF) | ((d[i + 5] & 0xFF) << 8));
                    if (p.isUac2 && len >= 8) p.terminalToClock.put(tid, d[i + 7] & 0xFF);
                } else if (sub == 0x03 && len >= 8) { // OUTPUT_TERMINAL (UAC1 & UAC2 bSourceID = d[7])
                    int tid = d[i + 3] & 0xFF;
                    p.outputTerminals.add(tid);
                    p.terminalTypes.put(tid, (d[i + 4] & 0xFF) | ((d[i + 5] & 0xFF) << 8));
                    p.unitToSource.put(tid, d[i + 7] & 0xFF);
                    if (p.isUac2 && len >= 9) p.terminalToClock.put(tid, d[i + 8] & 0xFF);
                } else if (sub == 0x05 && len >= 6) { // SELECTOR_UNIT
                    p.unitToSource.put(d[i + 3] & 0xFF, d[i + 5] & 0xFF);
                } else if (sub == 0x06 && len >= 5) { // FEATURE_UNIT
                    int fid = d[i + 3] & 0xFF;
                    p.featureUnits.add(fid);
                    p.unitToSource.put(fid, d[i + 4] & 0xFF);
                } else if (sub == 0x0A && len >= 6) { // UAC2 CLOCK_SOURCE
                    if (p.firstClockSourceId < 0) p.firstClockSourceId = d[i + 3] & 0xFF;
                } else if (sub == 0x0B && len >= 6) { // UAC2 CLOCK_SELECTOR
                    p.selectorToClock.put(d[i + 3] & 0xFF, d[i + 5] & 0xFF);
                }
            } else if (type == 0x24 && curClass == 1 && curSub == 2 && curStream != null && len >= 4) { // AS CS_INTERFACE
                int sub = d[i + 2] & 0xFF;
                if (sub == 0x01) { // AS_GENERAL
                    curStream.terminalLink = d[i + 3] & 0xFF;
                    if (!curStream.isUac2 && len >= 7) {
                        int fmtTag = (d[i + 5] & 0xFF) | ((d[i + 6] & 0xFF) << 8);
                        curFormatIsPcm = (fmtTag == 0x0001); // PCM only (skip IEEE_FLOAT/AC3)
                    } else if (curStream.isUac2 && len >= 11) {
                        int bmFormats = (d[i + 6] & 0xFF) | ((d[i + 7] & 0xFF) << 8);
                        curFormatIsPcm = ((bmFormats & 0x01) != 0);
                        curStream.channels = d[i + 10] & 0xFF;
                    }
                } else if (sub == 0x02) { // FORMAT_TYPE
                    int fmtType = d[i + 3] & 0xFF;
                    if (fmtType == 1) {
                        if (!curStream.isUac2 && len >= 8) {
                            curStream.channels = d[i + 4] & 0xFF;
                            curStream.subframeBytes = d[i + 5] & 0xFF;
                            curStream.bitResolution = d[i + 6] & 0xFF;
                            int samType = d[i + 7] & 0xFF;
                            if (samType == 0 && len >= 14) {
                                curStream.minRate = u24(d, i + 8);
                                curStream.maxRate = u24(d, i + 11);
                            } else {
                                for (int k = 0; k < samType && (i + 8 + k * 3 + 2) < i + len; k++) {
                                    curStream.discreteRates.add(u24(d, i + 8 + k * 3));
                                }
                            }
                        } else if (curStream.isUac2 && len >= 6) {
                            curStream.subframeBytes = d[i + 4] & 0xFF;
                            curStream.bitResolution = d[i + 5] & 0xFF;
                        }
                    }
                }
            } else if (type == 0x05 && curStream != null && len >= 7) { // ENDPOINT
                int epAddr = d[i + 2] & 0xFF;
                int attrs = d[i + 3] & 0xFF;
                if ((attrs & 0x03) == 0x01 && curFormatIsPcm) {
                    int usage = (attrs >> 4) & 0x03;
                    if (usage == 0 || usage == 2) {
                        int rawMax = (d[i + 4] & 0xFF) | ((d[i + 5] & 0xFF) << 8);
                        int pktBytes = rawMax & 0x7FF;
                        int mult = ((rawMax >> 11) & 0x03) + 1;
                        curStream.endpointAddr = epAddr;
                        curStream.isInput = (epAddr & 0x80) != 0;
                        curStream.syncType = (attrs >> 2) & 0x03;
                        curStream.maxPacketSize = pktBytes * mult;
                        curStream.bInterval = Math.max(1, d[i + 6] & 0xFF);
                        if (curStream.subframeBytes >= 2 && curStream.channels >= 1 && curStream.maxPacketSize > 0) {
                            if (curStream.isInput) p.inputs.add(curStream);
                            else p.outputs.add(curStream);
                        }
                    }
                }
            } else if (type == 0x25 && curStream != null && len >= 4) {
                if (!curStream.isUac2) curStream.epRateControlSupported = ((d[i + 3] & 0x01) != 0);
            }
            i += len;
        }

        for (StreamAlt a : p.inputs) resolveClock(a, p);
        for (StreamAlt a : p.outputs) resolveClock(a, p);
    }

    private static void resolveClock(StreamAlt a, ParsedUsbAudio p) {
        if (!a.isUac2) return;
        Integer cid = p.terminalToClock.get(a.terminalLink);
        if (cid != null && p.selectorToClock.containsKey(cid)) cid = p.selectorToClock.get(cid);
        a.clockSourceId = (cid != null) ? cid : p.firstClockSourceId;
    }

    private static int u24(byte[] d, int off) {
        return (d[off] & 0xFF) | ((d[off + 1] & 0xFF) << 8) | ((d[off + 2] & 0xFF) << 16);
    }

    public String claimAndConfigure(UsbDevice dev, EngineConfig cfg, boolean needOutput) {
        synchronized (claimLock) {
            return claimAndConfigureLocked(dev, cfg, needOutput);
        }
    }

    private String claimAndConfigureLocked(UsbDevice dev, EngineConfig cfg, boolean needOutput) {
        releaseClaimedLocked(true);
        claimedInterfaces.clear();
        if (usbManager == null || dev == null) return "No USB device";
        if (!usbManager.hasPermission(dev)) return "USB permission not granted yet";

        UsbDeviceConnection conn = usbManager.openDevice(dev);
        if (conn == null) return "UsbManager.openDevice() returned null";

        byte[] raw = conn.getRawDescriptors();
        if (raw == null) { conn.close(); return "Could not read USB descriptors"; }
        ParsedUsbAudio parsed = new ParsedUsbAudio();
        parsed.device = dev;
        parseRawDescriptors(raw, parsed);

        int prefRate = (cfg.sampleRate > 0) ? cfg.sampleRate : 48000;
        StreamAlt inAlt = parsed.pickBestInput(prefRate);
        if (inAlt == null) { conn.close(); return "USB device has no PCM AudioStreaming IN alt-setting"; }
        StreamAlt outAlt = needOutput ? parsed.pickBestOutput(prefRate) : null;
        if (needOutput && outAlt == null) { conn.close(); return "USB device has no PCM AudioStreaming OUT alt-setting"; }

        // Claim AudioControl interface (leave HID interfaces untouched!)
        UsbInterface acIf = findInterface(dev, parsed.acIfaceNum, 0);
        if (acIf != null) {
            if (!conn.claimInterface(acIf, true)) {
                conn.close();
                return "Failed to claim AudioControl interface " + parsed.acIfaceNum;
            }
            claimedInterfaces.add(acIf);
        }

        UsbInterface inZero = findInterface(dev, inAlt.ifaceNum, 0);
        UsbInterface inTarget = findInterface(dev, inAlt.ifaceNum, inAlt.altSetting);
        if (inTarget == null) {
            cleanupFailedClaim(conn);
            return "Android UsbInterface not found for IN if=" + inAlt.ifaceNum + " alt=" + inAlt.altSetting;
        }
        if (!conn.claimInterface(inZero != null ? inZero : inTarget, true)) {
            cleanupFailedClaim(conn);
            return "Failed to claim IN streaming interface";
        }
        claimedInterfaces.add(inZero != null ? inZero : inTarget);

        UsbInterface outTarget = null;
        if (outAlt != null) {
            UsbInterface outZero = findInterface(dev, outAlt.ifaceNum, 0);
            outTarget = findInterface(dev, outAlt.ifaceNum, outAlt.altSetting);
            if (outTarget == null || !conn.claimInterface(outZero != null ? outZero : outTarget, true)) {
                cleanupFailedClaim(conn);
                return "Failed to claim OUT streaming interface";
            }
            claimedInterfaces.add(outZero != null ? outZero : outTarget);
        }

        int chosenInRate = inAlt.chooseRate(prefRate);
        if (inAlt.isUac2 && inAlt.clockSourceId > 0) {
            List<Integer> uac2Rates = queryUac2Rates(conn, parsed.acIfaceNum, inAlt.clockSourceId);
            if (!uac2Rates.isEmpty()) {
                inAlt.discreteRates = uac2Rates;
                chosenInRate = inAlt.chooseRate(prefRate);
            }
            chosenInRate = setUac2ClockRateChecked(conn, parsed.acIfaceNum, inAlt.clockSourceId, chosenInRate, "IN");
        }

        // Activate IN alt-setting
        if (!conn.setInterface(inTarget)) {
            cleanupFailedClaim(conn);
            return "setInterface(IN alt=" + inAlt.altSetting + ") failed";
        }

        // UAC1: set endpoint sampling frequency AFTER setInterface (retry before if stalled)
        if (!inAlt.isUac2 && (inAlt.epRateControlSupported || inAlt.discreteRates.size() > 1 || inAlt.minRate > 0)) {
            int sr = setUac1EndpointRate(conn, inAlt.endpointAddr, chosenInRate);
            boolean inRateOk = sr >= 0;
            if (sr < 0) {
                boolean z = (inZero != null) && conn.setInterface(inZero);
                int sr2 = setUac1EndpointRate(conn, inAlt.endpointAddr, chosenInRate);
                inRateOk = sr2 >= 0;
                boolean back = conn.setInterface(inTarget);
                Log.w(TAG, "UAC1 IN rate retry: setInterface(alt0)=" + z + " SET_CUR=" + sr2
                    + " setInterface(IN alt=" + inAlt.altSetting + ")=" + back);
                if (!back) {
                    cleanupFailedClaim(conn);
                    return "setInterface(IN alt=" + inAlt.altSetting + ") failed after rate retry";
                }
            }
            chosenInRate = readBackUac1Rate(conn, inAlt.endpointAddr, chosenInRate, inRateOk, "IN");
        }

        // P1-2: Unmute, configure hardware PGA gain (with per-device persistence & unipolar 3.5mm mic default)
        // and C-Media/UAC1 +20 dB hardware Mic Boost (CS=0x07)!
        activeAcIfaceNum = Math.max(0, parsed.acIfaceNum);
        activeCaptureFuId = parsed.findCaptureFeatureUnit(inAlt.terminalLink);
        activeIsUac2 = parsed.isUac2;
        activeCaptureChannels = inAlt.channels;
        if (activeCaptureFuId < 0) {
            Log.w(TAG, "No Feature Unit proven on the capture terminal chain (OT=" + inAlt.terminalLink
                + ", FUs=" + parsed.featureUnits + ", playback-chain units=" + parsed.playbackChainUnits()
                + ") -> hasHwGain=false; NOT touching any Feature Unit (avoids DAC volume/mute blast)");
        }
        initCaptureFeatureUnit(conn, deviceKey(dev), activeAcIfaceNum, activeCaptureFuId, activeIsUac2, activeCaptureChannels);

        int chosenOutRate = chosenInRate;
        if (outAlt != null && outTarget != null) {
            chosenOutRate = outAlt.chooseRate(chosenInRate);
            if (outAlt.isUac2 && outAlt.clockSourceId > 0) {
                chosenOutRate = setUac2ClockRateChecked(conn, parsed.acIfaceNum, outAlt.clockSourceId, chosenOutRate, "OUT");
            }
            if (!conn.setInterface(outTarget)) {
                Log.e(TAG, "setInterface(OUT if=" + outAlt.ifaceNum + " alt=" + outAlt.altSetting + ") failed");
                cleanupFailedClaim(conn);
                return "setInterface(OUT alt=" + outAlt.altSetting + ") failed";
            }
            Log.i(TAG, "setInterface(OUT if=" + outAlt.ifaceNum + " alt=" + outAlt.altSetting + ") OK");
            if (!outAlt.isUac2 && (outAlt.epRateControlSupported || outAlt.discreteRates.size() > 1 || outAlt.minRate > 0)) {
                int sr = setUac1EndpointRate(conn, outAlt.endpointAddr, chosenOutRate);
                if (sr < 0) Log.w(TAG, "UAC1 OUT SET_CUR rate=" + chosenOutRate + " failed (" + sr + "); device may stay at its default rate");
                chosenOutRate = readBackUac1Rate(conn, outAlt.endpointAddr, chosenOutRate, sr >= 0, "OUT");
            }
        }

        activeConn = conn;
        activeDevice = dev;
        setPreferredDevice(dev);

        cfg.usbFd = conn.getFileDescriptor();
        cfg.usbInEp = inAlt.endpointAddr;
        cfg.usbInMaxPkt = inAlt.maxPacketSize;
        cfg.usbInChannels = inAlt.channels;
        cfg.usbInSubframeBytes = inAlt.subframeBytes;
        cfg.usbInSampleRate = chosenInRate;
        cfg.usbInBInterval = inAlt.bInterval;
        cfg.usbIsUac2 = inAlt.isUac2;

        if (outAlt != null) {
            cfg.usbOutEp = outAlt.endpointAddr;
            cfg.usbOutMaxPkt = outAlt.maxPacketSize;
            cfg.usbOutChannels = outAlt.channels;
            cfg.usbOutSubframeBytes = outAlt.subframeBytes;
            cfg.usbOutSampleRate = chosenOutRate;
            cfg.usbOutBInterval = outAlt.bInterval;
        }
        Log.i(TAG, "Claimed USB Audio OK: " + inAlt.summary() + " rate=" + chosenInRate
            + (outAlt != null ? " | " + outAlt.summary() + " rate=" + chosenOutRate : "")
            + " FU=" + activeCaptureFuId + (hwGainSupported ? " hwGain=" + hwGainCurDb + "dB" : " hasHwGain=false"));
        return null;
    }

    /**
     * Claims a secondary USB audio device (IN only) on another port alongside the primary device.
     * Matched by getDeviceName(), so two identical USB adapters work simultaneously.
     * Returns null on success or an error message on failure (never disturbs primary!).
     */
    public String claimAndConfigureSecondary(UsbDevice dev2, EngineConfig cfg) {
        synchronized (claimLock) {
            return claimAndConfigureSecondaryLocked(dev2, cfg);
        }
    }

    private String claimAndConfigureSecondaryLocked(UsbDevice dev2, EngineConfig cfg) {
        releaseSecondaryLocked(true);
        cfg.usb2Fd = -1;
        cfg.usb2InEp = 0;
        if (dev2 == null || usbManager == null) return "No secondary USB device";
        if (activeDevice != null && dev2.getDeviceName().equals(activeDevice.getDeviceName())) {
            return "Secondary USB device is the same port as primary";
        }
        if (!usbManager.hasPermission(dev2)) return "Secondary USB permission not granted yet";

        UsbDeviceConnection conn2 = usbManager.openDevice(dev2);
        if (conn2 == null) return "UsbManager.openDevice(mic2) returned null";
        byte[] raw = conn2.getRawDescriptors();
        if (raw == null) { conn2.close(); return "Could not read secondary USB descriptors"; }
        ParsedUsbAudio parsed = new ParsedUsbAudio();
        parsed.device = dev2;
        parseRawDescriptors(raw, parsed);

        int prefRate = (cfg.sampleRate > 0) ? cfg.sampleRate : 48000;
        StreamAlt inAlt = parsed.pickBestInput(prefRate);
        if (inAlt == null) { conn2.close(); return "Secondary USB device has no PCM AudioStreaming IN alt-setting"; }

        List<UsbInterface> claimed2 = new ArrayList<>();
        UsbInterface acIf = findInterface(dev2, parsed.acIfaceNum, 0);
        if (acIf != null) {
            if (!conn2.claimInterface(acIf, true)) {
                conn2.close();
                return "Failed to claim secondary AudioControl interface " + parsed.acIfaceNum;
            }
            claimed2.add(acIf);
        }
        UsbInterface inZero = findInterface(dev2, inAlt.ifaceNum, 0);
        UsbInterface inTarget = findInterface(dev2, inAlt.ifaceNum, inAlt.altSetting);
        if (inTarget == null || !conn2.claimInterface(inZero != null ? inZero : inTarget, true)) {
            cleanupInterfaceList(conn2, claimed2);
            return "Failed to claim secondary IN streaming interface";
        }
        claimed2.add(inZero != null ? inZero : inTarget);

        int chosenInRate = inAlt.chooseRate(prefRate);
        if (inAlt.isUac2 && inAlt.clockSourceId > 0) {
            List<Integer> uac2Rates = queryUac2Rates(conn2, parsed.acIfaceNum, inAlt.clockSourceId);
            if (!uac2Rates.isEmpty()) {
                inAlt.discreteRates = uac2Rates;
                chosenInRate = inAlt.chooseRate(prefRate);
            }
            chosenInRate = setUac2ClockRateChecked(conn2, parsed.acIfaceNum, inAlt.clockSourceId, chosenInRate, "IN2");
        }
        if (!conn2.setInterface(inTarget)) {
            cleanupInterfaceList(conn2, claimed2);
            return "setInterface(IN2 alt=" + inAlt.altSetting + ") failed";
        }
        if (!inAlt.isUac2 && (inAlt.epRateControlSupported || inAlt.discreteRates.size() > 1 || inAlt.minRate > 0)) {
            int sr = setUac1EndpointRate(conn2, inAlt.endpointAddr, chosenInRate);
            boolean ok = sr >= 0;
            if (sr < 0) {
                boolean z = (inZero != null) && conn2.setInterface(inZero);
                int sr2 = setUac1EndpointRate(conn2, inAlt.endpointAddr, chosenInRate);
                ok = sr2 >= 0;
                boolean back = conn2.setInterface(inTarget);
                Log.w(TAG, "UAC1 IN2 rate retry: alt0=" + z + " SET_CUR=" + sr2 + " back=" + back);
                if (!back) {
                    cleanupInterfaceList(conn2, claimed2);
                    return "setInterface(IN2 alt=" + inAlt.altSetting + ") failed after rate retry";
                }
            }
            chosenInRate = readBackUac1Rate(conn2, inAlt.endpointAddr, chosenInRate, ok, "IN2");
        }

        activeAcIfaceNum2 = Math.max(0, parsed.acIfaceNum);
        activeCaptureFuId2 = parsed.findCaptureFeatureUnit(inAlt.terminalLink);
        activeIsUac2_2 = parsed.isUac2;
        activeCaptureChannels2 = inAlt.channels;
        initCaptureFeatureUnitSecondary(conn2, deviceKey(dev2), activeAcIfaceNum2, activeCaptureFuId2, activeIsUac2_2, activeCaptureChannels2);

        activeConn2 = conn2;
        activeDevice2 = dev2;
        claimedInterfaces2.clear();
        claimedInterfaces2.addAll(claimed2);

        cfg.usb2Fd = conn2.getFileDescriptor();
        cfg.usb2InEp = inAlt.endpointAddr;
        cfg.usb2InMaxPkt = inAlt.maxPacketSize;
        cfg.usb2InChannels = inAlt.channels;
        cfg.usb2InSubframeBytes = inAlt.subframeBytes;
        cfg.usb2InSampleRate = chosenInRate;
        cfg.usb2InBInterval = inAlt.bInterval;
        cfg.usb2IsUac2 = inAlt.isUac2;
        Log.i(TAG, "Claimed secondary USB Audio OK: " + inAlt.summary() + " rate=" + chosenInRate
            + " path=" + dev2.getDeviceName() + " FU=" + activeCaptureFuId2);
        return null;
    }

    private void initCaptureFeatureUnitSecondary(UsbDeviceConnection conn, String devKey, int acIf, int fuId, boolean uac2, int channels) {
        hwGainSupported2 = false;
        hwBoostSupported2 = false;
        hwBoostEnabled2 = false;
        if (fuId < 0) return;
        int wIndex = (fuId << 8) | acIf;
        byte[] zero = new byte[] { 0 };
        for (int ch = 0; ch <= Math.min(channels, 2); ch++) {
            conn.controlTransfer(0x21, 0x01, (0x01 << 8) | ch, wIndex, zero, 1, 150);
        }
        short minQ8 = 0, maxQ8 = 0;
        boolean gotRange = false;
        if (!uac2) {
            byte[] bMin = new byte[2], bMax = new byte[2];
            int r1 = conn.controlTransfer(0xA1, 0x82, (0x02 << 8) | 0, wIndex, bMin, 2, 150);
            int r2 = conn.controlTransfer(0xA1, 0x83, (0x02 << 8) | 0, wIndex, bMax, 2, 150);
            if (r1 < 2 || r2 < 2) {
                r1 = conn.controlTransfer(0xA1, 0x82, (0x02 << 8) | 1, wIndex, bMin, 2, 150);
                r2 = conn.controlTransfer(0xA1, 0x83, (0x02 << 8) | 1, wIndex, bMax, 2, 150);
            }
            if (r1 >= 2 && r2 >= 2) {
                minQ8 = (short) ((bMin[0] & 0xFF) | ((bMin[1] & 0xFF) << 8));
                maxQ8 = (short) ((bMax[0] & 0xFF) | ((bMax[1] & 0xFF) << 8));
                gotRange = true;
            }
        }
        boolean isUnipolar = false;
        if (gotRange && maxQ8 >= minQ8) {
            hwGainSupported2 = true;
            hwGainMinDb2 = (minQ8 == Short.MIN_VALUE) ? -40f : (minQ8 / 256.0f);
            hwGainMaxDb2 = maxQ8 / 256.0f;
            isUnipolar = (hwGainMinDb2 >= -1.0f && hwGainMaxDb2 >= 10.0f);
            String gainPrefKey = "hw_gain_" + devKey;
            float targetDb = prefs.contains(gainPrefKey) ? prefs.getFloat(gainPrefKey, 0f)
                : (isUnipolar ? Math.round(hwGainMinDb2 + 0.75f * (hwGainMaxDb2 - hwGainMinDb2))
                    : ((hwGainMaxDb2 >= 0f && hwGainMinDb2 <= 0f) ? 0f : hwGainMinDb2 + 0.8f * (hwGainMaxDb2 - hwGainMinDb2)));
            float clamped = Math.max(hwGainMinDb2, Math.min(hwGainMaxDb2, targetDb));
            short q8 = (short) Math.round(clamped * 256.0f);
            byte[] val = new byte[] { (byte) (q8 & 0xFF), (byte) ((q8 >> 8) & 0xFF) };
            for (int ch = 0; ch <= Math.min(channels, 2); ch++) {
                conn.controlTransfer(0x21, 0x01, (0x02 << 8) | ch, wIndex, val, 2, 150);
            }
            hwGainCurDb2 = clamped;
        }
        byte[] agcCur = new byte[1];
        int rAgc = conn.controlTransfer(0xA1, uac2 ? 0x01 : 0x81, (0x07 << 8) | 0, wIndex, agcCur, 1, 150);
        if (rAgc < 1) rAgc = conn.controlTransfer(0xA1, uac2 ? 0x01 : 0x81, (0x07 << 8) | 1, wIndex, agcCur, 1, 150);
        if (rAgc >= 1) {
            hwBoostSupported2 = true;
            String boostPrefKey = "hw_boost_" + devKey;
            boolean wantBoost = prefs.contains(boostPrefKey) ? prefs.getBoolean(boostPrefKey, isUnipolar) : isUnipolar;
            byte[] bVal = new byte[] { (byte) (wantBoost ? 1 : 0) };
            for (int ch = 0; ch <= Math.min(channels, 2); ch++) {
                conn.controlTransfer(0x21, 0x01, (0x07 << 8) | ch, wIndex, bVal, 1, 150);
            }
            hwBoostEnabled2 = wantBoost;
        }
    }

    /**
     * P1-2: Unmute capture Feature Unit, read hardware PGA range, apply persisted/smart gain,
     * and configure UAC1 +20 dB Mic Boost / AGC (CS=0x07).
     * Note: On C-Media/Realtek 3.5mm adapters (0..24 dB unipolar range), 0 dB is MINIMUM gain
     * and CS=0x07 is the physical +20 dB mic preamp boost — defaulting both to 0 makes 3.5mm mics nearly silent!
     */
    private void initCaptureFeatureUnit(UsbDeviceConnection conn, String devKey, int acIf, int fuId, boolean uac2, int channels) {
        hwGainSupported = false;
        hwBoostSupported = false;
        hwBoostEnabled = false;
        if (fuId < 0) {
            Log.i(TAG, "USB dev=" + devKey + ": no capture Feature Unit -> hasHwGain=false, boost n/a");
            return;
        }
        int wIndex = (fuId << 8) | acIf;

        // 1. Unmute master (ch 0) and per-channel (ch 1..N)
        byte[] zero = new byte[] { 0 };
        StringBuilder mres = new StringBuilder();
        for (int ch = 0; ch <= Math.min(channels, 2); ch++) {
            int r = conn.controlTransfer(0x21, 0x01, (0x01 << 8) | ch, wIndex, zero, 1, 150);
            mres.append(ch == 0 ? "" : ",").append(r);
        }
        Log.i(TAG, "Capture FU=" + fuId + " unmute ch0.." + Math.min(channels, 2) + " -> [" + mres + "]");

        // 2. Query Volume range (CS=0x02, signed 1/256 dB)
        short minQ8 = 0, maxQ8 = 0;
        boolean gotRange = false;
        if (!uac2) {
            byte[] bMin = new byte[2], bMax = new byte[2];
            int r1 = conn.controlTransfer(0xA1, 0x82, (0x02 << 8) | 0, wIndex, bMin, 2, 150);
            int r2 = conn.controlTransfer(0xA1, 0x83, (0x02 << 8) | 0, wIndex, bMax, 2, 150);
            if (r1 < 2 || r2 < 2) {
                // Retry on channel 1 (many cheap USB mics only implement per-channel controls!)
                r1 = conn.controlTransfer(0xA1, 0x82, (0x02 << 8) | 1, wIndex, bMin, 2, 150);
                r2 = conn.controlTransfer(0xA1, 0x83, (0x02 << 8) | 1, wIndex, bMax, 2, 150);
            }
            if (r1 >= 2 && r2 >= 2) {
                minQ8 = (short) ((bMin[0] & 0xFF) | ((bMin[1] & 0xFF) << 8));
                maxQ8 = (short) ((bMax[0] & 0xFF) | ((bMax[1] & 0xFF) << 8));
                gotRange = true;
            }
        } else {
            byte[] hdr = new byte[2];
            for (int ch = 0; ch <= 1 && !gotRange; ch++) {
                if (conn.controlTransfer(0xA1, 0x02, (0x02 << 8) | ch, wIndex, hdr, 2, 150) >= 2) {
                    int numSub = (hdr[0] & 0xFF) | ((hdr[1] & 0xFF) << 8);
                    if (numSub >= 1 && numSub <= 16) {
                        byte[] rng = new byte[2 + numSub * 6];
                        if (conn.controlTransfer(0xA1, 0x02, (0x02 << 8) | ch, wIndex, rng, rng.length, 150) >= 8) {
                            minQ8 = (short) ((rng[2] & 0xFF) | ((rng[3] & 0xFF) << 8));
                            maxQ8 = (short) ((rng[4] & 0xFF) | ((rng[5] & 0xFF) << 8));
                            gotRange = true;
                        }
                    }
                }
            }
        }

        boolean isUnipolar35mmMic = false;
        if (gotRange && maxQ8 >= minQ8) {
            hwGainSupported = true;
            hwGainMinDb = (minQ8 == Short.MIN_VALUE) ? -40f : (minQ8 / 256.0f);
            hwGainMaxDb = maxQ8 / 256.0f;
            isUnipolar35mmMic = (hwGainMinDb >= -1.0f && hwGainMaxDb >= 10.0f);
            String gainPrefKey = "hw_gain_" + devKey;
            float targetDb;
            if (prefs.contains(gainPrefKey)) {
                targetDb = prefs.getFloat(gainPrefKey, 0f);
            } else if (isUnipolar35mmMic) {
                // C-Media / Realtek 0..24 dB adapters: default to ~75% (~18 dB), NOT 0 dB minimum!
                targetDb = Math.round(hwGainMinDb + 0.75f * (hwGainMaxDb - hwGainMinDb));
            } else if (hwGainMaxDb >= 0f && hwGainMinDb <= 0f) {
                targetDb = 0f;
            } else {
                targetDb = hwGainMinDb + 0.8f * (hwGainMaxDb - hwGainMinDb);
            }
            setUsbMicHardwareGainDb(conn, targetDb);
        }

        // 3. Probe & configure CS=0x07 (UAC1 AGC / C-Media hardware +20 dB Mic Boost)
        byte[] agcCur = new byte[1];
        int rAgc = conn.controlTransfer(0xA1, uac2 ? 0x01 : 0x81, (0x07 << 8) | 0, wIndex, agcCur, 1, 150);
        if (rAgc < 1) {
            rAgc = conn.controlTransfer(0xA1, uac2 ? 0x01 : 0x81, (0x07 << 8) | 1, wIndex, agcCur, 1, 150);
        }
        if (rAgc >= 1) {
            hwBoostSupported = true;
            String boostPrefKey = "hw_boost_" + devKey;
            boolean wantBoost = prefs.contains(boostPrefKey)
                ? prefs.getBoolean(boostPrefKey, isUnipolar35mmMic)
                : isUnipolar35mmMic;
            setUsbMicBoost(conn, wantBoost);
        }
        Log.i(TAG, "USB FU=" + fuId + " dev=" + devKey + " range=" + hwGainMinDb + ".." + hwGainMaxDb
            + "dB cur=" + hwGainCurDb + "dB boostSup=" + hwBoostSupported + " boostOn=" + hwBoostEnabled);
    }

    public void setLiveHardwareGainDb(float db) {
        synchronized (claimLock) {
            if (activeConn != null && hwGainSupported && activeCaptureFuId >= 0) {
                setUsbMicHardwareGainDb(activeConn, db);
                if (activeDevice != null) {
                    prefs.edit().putFloat("hw_gain_" + deviceKey(activeDevice), hwGainCurDb).apply();
                }
            }
        }
    }

    public void setLiveHardwareBoost(boolean on) {
        synchronized (claimLock) {
            if (activeConn != null && hwBoostSupported && activeCaptureFuId >= 0) {
                setUsbMicBoost(activeConn, on);
                if (activeDevice != null) {
                    prefs.edit().putBoolean("hw_boost_" + deviceKey(activeDevice), hwBoostEnabled).apply();
                }
            }
        }
    }

    private void setUsbMicBoost(UsbDeviceConnection conn, boolean on) {
        byte[] val = new byte[] { (byte) (on ? 1 : 0) };
        int wIndex = (activeCaptureFuId << 8) | activeAcIfaceNum;
        for (int ch = 0; ch <= Math.min(activeCaptureChannels, 2); ch++) {
            conn.controlTransfer(0x21, 0x01, (0x07 << 8) | ch, wIndex, val, 1, 150);
        }
        hwBoostEnabled = on;
    }

    public boolean isHwGainSupported() { return hwGainSupported; }
    public float getHwGainCurDb() { return hwGainCurDb; }
    public boolean isHwBoostSupported() { return hwBoostSupported; }
    public boolean isHwBoostEnabled() { return hwBoostEnabled; }

    private void setUsbMicHardwareGainDb(UsbDeviceConnection conn, float db) {
        float clamped = Math.max(hwGainMinDb, Math.min(hwGainMaxDb, db));
        short q8 = (short) Math.round(clamped * 256.0f);
        byte[] val = new byte[] { (byte) (q8 & 0xFF), (byte) ((q8 >> 8) & 0xFF) };
        int wIndex = (activeCaptureFuId << 8) | activeAcIfaceNum;
        for (int ch = 0; ch <= Math.min(activeCaptureChannels, 2); ch++) {
            conn.controlTransfer(0x21, 0x01, (0x02 << 8) | ch, wIndex, val, 2, 150);
        }
        hwGainCurDb = clamped;
    }

    public String getHwGainSummary() {
        if (!hwGainSupported) return "USB HW PGA: n/a";
        String boostStr = hwBoostSupported ? (hwBoostEnabled ? "  [+20dB BOOST ON]" : "  [Boost OFF]") : "";
        return String.format(Locale.US, "USB HW PGA: %.1f dB (%.0f..%.0f dB)%s", hwGainCurDb, hwGainMinDb, hwGainMaxDb, boostStr);
    }

    private void cleanupFailedClaim(UsbDeviceConnection conn) {
        cleanupInterfaceList(conn, claimedInterfaces);
    }

    private static void cleanupInterfaceList(UsbDeviceConnection conn, List<UsbInterface> list) {
        for (UsbInterface iface : list) {
            try { conn.releaseInterface(iface); } catch (Exception ignored) {}
        }
        list.clear();
        try { conn.close(); } catch (Exception ignored) {}
    }

    public void releaseSecondary(boolean reattachKernel) {
        synchronized (claimLock) {
            releaseSecondaryLocked(reattachKernel);
        }
    }

    private void releaseSecondaryLocked(boolean reattachKernel) {
        if (activeConn2 == null) return;
        int fd = activeConn2.getFileDescriptor();
        if (activeDevice2 != null) {
            for (UsbInterface iface : claimedInterfaces2) {
                UsbInterface alt0 = findInterface(activeDevice2, iface.getId(), 0);
                if (alt0 != null) {
                    try { activeConn2.setInterface(alt0); } catch (Exception ignored) {}
                }
            }
        }
        for (UsbInterface iface : claimedInterfaces2) {
            try { activeConn2.releaseInterface(iface); } catch (Exception ignored) {}
        }
        claimedInterfaces2.clear();
        if (reattachKernel && fd >= 0 && activeAcIfaceNum2 >= 0) {
            NativeAudioEngine.nativeReattachUsbDriver(fd, activeAcIfaceNum2);
        }
        try { activeConn2.close(); } catch (Exception ignored) {}
        activeConn2 = null;
        activeDevice2 = null;
        activeAcIfaceNum2 = -1;
        activeCaptureFuId2 = -1;
        hwGainSupported2 = false;
        hwBoostSupported2 = false;
        hwBoostEnabled2 = false;
    }

    /** P1-3: Release ALL interfaces FIRST, then re-attach kernel driver on AudioControl LAST! */
    public void releaseClaimed(boolean reattachKernel) {
        synchronized (claimLock) {
            releaseClaimedLocked(reattachKernel);
        }
    }

    private void releaseClaimedLocked(boolean reattachKernel) {
        releaseSecondaryLocked(reattachKernel);
        if (activeConn == null) return;
        int fd = activeConn.getFileDescriptor();
        if (activeDevice != null) {
            for (UsbInterface iface : claimedInterfaces) {
                UsbInterface alt0 = findInterface(activeDevice, iface.getId(), 0);
                if (alt0 != null) {
                    try { activeConn.setInterface(alt0); } catch (Exception ignored) {}
                }
            }
        }
        // Step 1: release EVERY claimed interface first so snd-usb-audio doesn't skip AS-IN!
        List<Integer> ifNums = new ArrayList<>();
        for (UsbInterface iface : claimedInterfaces) {
            ifNums.add(iface.getId());
            try { activeConn.releaseInterface(iface); } catch (Exception ignored) {}
        }
        claimedInterfaces.clear();
        // Step 2: CONNECT AudioControl LAST (triggers snd-usb-audio probe across all free interfaces)
        if (reattachKernel && fd >= 0 && activeAcIfaceNum >= 0) {
            NativeAudioEngine.nativeReattachUsbDriver(fd, activeAcIfaceNum);
        }
        try { activeConn.close(); } catch (Exception ignored) {}
        activeConn = null;
        activeDevice = null;
        activeAcIfaceNum = -1;
        activeCaptureFuId = -1;
        hwGainSupported = false;
        hwBoostSupported = false;
        hwBoostEnabled = false;
    }

    private static UsbInterface findInterface(UsbDevice dev, int ifNum, int alt) {
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface.getId() == ifNum && iface.getAlternateSetting() == alt) return iface;
        }
        return null;
    }

    private static int setUac1EndpointRate(UsbDeviceConnection conn, int epAddr, int rate) {
        byte[] b = new byte[] {
            (byte) (rate & 0xFF),
            (byte) ((rate >> 8) & 0xFF),
            (byte) ((rate >> 16) & 0xFF)
        };
        int r = conn.controlTransfer(0x22, 0x01, 0x0100, epAddr, b, 3, 300);
        Log.i(TAG, "UAC1 SET_CUR ep=0x" + Integer.toHexString(epAddr) + " rate=" + rate + " -> " + r);
        return r;
    }

    private static int setUac2ClockRate(UsbDeviceConnection conn, int acIf, int clockId, int rate) {
        byte[] b = new byte[] {
            (byte) (rate & 0xFF),
            (byte) ((rate >> 8) & 0xFF),
            (byte) ((rate >> 16) & 0xFF),
            (byte) ((rate >> 24) & 0xFF)
        };
        int wIndex = (clockId << 8) | Math.max(0, acIf);
        int r = conn.controlTransfer(0x21, 0x01, 0x0100, wIndex, b, 4, 300);
        Log.i(TAG, "UAC2 SET_CUR clk=" + clockId + " rate=" + rate + " -> " + r);
        return r;
    }

    /** Sets the UAC2 clock, then reads it back (GET_CUR); returns the rate the device actually runs at. */
    private static int setUac2ClockRateChecked(UsbDeviceConnection conn, int acIf, int clockId, int rate, String dir) {
        int r = setUac2ClockRate(conn, acIf, clockId, rate);
        if (r < 4) Log.w(TAG, "UAC2 " + dir + " clock SET_CUR rate=" + rate + " failed/short (" + r + ")");
        byte[] cur = new byte[4];
        int wIndex = (clockId << 8) | Math.max(0, acIf);
        int g = conn.controlTransfer(0xA1, 0x01, 0x0100, wIndex, cur, 4, 300);
        if (g >= 4) {
            int actual = le32(cur, 0);
            if (actual != rate && actual >= 8000 && actual <= 384000) {
                // Only trust the read-back over the request if the SET itself failed.
                Log.w(TAG, "UAC2 " + dir + " clock read-back " + actual + " Hz != requested " + rate + " Hz"
                    + (r < 4 ? "; using " + actual : "; SET succeeded, keeping " + rate));
                return (r < 4) ? actual : rate;
            }
            Log.i(TAG, "UAC2 " + dir + " clock read-back " + actual + " Hz");
        } else {
            Log.i(TAG, "UAC2 " + dir + " clock GET_CUR unsupported (" + g + "); assuming " + rate + " Hz");
        }
        return rate;
    }

    /** UAC1 endpoint SAMPLING_FREQ GET_CUR read-back (if supported); returns the effective rate. */
    private static int readBackUac1Rate(UsbDeviceConnection conn, int epAddr, int rate, boolean setOk, String dir) {
        byte[] cur = new byte[3];
        int g = conn.controlTransfer(0xA2, 0x81, 0x0100, epAddr, cur, 3, 300);
        if (g >= 3) {
            int actual = u24(cur, 0);
            if (actual != rate && actual >= 8000 && actual <= 384000) {
                // Only trust the read-back over the request if the SET itself failed.
                Log.w(TAG, "UAC1 " + dir + " ep=0x" + Integer.toHexString(epAddr) + " rate read-back " + actual
                    + " Hz != requested " + rate + " Hz" + (setOk ? "; SET succeeded, keeping " + rate : "; using " + actual));
                return setOk ? rate : actual;
            }
            Log.i(TAG, "UAC1 " + dir + " ep=0x" + Integer.toHexString(epAddr) + " rate read-back " + actual + " Hz");
        } else {
            Log.i(TAG, "UAC1 " + dir + " rate GET_CUR unsupported (" + g + "); assuming " + rate + " Hz");
        }
        return rate;
    }

    private static List<Integer> queryUac2Rates(UsbDeviceConnection conn, int acIf, int clockId) {
        List<Integer> rates = new ArrayList<>();
        int wIndex = (clockId << 8) | Math.max(0, acIf);
        // Two-step UAC2 RANGE read (some devices stall on oversized 256-byte read)
        byte[] hdr = new byte[2];
        if (conn.controlTransfer(0xA1, 0x02, 0x0100, wIndex, hdr, 2, 250) < 2) return rates;
        int subRanges = (hdr[0] & 0xFF) | ((hdr[1] & 0xFF) << 8);
        if (subRanges < 1 || subRanges > 32) return rates;
        byte[] buf = new byte[2 + subRanges * 12];
        int n = conn.controlTransfer(0xA1, 0x02, 0x0100, wIndex, buf, buf.length, 300);
        for (int k = 0; k < subRanges && (2 + k * 12 + 11) < n; k++) {
            int off = 2 + k * 12;
            int dMin = le32(buf, off);
            int dMax = le32(buf, off + 4);
            if (dMin > 0) rates.add(dMin);
            if (dMax > dMin) rates.add(dMax);
        }
        return rates;
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    /** USB Mic Doctor: detects the exact WaveEditor vs OboeTester DUDU7 scenario! */
    public String buildDoctorBanner() {
        List<UsbDevice> usbList = listAudioDevices();
        if (usbList.isEmpty()) return "USB Mic Doctor: No USB audio device plugged in.";

        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        boolean androidSeesUsbIn = false;
        if (am != null) {
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                if (d.getType() == AudioDeviceInfo.TYPE_USB_DEVICE || d.getType() == AudioDeviceInfo.TYPE_USB_HEADSET) {
                    androidSeesUsbIn = true;
                    break;
                }
            }
        }
        UsbDevice top = usbList.get(0);
        String name = top.getProductName() != null ? top.getProductName() : deviceKey(top);
        if (!androidSeesUsbIn) {
            return "USB DOCTOR: Found \"" + name + "\" via UsbManager, but Android AudioManager HIDES it! "
                + "(Same reason WaveEditor works & OboeTester didn't.) Use 'USB→AA' Direct UAC backend"
                + (hasPermission(top) ? " [PERM OK]." : " — tap 'Grant USB Perm'!");
        }
        return "USB DOCTOR: \"" + name + "\" visible to BOTH Android HAL and Direct UAC"
            + (usbList.size() > 1 ? " (" + usbList.size() + " USB audio devices — check picker!)" : ".");
    }

    public String buildDiagnosticSummary() {
        List<UsbDevice> list = listAudioDevices();
        if (list.isEmpty()) return "No USB Audio devices attached (plug a USB mic or USB DAC/interface).";
        StringBuilder sb = new StringBuilder();
        sb.append(buildDoctorBanner()).append("\n");
        String saved = getPreferredDeviceKey();
        for (UsbDevice d : list) {
            sb.append(String.format(Locale.US, "USB Audio [score=%d]: %s (VID=%04X PID=%04X) perm=%s\n",
                scoreDevice(d, saved),
                d.getProductName() != null ? d.getProductName() : d.getDeviceName(),
                d.getVendorId(), d.getProductId(), hasPermission(d) ? "YES" : "NO"));
            if (hasPermission(d)) {
                ParsedUsbAudio p = inspectDevice(d);
                sb.append("  Spec: ").append(p.isUac2 ? "UAC2" : "UAC1")
                  .append(" AC_if=").append(p.acIfaceNum)
                  .append(" FU=").append(p.featureUnits).append("\n");
                for (StreamAlt a : p.inputs) sb.append("  ").append(a.summary()).append("\n");
                for (StreamAlt a : p.outputs) sb.append("  ").append(a.summary()).append("\n");
            } else {
                for (int i = 0; i < d.getInterfaceCount(); i++) {
                    UsbInterface ifc = d.getInterface(i);
                    if (ifc.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO) {
                        sb.append("  if=").append(ifc.getId()).append(" alt=").append(ifc.getAlternateSetting())
                          .append(" sub=").append(ifc.getInterfaceSubclass())
                          .append(" eps=").append(ifc.getEndpointCount()).append("\n");
                    }
                }
            }
        }
        return sb.toString();
    }
}
