package com.dudu.karaokelab.dsp;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

public class DspSnapshot {
    public static final int[] TRACKED_U_CODES = new int[] {
        1, 8, 9, 10, 11, 18, 20, 25, 27, 29, 30, 31, 32, 33, 34, 52, 53, 55, 63, 68, 69, 70, 77, 85, 93, 94
    };

    public final TreeMap<Integer, int[]> singles = new TreeMap<>();
    public final TreeMap<Integer, TreeMap<Integer, Integer>> indexed = new TreeMap<>();

    public static boolean isTrackedCode(int u) {
        for (int c : TRACKED_U_CODES) if (c == u) return true;
        return false;
    }

    public static boolean isIndexedCode(int u) {
        switch (u) {
            case 9: case 18: case 20: case 27: case 29: case 30:
            case 31: case 34: case 53: case 63: case 68: case 69:
            case 77: case 94:
                return true;
            default:
                return false;
        }
    }

    public synchronized void record(int u, int[] ints) {
        if (ints == null || ints.length == 0) return;
        if (isIndexedCode(u) && ints.length >= 2) {
            TreeMap<Integer, Integer> map = indexed.get(u);
            if (map == null) {
                map = new TreeMap<>();
                indexed.put(u, map);
            }
            map.put(ints[0], ints[1]);
        } else {
            singles.put(u, Arrays.copyOf(ints, ints.length));
        }
    }

    public synchronized DspSnapshot copy() {
        DspSnapshot out = new DspSnapshot();
        for (Map.Entry<Integer, int[]> e : singles.entrySet()) {
            out.singles.put(e.getKey(), Arrays.copyOf(e.getValue(), e.getValue().length));
        }
        for (Map.Entry<Integer, TreeMap<Integer, Integer>> e : indexed.entrySet()) {
            out.indexed.put(e.getKey(), new TreeMap<>(e.getValue()));
        }
        return out;
    }

    public synchronized int getModuleId() {
        int[] v = singles.get(1);
        return (v != null && v.length > 0) ? v[0] : -1;
    }

    public synchronized int getMicGainDb() {
        int[] v = singles.get(93);
        return (v != null && v.length > 0) ? v[0] : 0;
    }

    public synchronized int getTa(int mask) {
        TreeMap<Integer, Integer> m = indexed.get(34);
        if (m == null) return -1;
        Integer v = m.get(mask);
        return v != null ? v : -1;
    }

    public synchronized String taSummary() {
        int fl = getTa(0x11000);
        int fr = getTa(0x12000);
        int rl = getTa(0x21000);
        int rr = getTa(0x22000);
        if (fl < 0 && fr < 0 && rl < 0 && rr < 0) return "TA: (not received)";
        int max = Math.max(Math.max(fl, fr), Math.max(rl, rr));
        int min = Math.min(Math.min(fl < 0 ? max : fl, fr < 0 ? max : fr),
                           Math.min(rl < 0 ? max : rl, rr < 0 ? max : rr));
        double spreadMs = Math.max(0, max - min) * 0.08;
        return String.format("TA FL:%d FR:%d RL:%d RR:%d (spread ~%.1f ms @96k)", fl, fr, rl, rr, spreadMs);
    }

    public synchronized JSONObject toJson() {
        JSONObject root = new JSONObject();
        try {
            JSONObject sObj = new JSONObject();
            for (Map.Entry<Integer, int[]> e : singles.entrySet()) {
                JSONArray a = new JSONArray();
                for (int v : e.getValue()) a.put(v);
                sObj.put(String.valueOf(e.getKey()), a);
            }
            JSONObject iObj = new JSONObject();
            for (Map.Entry<Integer, TreeMap<Integer, Integer>> e : indexed.entrySet()) {
                JSONObject m = new JSONObject();
                for (Map.Entry<Integer, Integer> kv : e.getValue().entrySet()) {
                    m.put(String.valueOf(kv.getKey()), kv.getValue());
                }
                iObj.put(String.valueOf(e.getKey()), m);
            }
            root.put("singles", sObj);
            root.put("indexed", iObj);
        } catch (Exception ignored) {}
        return root;
    }

    public static DspSnapshot fromJson(String json) {
        DspSnapshot snap = new DspSnapshot();
        if (json == null || json.isEmpty()) return snap;
        try {
            JSONObject root = new JSONObject(json);
            JSONObject sObj = root.optJSONObject("singles");
            if (sObj != null) {
                Iterator<String> it = sObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    JSONArray a = sObj.getJSONArray(k);
                    int[] arr = new int[a.length()];
                    for (int i = 0; i < a.length(); i++) arr[i] = a.getInt(i);
                    snap.singles.put(Integer.parseInt(k), arr);
                }
            }
            JSONObject iObj = root.optJSONObject("indexed");
            if (iObj != null) {
                Iterator<String> it = iObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    JSONObject m = iObj.getJSONObject(k);
                    TreeMap<Integer, Integer> map = new TreeMap<>();
                    Iterator<String> kit = m.keys();
                    while (kit.hasNext()) {
                        String mk = kit.next();
                        map.put(Integer.parseInt(mk), m.getInt(mk));
                    }
                    snap.indexed.put(Integer.parseInt(k), map);
                }
            }
        } catch (Exception ignored) {}
        return snap;
    }
}
