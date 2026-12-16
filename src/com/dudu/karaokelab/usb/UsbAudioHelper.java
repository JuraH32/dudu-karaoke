package com.dudu.karaokelab.usb;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;
import com.dudu.karaokelab.audio.EngineConfig;
import com.dudu.karaokelab.audio.NativeAudioEngine;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Unrooted USB Audio Class (UAC1 / UAC2) descriptor parser, permission helper,
 * and direct usbdevfs interface claimer bypassing Android's USB Audio HAL completely.
 */
public class UsbAudioHelper {
    private static final String TAG = "UsbAudioHelper";
    public static final String ACTION_USB_PERMISSION = "com.dudu.karaokelab.USB_PERMISSION";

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
        public int syncType; // 0=none, 1=async, 2=adaptive, 3=sync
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
                + " " + channels + "ch " + (subframeBytes * 8) + "b(sub" + subframeBytes + ")"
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
        public Map<Integer, Integer> terminalToClock = new HashMap<>();
        public Map<Integer, Integer> selectorToClock = new HashMap<>();
        public int firstClockSourceId = -1;
        public String rawHexSnippet = "";

        public StreamAlt pickBestInput(int preferredRate) {
            StreamAlt best = null;
            int bestScore = -1;
            for (StreamAlt a : inputs) {
                int score = 0;
                if (a.subframeBytes == 2) score += 20;      // S16_LE lowest USB bandwidth behind hubs
                else if (a.subframeBytes == 3) score += 15;
                if (a.channels == 1) score += 10;
                else if (a.channels == 2) score += 8;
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

    // Active claimed USB session
    private UsbDeviceConnection activeConn;
    private UsbDevice activeDevice;
    private final List<UsbInterface> claimedInterfaces = new ArrayList<>();

    public UsbAudioHelper(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.usbManager = (UsbManager) this.ctx.getSystemService(Context.USB_SERVICE);
    }

    public List<UsbDevice> listAudioDevices() {
        List<UsbDevice> out = new ArrayList<>();
        if (usbManager == null) return out;
        for (UsbDevice d : usbManager.getDeviceList().values()) {
            if (isUsbAudioDevice(d)) out.add(d);
        }
        return out;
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
                } else if (sub == 0x02 && p.isUac2 && len >= 8) { // UAC2 INPUT_TERMINAL
                    int tid = d[i + 3] & 0xFF;
                    int cid = d[i + 7] & 0xFF;
                    p.terminalToClock.put(tid, cid);
                } else if (sub == 0x03 && p.isUac2 && len >= 9) { // UAC2 OUTPUT_TERMINAL
                    int tid = d[i + 3] & 0xFF;
                    int cid = d[i + 8] & 0xFF;
                    p.terminalToClock.put(tid, cid);
                } else if (sub == 0x06 && len >= 4) { // FEATURE_UNIT
                    p.featureUnits.add(d[i + 3] & 0xFF);
                } else if (sub == 0x0A && len >= 6) { // UAC2 CLOCK_SOURCE
                    int cid = d[i + 3] & 0xFF;
                    if (p.firstClockSourceId < 0) p.firstClockSourceId = cid;
                } else if (sub == 0x0B && len >= 6) { // UAC2 CLOCK_SELECTOR
                    int sid = d[i + 3] & 0xFF;
                    int pin1 = d[i + 5] & 0xFF;
                    p.selectorToClock.put(sid, pin1);
                }
            } else if (type == 0x24 && curClass == 1 && curSub == 2 && curStream != null && len >= 4) { // AS CS_INTERFACE
                int sub = d[i + 2] & 0xFF;
                if (sub == 0x01) { // AS_GENERAL
                    curStream.terminalLink = d[i + 3] & 0xFF;
                    if (curStream.isUac2 && len >= 11) {
                        curStream.channels = d[i + 10] & 0xFF;
                    }
                } else if (sub == 0x02) { // FORMAT_TYPE
                    int fmtType = d[i + 3] & 0xFF;
                    if (fmtType == 1) { // PCM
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
                if ((attrs & 0x03) == 0x01) { // Isochronous
                    int usage = (attrs >> 4) & 0x03;
                    if (usage == 0 || usage == 2) { // Data or implicit-feedback data (skip pure feedback ep)
                        int rawMax = (d[i + 4] & 0xFF) | ((d[i + 5] & 0xFF) << 8);
                        int pktBytes = rawMax & 0x7FF;
                        int mult = ((rawMax >> 11) & 0x03) + 1;
                        curStream.endpointAddr = epAddr;
                        curStream.isInput = (epAddr & 0x80) != 0;
                        curStream.syncType = (attrs >> 2) & 0x03;
                        curStream.maxPacketSize = pktBytes * mult;
                        curStream.bInterval = d[i + 6] & 0xFF;
                        if (curStream.subframeBytes >= 2 && curStream.channels >= 1 && curStream.maxPacketSize > 0) {
                            if (curStream.isInput) p.inputs.add(curStream);
                            else p.outputs.add(curStream);
                        }
                    }
                }
            } else if (type == 0x25 && curStream != null && len >= 4) { // CS_ENDPOINT
                if (!curStream.isUac2) {
                    curStream.epRateControlSupported = ((d[i + 3] & 0x01) != 0);
                }
            }
            i += len;
        }

        // Resolve UAC2 clock source IDs for streaming alts
        for (StreamAlt a : p.inputs) resolveClock(a, p);
        for (StreamAlt a : p.outputs) resolveClock(a, p);
    }

    private static void resolveClock(StreamAlt a, ParsedUsbAudio p) {
        if (!a.isUac2) return;
        Integer cid = p.terminalToClock.get(a.terminalLink);
        if (cid != null && p.selectorToClock.containsKey(cid)) {
            cid = p.selectorToClock.get(cid);
        }
        a.clockSourceId = (cid != null) ? cid : p.firstClockSourceId;
    }

    private static int u24(byte[] d, int off) {
        return (d[off] & 0xFF) | ((d[off + 1] & 0xFF) << 8) | ((d[off + 2] & 0xFF) << 16);
    }

    /**
     * Claims USB audio device, detaches snd-usb-audio, sets alt setting & sample rate,
     * unmutes feature units, and populates EngineConfig with usbfs fd + endpoint info.
     */
    public String claimAndConfigure(UsbDevice dev, EngineConfig cfg, boolean needOutput) {
        releaseClaimed(true);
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
        if (inAlt == null) {
            conn.close();
            return "USB device has no PCM AudioStreaming IN alt-setting";
        }
        StreamAlt outAlt = needOutput ? parsed.pickBestOutput(prefRate) : null;
        if (needOutput && outAlt == null) {
            conn.close();
            return "USB device has no PCM AudioStreaming OUT alt-setting";
        }

        // Claim AudioControl interface first (detaches kernel snd-usb-audio driver)
        UsbInterface acIf = findInterface(dev, parsed.acIfaceNum, 0);
        if (acIf != null) {
            if (!conn.claimInterface(acIf, true)) {
                conn.close();
                return "Failed to claim AudioControl interface " + parsed.acIfaceNum;
            }
            claimedInterfaces.add(acIf);
        }

        // Claim IN AudioStreaming interface
        UsbInterface inZero = findInterface(dev, inAlt.ifaceNum, 0);
        UsbInterface inTarget = findInterface(dev, inAlt.ifaceNum, inAlt.altSetting);
        if (inTarget == null) {
            conn.close();
            return "Android UsbInterface not found for IN if=" + inAlt.ifaceNum + " alt=" + inAlt.altSetting;
        }
        if (!conn.claimInterface(inZero != null ? inZero : inTarget, true)) {
            releaseClaimed(false);
            conn.close();
            return "Failed to claim IN streaming interface";
        }
        claimedInterfaces.add(inZero != null ? inZero : inTarget);

        // Claim OUT AudioStreaming interface if duplex
        UsbInterface outTarget = null;
        if (outAlt != null) {
            UsbInterface outZero = findInterface(dev, outAlt.ifaceNum, 0);
            outTarget = findInterface(dev, outAlt.ifaceNum, outAlt.altSetting);
            if (outTarget != null) {
                conn.claimInterface(outZero != null ? outZero : outTarget, true);
                claimedInterfaces.add(outZero != null ? outZero : outTarget);
            }
        }

        // Query UAC2 clock ranges if needed and set sample rate
        int chosenInRate = inAlt.chooseRate(prefRate);
        if (inAlt.isUac2 && inAlt.clockSourceId > 0) {
            List<Integer> uac2Rates = queryUac2Rates(conn, parsed.acIfaceNum, inAlt.clockSourceId);
            if (!uac2Rates.isEmpty()) {
                inAlt.discreteRates = uac2Rates;
                chosenInRate = inAlt.chooseRate(prefRate);
            }
            setUac2ClockRate(conn, parsed.acIfaceNum, inAlt.clockSourceId, chosenInRate);
        }

        // Unmute any feature units so mic isn't stuck muted from ALSA teardown
        for (int fu : parsed.featureUnits) {
            byte[] unmute = new byte[] { 0 };
            conn.controlTransfer(0x21, 0x01, 0x0100, (fu << 8) | Math.max(0, parsed.acIfaceNum), unmute, 1, 200);
            conn.controlTransfer(0x21, 0x01, 0x0101, (fu << 8) | Math.max(0, parsed.acIfaceNum), unmute, 1, 200);
        }

        // Activate IN alt-setting
        if (!conn.setInterface(inTarget)) {
            releaseClaimed(false);
            conn.close();
            return "setInterface(IN alt=" + inAlt.altSetting + ") failed";
        }

        // UAC1: set endpoint sampling frequency AFTER setInterface (matches Linux snd-usb-audio)
        if (!inAlt.isUac2 && (inAlt.epRateControlSupported || inAlt.discreteRates.size() > 1 || inAlt.minRate > 0)) {
            setUac1EndpointRate(conn, inAlt.endpointAddr, chosenInRate);
        }

        int chosenOutRate = chosenInRate;
        if (outAlt != null && outTarget != null) {
            chosenOutRate = outAlt.chooseRate(chosenInRate);
            if (outAlt.isUac2 && outAlt.clockSourceId > 0) {
                setUac2ClockRate(conn, parsed.acIfaceNum, outAlt.clockSourceId, chosenOutRate);
            }
            conn.setInterface(outTarget);
            if (!outAlt.isUac2 && (outAlt.epRateControlSupported || outAlt.discreteRates.size() > 1)) {
                setUac1EndpointRate(conn, outAlt.endpointAddr, chosenOutRate);
            }
        }

        activeConn = conn;
        activeDevice = dev;

        cfg.usbFd = conn.getFileDescriptor();
        cfg.usbInEp = inAlt.endpointAddr;
        cfg.usbInMaxPkt = inAlt.maxPacketSize;
        cfg.usbInChannels = inAlt.channels;
        cfg.usbInSubframeBytes = inAlt.subframeBytes;
        cfg.usbInSampleRate = chosenInRate;
        // Full-speed bInterval=1 -> 1 packet/ms; High-speed bInterval=1 -> 8 pkts/ms -> use 4 pkts (0.5 ms)
        cfg.usbInPktsPerUrb = (inAlt.isUac2 && inAlt.bInterval == 1) ? 4 : 1;
        cfg.usbInNumUrbs = 12;

        if (outAlt != null) {
            cfg.usbOutEp = outAlt.endpointAddr;
            cfg.usbOutMaxPkt = outAlt.maxPacketSize;
            cfg.usbOutChannels = outAlt.channels;
            cfg.usbOutSubframeBytes = outAlt.subframeBytes;
            cfg.usbOutSampleRate = chosenOutRate;
        }
        Log.i(TAG, "Claimed USB Audio OK: " + inAlt.summary() + " rate=" + chosenInRate + " fd=" + cfg.usbFd);
        return null; // null = success
    }

    public void releaseClaimed(boolean reattachKernel) {
        if (activeConn == null) return;
        int fd = activeConn.getFileDescriptor();
        // Switch streaming interfaces back to alt 0 (quiesce)
        if (activeDevice != null) {
            for (UsbInterface iface : claimedInterfaces) {
                UsbInterface alt0 = findInterface(activeDevice, iface.getId(), 0);
                if (alt0 != null) {
                    try { activeConn.setInterface(alt0); } catch (Exception ignored) {}
                }
            }
        }
        for (UsbInterface iface : claimedInterfaces) {
            int ifno = iface.getId();
            try { activeConn.releaseInterface(iface); } catch (Exception ignored) {}
            if (reattachKernel && fd >= 0) {
                NativeAudioEngine.nativeReattachUsbDriver(fd, ifno);
            }
        }
        claimedInterfaces.clear();
        try { activeConn.close(); } catch (Exception ignored) {}
        activeConn = null;
        activeDevice = null;
    }

    private static UsbInterface findInterface(UsbDevice dev, int ifNum, int alt) {
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface.getId() == ifNum && iface.getAlternateSetting() == alt) return iface;
        }
        return null;
    }

    private static void setUac1EndpointRate(UsbDeviceConnection conn, int epAddr, int rate) {
        byte[] b = new byte[] {
            (byte) (rate & 0xFF),
            (byte) ((rate >> 8) & 0xFF),
            (byte) ((rate >> 16) & 0xFF)
        };
        int r = conn.controlTransfer(0x22, 0x01, 0x0100, epAddr, b, 3, 300);
        Log.i(TAG, "UAC1 SET_CUR ep=0x" + Integer.toHexString(epAddr) + " rate=" + rate + " -> " + r);
    }

    private static void setUac2ClockRate(UsbDeviceConnection conn, int acIf, int clockId, int rate) {
        byte[] b = new byte[] {
            (byte) (rate & 0xFF),
            (byte) ((rate >> 8) & 0xFF),
            (byte) ((rate >> 16) & 0xFF),
            (byte) ((rate >> 24) & 0xFF)
        };
        int wIndex = (clockId << 8) | Math.max(0, acIf);
        int r = conn.controlTransfer(0x21, 0x01, 0x0100, wIndex, b, 4, 300);
        Log.i(TAG, "UAC2 SET_CUR clk=" + clockId + " rate=" + rate + " -> " + r);
    }

    private static List<Integer> queryUac2Rates(UsbDeviceConnection conn, int acIf, int clockId) {
        List<Integer> rates = new ArrayList<>();
        byte[] buf = new byte[256];
        int wIndex = (clockId << 8) | Math.max(0, acIf);
        int n = conn.controlTransfer(0xA1, 0x02, 0x0100, wIndex, buf, buf.length, 300);
        if (n >= 14) {
            int subRanges = (buf[0] & 0xFF) | ((buf[1] & 0xFF) << 8);
            for (int k = 0; k < subRanges && (2 + k * 12 + 11) < n; k++) {
                int off = 2 + k * 12;
                int dMin = le32(buf, off);
                int dMax = le32(buf, off + 4);
                if (dMin > 0) rates.add(dMin);
                if (dMax > dMin) rates.add(dMax);
            }
        }
        return rates;
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    public String buildDiagnosticSummary() {
        List<UsbDevice> list = listAudioDevices();
        if (list.isEmpty()) return "No USB Audio devices attached (plug a USB mic or USB DAC/interface).";
        StringBuilder sb = new StringBuilder();
        for (UsbDevice d : list) {
            sb.append(String.format("USB Audio: %s (VID=%04X PID=%04X) perm=%s\n",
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
