package com.dudu.karaokelab.mode;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Minimal pure-Java ADB v1 wire-protocol client for the device's own adbd on 127.0.0.1:5555.
 *
 * Works on the DUDU7 because stock firmware ships ro.adb.secure=0 + ro.debuggable=1 and
 * persist.adb.tcp.port=5555 survives cold boots, so the app can talk to adbd over loopback
 * (needs android.permission.INTERNET) and run "root:" + "shell:" services with no laptop.
 */
public final class LocalAdbClient implements Closeable {
    private static final String TAG = "DUDU_HAL";

    public static final String HOST = "127.0.0.1";
    public static final int PORT = 5555;
    /** Package-private so host tests can point the client at a fake adbd. */
    static int targetPort = PORT;
    private static final int CONNECT_TIMEOUT_MS = 2500;
    private static final int READ_TIMEOUT_MS = 6000;

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_WRTE = 0x45545257;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_VERSION = 0x01000000;
    private static final int MAX_DATA = 65536;

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private int nextLocalId = 1;
    private int maxPayload = 4096; // legacy v1 floor until adbd's CNXN reply tells us more

    private static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private LocalAdbClient(Socket s) throws IOException {
        socket = s;
        in = new DataInputStream(s.getInputStream());
        out = s.getOutputStream();
    }

    /** Opens a TCP connection and performs the CNXN handshake. */
    public static LocalAdbClient connect() throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(HOST, targetPort), CONNECT_TIMEOUT_MS);
            s.setSoTimeout(READ_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            LocalAdbClient c = new LocalAdbClient(s);
            c.send(A_CNXN, A_VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.UTF_8));
            Msg m = c.read();
            if (m.cmd == A_AUTH) throw new IOException("adbd requires RSA auth (ro.adb.secure=1?)");
            if (m.cmd != A_CNXN) throw new IOException(String.format("adbd handshake: unexpected 0x%08x", m.cmd));
            if (m.arg1 > 0) c.maxPayload = Math.min(MAX_DATA, m.arg1);
            return c;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    /**
     * Opens an ADB service stream (e.g. "shell:id", "root:"), collects all WRTE output until CLSE.
     * Output cut short by a read timeout or a lost link is an error, never a (partial) success. The one
     * exception is "root:", where adbd restarts itself and may drop the link right after its reply.
     */
    public String openServiceAndRead(String service) throws IOException {
        int localId = nextLocalId++;
        send(A_OPEN, localId, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int remoteId = 0;
        boolean opened = false;
        while (true) {
            Msg m;
            try {
                m = read();
            } catch (SocketTimeoutException timeout) {
                throw timeout;
            } catch (IOException eof) {
                if (buf.size() > 0 && service.startsWith("root:")) break;
                throw eof;
            }
            if (m.arg1 != localId) continue; // not our stream
            if (m.cmd == A_OKAY) {
                opened = true;
                remoteId = m.arg0;
            } else if (m.cmd == A_WRTE) {
                remoteId = m.arg0;
                opened = true;
                if (m.data != null) buf.write(m.data, 0, m.data.length);
                send(A_OKAY, localId, remoteId, null);
            } else if (m.cmd == A_CLSE) {
                if (opened) {
                    try { send(A_CLSE, localId, remoteId, null); } catch (IOException ignored) {}
                } else if (buf.size() == 0) {
                    throw new IOException("adbd refused service '" + firstWord(service) + "'");
                }
                break;
            }
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Largest OPEN/WRTE payload adbd accepts on this connection (bytes, incl. trailing NUL). */
    public int maxPayload() {
        return maxPayload;
    }

    @Override
    public void close() {
        try { socket.close(); } catch (IOException ignored) {}
    }

    /** Connects without escalating to root and runs a single shell command (fast, ~30 ms). */
    public static String runShell(String shellCmd) throws IOException {
        LocalAdbClient c = connect();
        try {
            return c.openServiceAndRead("shell:" + shellCmd);
        } finally {
            c.close();
        }
    }

    /**
     * Connects, escalates adbd to root (reconnecting if adbd restarts), verifies uid=0 and runs the
     * shell commands in order on the same connection. Returns the concatenated output.
     */
    public static String runAsRoot(String... shellCmds) throws IOException {
        LocalAdbClient c = connectAsRoot();
        try {
            StringBuilder sb = new StringBuilder();
            for (String cmd : shellCmds) sb.append(c.openServiceAndRead("shell:" + cmd));
            return sb.toString();
        } finally {
            c.close();
        }
    }

    /** Returns a connected client whose shell runs as uid 0. Caller must close(). */
    public static LocalAdbClient connectAsRoot() throws IOException {
        LocalAdbClient c = connect();
        String rootReply;
        try {
            rootReply = c.openServiceAndRead("root:");
        } catch (IOException e) {
            rootReply = "restarting (link dropped: " + e.getMessage() + ")";
        }
        if (rootReply.contains("restarting")) {
            Log.i(TAG, "adbd restarting as root: " + rootReply.trim());
            c.close();
            sleep(1300);
            IOException last = null;
            c = null;
            for (int attempt = 0; attempt < 3 && c == null; attempt++) {
                if (attempt > 0) sleep(500);
                try {
                    c = connect();
                } catch (IOException e) {
                    last = e;
                }
            }
            if (c == null) throw new IOException("adbd did not come back after root restart: "
                + (last != null ? last.getMessage() : "?"), last);
        }
        String id;
        try {
            id = c.openServiceAndRead("shell:id");
        } catch (IOException e) {
            c.close();
            throw e;
        }
        if (!id.contains("uid=0")) {
            c.close();
            throw new IOException("adbd shell is not root: " + id.trim()
                + (rootReply.isEmpty() ? "" : " | root: " + rootReply.trim()));
        }
        return c;
    }

    // ---------------- wire format ----------------

    private void send(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int len = data != null ? data.length : 0;
        long crc = 0;
        for (int i = 0; i < len; i++) crc += (data[i] & 0xFF);
        ByteBuffer hdr = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(cmd).putInt(arg0).putInt(arg1).putInt(len).putInt((int) crc).putInt(cmd ^ 0xFFFFFFFF);
        if (len > 0) hdr.put(data);
        out.write(hdr.array());
        out.flush();
    }

    private Msg read() throws IOException {
        byte[] h = new byte[24];
        in.readFully(h);
        ByteBuffer bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = bb.getInt();
        m.arg0 = bb.getInt();
        m.arg1 = bb.getInt();
        int len = bb.getInt();
        bb.getInt(); // checksum (not validated; newer adbd sends 0)
        int magic = bb.getInt();
        if (magic != (m.cmd ^ 0xFFFFFFFF)) throw new IOException("adb: bad magic");
        if (len < 0 || len > 1024 * 1024) throw new IOException("adb: bad payload length " + len);
        m.data = new byte[len];
        if (len > 0) in.readFully(m.data);
        return m;
    }

    private static String firstWord(String s) {
        int i = s.indexOf(' ');
        return i > 0 ? s.substring(0, i) + " ..." : s;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
