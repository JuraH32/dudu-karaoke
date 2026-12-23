package com.dudu.karaokelab.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Standalone uid-0 playback-capture helper, started by {@link VocalRemoverSession} through the local
 * root adbd (never instantiated inside the app process):
 *
 * <pre>
 *   CLASSPATH=base.apk app_process /system/bin com.dudu.karaokelab.audio.RootAudioCaptureMain \
 *       &lt;loopbackPort&gt; &lt;targetUid&gt; &lt;excludeUid&gt; &lt;token&gt;
 * </pre>
 *
 * Registers a dynamic {@code AudioPolicy} for the player's UID, connects to 127.0.0.1:port, sends
 * "DKVR", one mode byte and the ASCII token it was launched with (proves to the app that this is its own
 * helper and not another local process), then streams 48 kHz stereo PCM16LE in 480-frame blocks until EOF.
 *
 * <p>Two mixes are tried in order (both checked against AOSP android13-release):
 * <ol>
 *   <li>{@link #MODE_TEE}: LOOP_BACK|RENDER + allowPrivilegedPlaybackCapture. The player stays audible.
 *       Stock Android 13 caps privileged capture at 16 kHz MONO (AudioMix.canBeUsedForPrivilegedMediaCapture,
 *       enforced by AudioMix.Builder.build() and again by AudioService), so at 48 kHz stereo this only
 *       succeeds on a ROM without that cap.</li>
 *   <li>{@link #MODE_REROUTE}: LOOP_BACK only. AudioPolicyMix::mixMatch applies the 0x400
 *       (NO_MEDIA_PROJECTION) opt-out only to LOOP_BACK|RENDER mixes, and the format cap applies only to
 *       the privileged flag, so this captures Spotify at 48 kHz stereo. The player is routed INTO the
 *       capture instead of the speakers, so the source is silenced by routing: it must NOT be muted with
 *       AppOps as well (that would mute the captured signal).</li>
 * </ol>
 * AudioService links the policy to this process's binder: if the helper dies for any reason, the policy is
 * removed and the player goes back to the speakers by itself.
 */
public final class RootAudioCaptureMain {
    private static final String TAG = "DUDU_VR_ROOT";

    static final byte[] MAGIC = "DKVR".getBytes(StandardCharsets.US_ASCII);
    static final byte MODE_TEE = 'T';
    static final byte MODE_REROUTE = 'R';

    /** IPv4 on both ends: on Android InetAddress.getLoopbackAddress() is ::1, which 127.0.0.1 cannot reach. */
    static InetAddress loopback() throws java.net.UnknownHostException {
        return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    }

    static final int SAMPLE_RATE = 48000;
    static final int BLOCK_FRAMES = 480;
    static final int BLOCK_BYTES = BLOCK_FRAMES * 4;

    // Hidden constants (AudioMixingRule / AudioMix, android13-release)
    private static final int RULE_MATCH_ATTRIBUTE_USAGE = 0x1;
    private static final int RULE_MATCH_UID = 0x1 << 2;
    private static final int ROUTE_FLAG_RENDER = 0x1;
    private static final int ROUTE_FLAG_LOOP_BACK = 0x1 << 1;

    private static final String PKG = "android.media.audiopolicy.";

    private static volatile boolean stopping = false;

    private RootAudioCaptureMain() {}

    /** A registered policy and its capture record. */
    private static final class Capture {
        Object policy;
        AudioRecord rec;
        byte mode;
    }

    public static void main(String[] args) {
        int rc = 1;
        Capture cap = null;
        AudioManager am = null;
        Socket sock = null;
        try {
            if (args.length < 4) {
                throw new IllegalArgumentException("usage: <loopbackPort> <targetUid> <excludeUid> <token>");
            }
            final int port = Integer.parseInt(args[0]);
            final int uid = Integer.parseInt(args[1]);
            final int excludeUid = Integer.parseInt(args[2]);
            final byte[] token = args[3].getBytes(StandardCharsets.US_ASCII);
            info("start: my uid=" + Process.myUid() + " pid=" + Process.myPid() + " port=" + port
                + " target uid=" + uid + " exclude uid=" + excludeUid);
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}

            if (Looper.getMainLooper() == null) prepareMainLooper();
            Context ctx = systemContext();
            am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) throw new IllegalStateException("no AudioManager in system context");

            try {
                cap = open(ctx, am, uid, excludeUid, MODE_TEE);
            } catch (Throwable t) {
                info("privileged 48 kHz stereo tee not available (" + describe(t) + ") - using LOOP_BACK re-route");
                cap = open(ctx, am, uid, excludeUid, MODE_REROUTE);
            }

            sock = new Socket(loopback(), port);
            sock.setTcpNoDelay(true);
            cap.rec.startRecording();
            if (cap.rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("AudioRecord did not start recording");
            }
            OutputStream out = sock.getOutputStream();
            out.write(MAGIC);
            out.write(cap.mode);
            out.write(token);
            out.flush();
            info("streaming, mode=" + (char) cap.mode);
            watchForEof(sock);
            stream(cap.rec, out);
            rc = 0;
        } catch (Throwable t) {
            if (stopping) rc = 0;
            else error("capture failed: " + describe(t), t);
        } finally {
            // Unregister FIRST so a re-routed player returns to the speakers with the least delay.
            if (cap != null) close(am, cap);
            if (sock != null) { try { sock.close(); } catch (Throwable ignored) {} }
            info("exit rc=" + rc);
            System.exit(rc);
        }
    }

    // ==================== streaming ====================

    private static void stream(AudioRecord rec, OutputStream out) throws Exception {
        final byte[] buf = new byte[BLOCK_BYTES]; // PCM16 is native-endian = little-endian on Android
        while (!stopping) {
            int off = 0;
            while (off < buf.length) {
                int n = rec.read(buf, off, buf.length - off, AudioRecord.READ_BLOCKING);
                if (n < 0) throw new IllegalStateException("AudioRecord.read error " + n);
                if (n == 0) {
                    if (stopping) return;
                    Thread.sleep(2);
                }
                off += n;
            }
            out.write(buf, 0, buf.length); // IOException once the app closes its end
        }
    }

    /** The app never sends data: read() returning means it closed the socket (or died), so exit even if capture is stuck. */
    private static void watchForEof(final Socket s) {
        Thread t = new Thread(() -> {
            try {
                InputStream in = s.getInputStream();
                while (in.read() >= 0) { /* ignore */ }
            } catch (Throwable ignored) {}
            stopping = true;
            try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            Runtime.getRuntime().halt(0); // binder death makes AudioService drop the policy
        }, "DkvrEofWatch");
        t.setDaemon(true);
        t.start();
    }

    // ==================== AudioPolicy (reflection: hidden system API) ====================

    private static Capture open(Context ctx, AudioManager am, int uid, int excludeUid, byte mode) throws Exception {
        final boolean tee = mode == MODE_TEE;
        Class<?> ruleCls = Class.forName(PKG + "AudioMixingRule");
        Class<?> ruleBuilderCls = Class.forName(PKG + "AudioMixingRule$Builder");
        Class<?> mixCls = Class.forName(PKG + "AudioMix");
        Class<?> mixBuilderCls = Class.forName(PKG + "AudioMix$Builder");
        Class<?> policyCls = Class.forName(PKG + "AudioPolicy");
        Class<?> policyBuilderCls = Class.forName(PKG + "AudioPolicy$Builder");

        Object rb = ruleBuilderCls.getConstructor().newInstance();
        if (tee) allowPrivilegedCapture(ruleBuilderCls, rb);
        Method addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes.class, int.class);
        int[] usages = { AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN };
        for (int usage : usages) {
            addRule.invoke(rb, new AudioAttributes.Builder().setUsage(usage).build(), RULE_MATCH_ATTRIBUTE_USAGE);
        }
        if (uid > 0) {
            ruleBuilderCls.getMethod("addMixRule", int.class, Object.class)
                .invoke(rb, RULE_MATCH_UID, Integer.valueOf(uid));
        } else if (excludeUid > 0) {
            // Capturing every player: never capture (or re-route!) our own replay track.
            ruleBuilderCls.getMethod("excludeMixRule", int.class, Object.class)
                .invoke(rb, RULE_MATCH_UID, Integer.valueOf(excludeUid));
        }
        Object rule = ruleBuilderCls.getMethod("build").invoke(rb);

        // AudioMix formats use OUTPUT channel masks; createAudioRecordSink() converts to CHANNEL_IN_*.
        AudioFormat fmt = new AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build();
        Object mb = mixBuilderCls.getConstructor(ruleCls).newInstance(rule);
        mixBuilderCls.getMethod("setFormat", AudioFormat.class).invoke(mb, fmt);
        mixBuilderCls.getMethod("setRouteFlags", int.class)
            .invoke(mb, tee ? (ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER) : ROUTE_FLAG_LOOP_BACK);
        Object mix = mixBuilderCls.getMethod("build").invoke(mb);

        Object pb = policyBuilderCls.getConstructor(Context.class).newInstance(ctx);
        policyBuilderCls.getMethod("addMix", mixCls).invoke(pb, mix);
        Capture c = new Capture();
        c.mode = mode;
        c.policy = policyBuilderCls.getMethod("build").invoke(pb);
        int res = (Integer) AudioManager.class.getMethod("registerAudioPolicy", policyCls).invoke(am, c.policy);
        if (res != 0) { // AudioManager.SUCCESS
            throw new IllegalStateException("registerAudioPolicy returned " + res + " (see AudioService in logcat)");
        }
        try {
            c.rec = (AudioRecord) policyCls.getMethod("createAudioRecordSink", mixCls).invoke(c.policy, mix);
            if (c.rec == null) throw new IllegalStateException("createAudioRecordSink returned null");
            if (c.rec.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("capture AudioRecord not initialized");
            }
        } catch (Throwable t) {
            close(am, c);
            throw t;
        }
        info("AudioPolicy registered: mode=" + (char) mode + " uid=" + uid + " format=" + c.rec.getFormat());
        return c;
    }

    /** Android 13 names it allowPrivilegedPlaybackCapture; other releases use the *Media* spelling. */
    private static void allowPrivilegedCapture(Class<?> ruleBuilderCls, Object rb) throws Exception {
        Method m;
        try {
            m = ruleBuilderCls.getMethod("allowPrivilegedPlaybackCapture", boolean.class);
        } catch (NoSuchMethodException e) {
            m = ruleBuilderCls.getMethod("allowPrivilegedMediaPlaybackCapture", boolean.class);
        }
        m.invoke(rb, true);
    }

    private static void close(AudioManager am, Capture c) {
        if (c.rec != null) { try { c.rec.stop(); } catch (Throwable ignored) {} }
        if (am != null && c.policy != null) {
            try {
                Class<?> policyCls = Class.forName(PKG + "AudioPolicy");
                Method m;
                try {
                    // Synchronous: this process exits right after.
                    m = AudioManager.class.getMethod("unregisterAudioPolicy", policyCls);
                } catch (NoSuchMethodException e) {
                    m = AudioManager.class.getMethod("unregisterAudioPolicyAsync", policyCls);
                }
                m.invoke(am, c.policy);
            } catch (Throwable t) {
                error("unregister policy: " + describe(t), t); // binder death still removes it
            }
        }
        if (c.rec != null) { try { c.rec.release(); } catch (Throwable ignored) {} }
    }

    // ==================== system context ====================

    @SuppressWarnings("deprecation")
    private static void prepareMainLooper() {
        Looper.prepareMainLooper();
    }

    private static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread;
        try {
            thread = at.getMethod("systemMain").invoke(null);
        } catch (Throwable t) {
            info("ActivityThread.systemMain failed (" + describe(t) + "), trying currentActivityThread");
            thread = at.getMethod("currentActivityThread").invoke(null);
        }
        if (thread == null) throw new IllegalStateException("no ActivityThread");
        Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
        if (ctx == null) throw new IllegalStateException("no system Context");
        return ctx;
    }

    // ==================== diagnostics (logcat + /data/local/tmp/dudu_vr_root.log) ====================

    private static String describe(Throwable t) {
        while (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private static void info(String s) {
        System.err.println(TAG + ": " + s);
        Log.i(TAG, s);
    }

    private static void error(String s, Throwable t) {
        System.err.println(TAG + ": " + s);
        t.printStackTrace();
        Log.e(TAG, s, t);
    }
}
