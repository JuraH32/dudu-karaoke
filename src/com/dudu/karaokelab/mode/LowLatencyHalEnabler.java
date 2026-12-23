package com.dudu.karaokelab.mode;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Laptop-free "4 ms HAL" enabler for the DUDU7 (UIS7870 / sprd audio HAL).
 *
 * Stock /odm/etc/audio_pcm.xml drives the all-i2s primary output with period_size=960 x period_count=4
 * (40 ms ALSA ring @ 96 kHz). Bind-mounting a copy with 192 x 2 (4 ms ring) and restarting
 * vendor.audio-hal was verified live: primary_latency=4 ms, HAL frame count 96, FastMixer F1 6.0 ms,
 * 0 underruns. The bind mount does not survive a reboot, so this class re-applies it from the app
 * via the device's own adbd over loopback (see {@link LocalAdbClient}) — on boot or with one tap.
 *
 * The XML parsing / patching helpers are pure Java (no Android calls) so they can be host-tested.
 */
public final class LowLatencyHalEnabler {
    public static final String TAG = "DUDU_HAL";

    public static final String PCM_PATH = "/odm/etc/audio_pcm.xml";
    public static final String TMP_PATH = "/data/local/tmp/dudu_karaoke_audio_pcm.xml";

    public static final String PREFS = "dudu_hal_prefs";
    public static final String KEY_AUTO_BOOT = "auto_boot_enabled";
    public static final String KEY_TARGET_PERIOD = "target_period";
    public static final String KEY_FIREWALL = "firewall_wifi_adb";
    public static final int DEFAULT_PERIOD = 192;
    public static final int HAL_RATE = 96000;

    private static final String FW_RULE = "INPUT ! -i lo -p tcp --dport 5555 -j DROP";
    private static final String FW_ADD =
        "iptables -C " + FW_RULE + " 2>/dev/null || iptables -I " + FW_RULE + "; "
        + "ip6tables -C " + FW_RULE + " 2>/dev/null || ip6tables -I " + FW_RULE;
    private static final String FW_DEL =
        "n=0; while iptables -D " + FW_RULE + " 2>/dev/null && [ $n -lt 8 ]; do n=$((n+1)); done; "
        + "n=0; while ip6tables -D " + FW_RULE + " 2>/dev/null && [ $n -lt 8 ]; do n=$((n+1)); done";
    private static final String FW_CHECK =
        "iptables -C " + FW_RULE + " 2>/dev/null && echo FW4=ON || echo FW4=OFF; "
        + "ip6tables -C " + FW_RULE + " 2>/dev/null && echo FW6=ON || echo FW6=OFF";
    /**
     * adbd runs plain "shell:" commands on a PTY and the shell exits at once, so the kernel SIGHUPs the
     * background child, usually before nohup took effect. Ignoring HUP in the shell first is inherited.
     */
    private static final String DROP_ROOT_BG =
        "trap '' HUP; nohup sh -c 'sleep 1; setprop service.adb.root 0; setprop ctl.restart adbd' </dev/null >/dev/null 2>&1 &";
    /** Pops every bind mount on the pcm path (never leaves stacked mounts behind). */
    private static final String UNMOUNT_ALL =
        "n=0; while grep -q ' " + PCM_PATH + " ' /proc/mounts && [ $n -lt 8 ]; do "
        + "umount " + PCM_PATH + " 2>/dev/null || break; n=$((n+1)); done; ";
    private static final String ARM_TCP_PORT =
        "[ \"$(getprop persist.adb.tcp.port)\" = 5555 ] || setprop persist.adb.tcp.port 5555";
    private static final long HAL_SETTLE_MS = 2500;

    /** DROP_ROOT_BG sleeps 1 s before restarting adbd; allow for that plus the restart itself. */
    private static final long DROP_ROOT_SETTLE_MS = 2000;
    private static final long DROP_ROOT_BUDGET_MS = 9000;

    /**
     * Process-wide lock for everything that changes adbd's privileges ("root:" escalation, root drop) or
     * depends on them. Held for seconds: never take it on the main thread, nor while holding another lock.
     */
    public static final Object ROOT_LOCK = new Object();
    /** Live uid-0 capture helpers. They are children of adbd, so restarting adbd kills them. */
    private static final AtomicInteger rootHelpers = new AtomicInteger();
    /** A root drop was skipped because of a live helper (or failed) and is still owed. Guarded by ROOT_LOCK. */
    private static boolean dropRootOwed = false;
    /** Last status verified inside adbd's (global) mount namespace; null = unknown / stock. */
    private static volatile HalStatus lastVerified;

    private LowLatencyHalEnabler() {}

    // ======================= adbd root coordination =======================

    /** Counted: every {@code true} must be paired with exactly one {@code false}. */
    public static void setRootHelperActive(boolean active) {
        if (active) rootHelpers.incrementAndGet();
        else rootHelpers.updateAndGet(n -> Math.max(0, n - 1));
    }

    /** True while a uid-0 helper launched through adbd is (or may be) alive; adbd must not be restarted. */
    public static boolean isRootHelperActive() {
        return rootHelpers.get() > 0;
    }

    /** Idempotent root command that blocks TCP 5555 on every interface except loopback. */
    public static String firewallAddCommand() {
        return FW_ADD;
    }

    /**
     * Returns adbd to uid 2000 if the 5555 firewall/lockdown is enabled (or an earlier drop was deferred)
     * and no root helper is alive. Blocking (a few seconds): call from a background thread.
     */
    public static void dropRootIfIdle(Context ctx) {
        synchronized (ROOT_LOCK) {
            if (isRootHelperActive()) return;
            if (dropRootOwed || isFirewallEnabled(ctx)) dropRootLocked();
        }
    }

    /**
     * Restarts adbd as uid 2000 and verifies it. Caller holds ROOT_LOCK, which stays held until adbd is
     * back so that nobody can launch a root helper into the pending restart. Never throws.
     */
    private static void dropRootLocked() {
        if (isRootHelperActive()) {
            dropRootOwed = true;
            Log.i(TAG, "adbd root drop deferred: root capture helper is live");
            return;
        }
        int sent = 0;
        final long deadline = System.nanoTime() + DROP_ROOT_BUDGET_MS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            try {
                String id = LocalAdbClient.runShell("id");
                if (id.contains("uid=") && !id.contains("uid=0")) {
                    dropRootOwed = false;
                    Log.i(TAG, "adbd is unprivileged: " + id.trim());
                    return;
                }
                if (sent == 2) break;
                sent++;
                LocalAdbClient.runShell(DROP_ROOT_BG);
                sleepQuiet(DROP_ROOT_SETTLE_MS);
            } catch (IOException e) {
                Log.w(TAG, "adbd root drop: " + e.getMessage());
                sleepQuiet(500);
            }
        }
        dropRootOwed = true;
        Log.e(TAG, "adbd root drop could NOT be verified; adbd may still be root");
    }

    // ======================= status model =======================

    public static final class HalStatus {
        public final int periodSize;
        public final int periodCount;
        public final int availMin;
        public final int startThreshold;
        public final int rate;
        public final String source;
        public final String error;

        HalStatus(int periodSize, int periodCount, int availMin, int startThreshold, int rate,
                  String source, String error) {
            this.periodSize = periodSize;
            this.periodCount = periodCount;
            this.availMin = availMin;
            this.startThreshold = startThreshold;
            this.rate = rate;
            this.source = source;
            this.error = error;
        }

        static HalStatus error(String source, String err) {
            return new HalStatus(-1, -1, -1, -1, -1, source, err);
        }

        public boolean isValid() {
            return error == null && periodSize > 0 && periodCount > 0;
        }

        public double ringMs() {
            int r = rate > 0 ? rate : HAL_RATE;
            return isValid() ? periodSize * periodCount * 1000.0 / r : -1.0;
        }

        public boolean isLowLatency() {
            return isValid() && periodSize <= 384 && periodCount <= 2;
        }

        public boolean matches(int targetPeriod) {
            return isValid() && periodSize == targetPeriod && periodCount == 2;
        }

        public String summary() {
            if (!isValid()) return "HAL ? (" + source + ": " + error + ")";
            return String.format(Locale.US, "all-i2s %dx%d = %.1f ms ring (avail_min=%d%s) [%s]",
                periodSize, periodCount, ringMs(), availMin,
                startThreshold > 0 ? ", start=" + startThreshold : "", source);
        }

        @Override
        public String toString() {
            return summary();
        }

        /** Parses the all-i2s playback mm_normal tag out of an audio_pcm.xml (or a grep of it). */
        public static HalStatus parse(String xml, String source) {
            try {
                int[] span = findAllI2sMmNormal(xml, false);
                String tag = xml.substring(span[0], span[1]);
                return new HalStatus(intAttr(tag, "period_size"), intAttr(tag, "period_count"),
                    intAttr(tag, "avail_min"), intAttr(tag, "start_threshold"), intAttr(tag, "rate"),
                    source, null);
            } catch (RuntimeException e) {
                return error(source, e.getMessage());
            }
        }
    }

    public static final class Result {
        public final boolean ok;
        public final String message;
        public final HalStatus status;
        /** True if vendor.audio-hal was restarted (open audio streams were torn down). */
        public final boolean halRestarted;

        Result(boolean ok, String message, HalStatus status, boolean halRestarted) {
            this.ok = ok;
            this.message = message;
            this.status = status;
            this.halRestarted = halRestarted;
        }

        @Override
        public String toString() {
            return (ok ? "OK: " : "FAIL: ") + message + " | " + (status != null ? status.summary() : "-");
        }
    }

    // ======================= status (no ADB) =======================

    /** Reads /odm/etc/audio_pcm.xml with a regular file read (as seen from the app's mount namespace). */
    public static HalStatus inspectStatus() {
        try {
            return HalStatus.parse(readFile(PCM_PATH), "app");
        } catch (IOException | RuntimeException e) {
            return HalStatus.error("app", e.getMessage());
        }
    }

    /**
     * Best known status: the app's own file view, or — if the app's mount namespace did not receive the
     * bind mount — the status last verified from adbd's global namespace in this process.
     */
    public static HalStatus currentStatus() {
        HalStatus local = inspectStatus();
        HalStatus v = lastVerified;
        if (!local.isLowLatency() && v != null && v.isLowLatency()) return v;
        return local;
    }

    // ======================= XML patching (pure Java) =======================

    public static int availMinFor(int periodSize) {
        return ((periodSize / 2 + 15) / 16) * 16;
    }

    /**
     * Patches ONLY the playback {@code <mm_normal ... card="all-i2s" .../>} tag (the sprdphone-sc2730 capture
     * mm_normal and everything else is left byte-identical). The four latency attributes are written as one
     * contiguous run where period_size used to be: period_size, period_count=2, start_threshold, avail_min.
     */
    public static String patchAudioPcmXml(String origXml, int periodSize) {
        if (origXml == null || origXml.isEmpty()) throw new IllegalArgumentException("audio_pcm.xml is empty");
        validatePeriod(periodSize);
        int[] span = findAllI2sMmNormal(origXml, true);
        String tag = origXml.substring(span[0], span[1]);
        String rate = attr(tag, "rate");
        if (!String.valueOf(HAL_RATE).equals(rate)) {
            throw new IllegalStateException("all-i2s mm_normal rate is " + rate + ", expected " + HAL_RATE
                + " (unknown firmware layout, refusing to patch)");
        }
        final String mark = "\u0000";
        String t;
        Matcher ps = attrPattern("period_size").matcher(tag);
        if (ps.find()) {
            t = tag.substring(0, ps.start()) + mark + tag.substring(ps.end());
        } else {
            Matcher r = attrPattern("rate").matcher(tag);
            if (!r.find()) throw new IllegalStateException("all-i2s mm_normal has no rate attribute");
            t = tag.substring(0, r.end()) + mark + tag.substring(r.end());
        }
        for (String a : new String[] { "period_size", "period_count", "start_threshold", "avail_min" }) {
            t = attrPattern(a).matcher(t).replaceAll("");
        }
        String run = String.format(Locale.US,
            " period_size=\"%d\" period_count=\"2\" start_threshold=\"%d\" avail_min=\"%d\"",
            periodSize, periodSize, availMinFor(periodSize));
        t = t.replace(mark, run);
        return origXml.substring(0, span[0]) + t + origXml.substring(span[1]);
    }

    static void validatePeriod(int periodSize) {
        if (periodSize < 64 || periodSize > 960 || periodSize % 16 != 0) {
            throw new IllegalArgumentException("period_size " + periodSize + " out of range (64..960, multiple of 16)");
        }
    }

    private static final Pattern MM_NORMAL = Pattern.compile("<mm_normal\\b[^>]*>");
    private static final Pattern CARD_ALL_I2S = Pattern.compile("\\scard\\s*=\\s*\"all-i2s\"");
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);

    /** Returns [start, end) of the single non-commented all-i2s mm_normal tag. */
    static int[] findAllI2sMmNormal(String xml, boolean requirePlayback) {
        if (xml == null) throw new IllegalArgumentException("no xml");
        // Blank out comments (same length) so commented-out tags are never matched.
        StringBuilder clean = new StringBuilder(xml);
        Matcher cm = COMMENT.matcher(xml);
        while (cm.find()) {
            for (int i = cm.start(); i < cm.end(); i++) clean.setCharAt(i, ' ');
        }
        String c = clean.toString();
        int[] found = null;
        Matcher m = MM_NORMAL.matcher(c);
        while (m.find()) {
            if (!CARD_ALL_I2S.matcher(m.group()).find()) continue;
            if (found != null) throw new IllegalStateException("multiple all-i2s mm_normal tags; refusing to patch");
            found = new int[] { m.start(), m.end() };
        }
        if (found == null) throw new IllegalStateException("all-i2s <mm_normal> tag not found");
        if (requirePlayback) {
            int pbOpen = c.indexOf("<playback>");
            int pbClose = c.indexOf("</playback>");
            if (pbOpen < 0 || pbClose < 0 || found[0] < pbOpen || found[1] > pbClose) {
                throw new IllegalStateException("all-i2s <mm_normal> is not inside <playback>; refusing to patch");
            }
        }
        return found;
    }

    private static Pattern attrPattern(String name) {
        return Pattern.compile("\\s+" + name + "\\s*=\\s*\"[^\"]*\"");
    }

    static String attr(String tag, String name) {
        Matcher m = Pattern.compile("\\s" + name + "\\s*=\\s*\"([^\"]*)\"").matcher(tag);
        return m.find() ? m.group(1) : null;
    }

    private static int intAttr(String tag, String name) {
        String v = attr(tag, name);
        if (v == null) return -1;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ======================= root operations (loopback ADB) =======================

    /**
     * Applies the {@code periodSize} x 2 all-i2s config via bind mount + vendor.audio-hal restart.
     * Blocking (several seconds): call from a background thread.
     */
    public static Result enable(Context ctx, int periodSize, boolean firewallExternalTcp5555) {
        synchronized (ROOT_LOCK) {
            try {
                validatePeriod(periodSize);
            } catch (IllegalArgumentException e) {
                return fail(e.getMessage(), inspectStatus(), false);
            }
            HalStatus local = inspectStatus();
            if (local.matches(periodSize)) {
                lastVerified = local;
                return ok("Already active: " + local.summary(), local, false);
            }
            Log.i(TAG, "enable(" + periodSize + "x2, firewall=" + firewallExternalTcp5555 + "): app view " + local.summary());

            LocalAdbClient adb = null;
            boolean halRestarted = false;
            HalStatus rootAfter = null;
            try {
                adb = LocalAdbClient.connectAsRoot();
                // Close the port to the network first: from here until the drop below adbd is root.
                if (firewallExternalTcp5555) {
                    sh(adb, FW_ADD);
                    Log.i(TAG, "firewall: " + sh(adb, FW_CHECK).replace('\n', ' ').trim());
                }

                // 1. What does the global mount namespace (= the audio HAL's view) see right now?
                HalStatus rootNow = HalStatus.parse(sh(adb, "cat " + PCM_PATH), "root");
                if (rootNow.matches(periodSize)) {
                    lastVerified = rootNow;
                    sh(adb, ARM_TCP_PORT);
                    return ok("Already active: " + rootNow.summary(), rootNow, false);
                }

                // 2. Read the ORIGINAL file (pop any earlier trial bind mounts first; HAL keeps its loaded config).
                String orig = sh(adb, UNMOUNT_ALL + "cat " + PCM_PATH);
                HalStatus stock = HalStatus.parse(orig, "stock");
                String patched = patchAudioPcmXml(orig, periodSize);
                byte[] bytes = patched.getBytes(StandardCharsets.UTF_8);
                String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);

                // 3. Write the patched copy to /data/local/tmp.
                String finish = "chmod 644 " + TMP_PATH
                    + " && (chcon u:object_r:vendor_configs_file:s0 " + TMP_PATH + " 2>/dev/null; true)"
                    + " && wc -c < " + TMP_PATH;
                String single = "echo '" + b64 + "' | base64 -d > " + TMP_PATH + " && " + finish;
                String sizeOut;
                if (("shell:" + single).length() + 1 <= adb.maxPayload()) {
                    sizeOut = sh(adb, single);
                } else {
                    // adbd caps OPEN payloads: stream the base64 in chunks, then decode once.
                    String b64Path = TMP_PATH + ".b64";
                    sh(adb, "rm -f " + b64Path);
                    int chunk = Math.max(512, adb.maxPayload() - 160);
                    for (int i = 0; i < b64.length(); i += chunk) {
                        sh(adb, "printf '%s' '" + b64.substring(i, Math.min(b64.length(), i + chunk)) + "' >> " + b64Path);
                    }
                    sizeOut = sh(adb, "base64 -d " + b64Path + " > " + TMP_PATH + " && rm -f " + b64Path + " && " + finish);
                }
                if (!sizeOut.trim().equals(String.valueOf(bytes.length))) {
                    return fail("Patched file write mismatch (wrote " + sizeOut.trim() + " of " + bytes.length + " bytes)",
                        stock, false);
                }

                // 4. Single bind mount (no stacking) + HAL restart; keep Wi-Fi/loopback adbd armed for next boot.
                String mountOut = sh(adb, UNMOUNT_ALL
                    + "mount -o bind " + TMP_PATH + " " + PCM_PATH
                    + " && setprop ctl.restart vendor.audio-hal && echo DUDU_MOUNT_OK; "
                    + ARM_TCP_PORT);
                if (!mountOut.contains("DUDU_MOUNT_OK")) {
                    return fail("bind mount failed: " + mountOut.trim(), stock, false);
                }
                halRestarted = true;
                // Use full `cat` (not `grep`) so multi-line XML comments around all-i2s never confuse HalStatus.parse().
                rootAfter = HalStatus.parse(sh(adb, "cat " + PCM_PATH), "root");

                // 5. Let vendor.audio-hal come back up.
                sleepQuiet(HAL_SETTLE_MS);
                String halState = sh(adb, "getprop init.svc.vendor.audio-hal").trim();

                HalStatus appAfter = inspectStatus();
                boolean okNow = rootAfter.matches(periodSize);
                if (okNow) lastVerified = rootAfter;
                HalStatus shown = appAfter.matches(periodSize) ? appAfter : rootAfter;
                String msg = String.format(Locale.US, "%s %dx2 HAL (%.1f ms ring, was %s); vendor.audio-hal=%s%s",
                    okNow ? "Enabled" : "Mounted but NOT verified:", periodSize, periodSize * 2 * 1000.0 / HAL_RATE,
                    stock.isValid() ? String.format(Locale.US, "%dx%d", stock.periodSize, stock.periodCount) : "?",
                    halState.isEmpty() ? "?" : halState,
                    appAfter.matches(periodSize) ? "" : " (app mount ns shows " + appAfter.summary() + ")");
                return okNow ? ok(msg, shown, true) : fail(msg, shown, true);
            } catch (IOException e) {
                if (rootAfter != null && rootAfter.matches(periodSize)) {
                    // Mount + HAL restart already went through; only a follow-up step lost the ADB link.
                    lastVerified = rootAfter;
                    return ok("Enabled " + rootAfter.summary() + " (follow-up ADB step failed: " + e.getMessage() + ")",
                        rootAfter, true);
                }
                return fail("Loopback ADB failed: " + e.getMessage()
                    + " (needs adbd on 127.0.0.1:5555 — persist.adb.tcp.port=5555, ro.adb.secure=0)", local, halRestarted);
            } catch (RuntimeException e) {
                return fail("HAL patch aborted: " + e.getMessage(), local, halRestarted);
            } finally {
                if (adb != null) {
                    adb.close();
                    if (firewallExternalTcp5555) dropRootLocked();
                }
            }
        }
    }

    /** Pops the bind mount(s) and restarts vendor.audio-hal on the stock 960x4 (40 ms) config. Blocking. */
    public static Result restoreStock(Context ctx) {
        synchronized (ROOT_LOCK) {
            LocalAdbClient adb = null;
            try {
                adb = LocalAdbClient.connectAsRoot();
                String out = sh(adb, UNMOUNT_ALL + "setprop ctl.restart vendor.audio-hal; echo DUDU_RESTORED");
                lastVerified = null;
                HalStatus root = HalStatus.parse(sh(adb, "cat " + PCM_PATH), "root");
                sleepQuiet(HAL_SETTLE_MS);
                boolean ok = out.contains("DUDU_RESTORED") && root.isValid() && !root.isLowLatency();
                return ok ? ok("Stock HAL restored: " + root.summary(), root, true)
                          : fail("Restore incomplete: " + out.trim(), root, true);
            } catch (IOException e) {
                return fail("Loopback ADB failed: " + e.getMessage(), inspectStatus(), false);
            } finally {
                if (adb != null) {
                    adb.close();
                    if (isFirewallEnabled(ctx)) dropRootLocked();
                }
            }
        }
    }

    /** Adds (block) or removes the "drop non-loopback TCP 5555" iptables/ip6tables rules. Blocking. */
    public static Result setWifiAdbFirewall(boolean blockExternal) {
        synchronized (ROOT_LOCK) {
            LocalAdbClient adb = null;
            boolean blocked = false;
            try {
                adb = LocalAdbClient.connectAsRoot();
                String out = sh(adb, (blockExternal ? FW_ADD : FW_DEL) + "; " + FW_CHECK);
                boolean v4on = out.contains("FW4=ON");
                boolean v6on = out.contains("FW6=ON");
                boolean ok = blockExternal ? v4on : (!v4on && !v6on);
                blocked = blockExternal && v4on;
                if (!blockExternal) dropRootOwed = false;
                String msg = (blockExternal ? "Wi-Fi ADB 5555 blocked" : "Wi-Fi ADB 5555 allowed")
                    + " (IPv4 " + (v4on ? "DROP" : "open") + ", IPv6 " + (v6on ? "DROP" : "open") + ")";
                return ok ? ok(msg, null, false) : fail(msg, null, false);
            } catch (IOException e) {
                return fail("Loopback ADB failed: " + e.getMessage(), null, false);
            } finally {
                if (adb != null) adb.close();
                if (blocked) dropRootLocked();
            }
        }
    }

    // ======================= preferences =======================

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isAutoBootEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO_BOOT, true);
    }

    public static void setAutoBootEnabled(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_AUTO_BOOT, on).apply();
    }

    public static int getTargetPeriod(Context ctx) {
        int p = prefs(ctx).getInt(KEY_TARGET_PERIOD, DEFAULT_PERIOD);
        try {
            validatePeriod(p);
            return p;
        } catch (IllegalArgumentException e) {
            return DEFAULT_PERIOD;
        }
    }

    public static void setTargetPeriod(Context ctx, int periodSize) {
        validatePeriod(periodSize);
        prefs(ctx).edit().putInt(KEY_TARGET_PERIOD, periodSize).apply();
    }

    public static boolean isFirewallEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_FIREWALL, false);
    }

    public static void setFirewallEnabled(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_FIREWALL, on).apply();
    }

    // ======================= helpers =======================

    private static String sh(LocalAdbClient adb, String cmd) throws IOException {
        return adb.openServiceAndRead("shell:" + cmd);
    }

    private static Result ok(String msg, HalStatus st, boolean restarted) {
        Log.i(TAG, "OK: " + msg);
        return new Result(true, msg, st, restarted);
    }

    private static Result fail(String msg, HalStatus st, boolean restarted) {
        Log.w(TAG, "FAIL: " + msg);
        return new Result(false, msg, st, restarted);
    }

    private static String readFile(String path) throws IOException {
        try (InputStream is = new FileInputStream(path)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = is.read(b)) > 0) bo.write(b, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
