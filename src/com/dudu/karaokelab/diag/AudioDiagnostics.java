package com.dudu.karaokelab.diag;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecordingConfiguration;
import android.media.MicrophoneInfo;
import android.os.Build;
import android.os.SystemClock;
import com.dudu.karaokelab.audio.NativeAudioEngine;
import com.dudu.karaokelab.dsp.DspSnapshot;
import com.dudu.karaokelab.dsp.SyuDspClient;
import com.dudu.karaokelab.usb.UsbAudioHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.List;

public class AudioDiagnostics {

    /** Non-blocking check for media.aaudio binder service (avoids 25s hang on devices without MMAP!). */
    public static boolean hasMediaAAudioService() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object b = sm.getMethod("checkService", String.class).invoke(null, "media.aaudio");
            return b != null;
        } catch (Throwable t) {
            // Fallback: check aaudio.mmap_policy property
            try {
                Process p = Runtime.getRuntime().exec(new String[] { "getprop", "aaudio.mmap_policy" });
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String v = br.readLine();
                br.close();
                return "2".equals(v) || "3".equals(v);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    public static final String ADB_COMMANDS =
        "# Run on Mac while Karaoke Lab is streaming (captures Unisoc HAL + AudioFlinger + AK7739):\n" +
        "adb shell dumpsys media.audio_flinger > af.txt\n" +
        "adb shell dumpsys media.audio_policy > ap.txt\n" +
        "adb shell dumpsys media.aaudio > aa.txt\n" +
        "adb shell cat /vendor/etc/audio_policy_configuration.xml > apc.xml\n" +
        "adb shell cat /vendor/etc/audio_effects.xml > effects.xml 2>/dev/null\n" +
        "adb shell 'for f in /proc/asound/card*/pcm*/sub0/hw_params; do echo === $f; cat $f; done' > hw_params.txt\n" +
        "adb shell getprop | grep -iE 'lsec|fyt|syu|dsp|audio|aaudio|af\\.|tdm|i2s|mic' > props.txt\n" +
        "adb pull /sdcard/Download/ .\n";

    public static String deviceTypeName(int t) {
        switch (t) {
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "BUILTIN_EARPIECE";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "BUILTIN_SPEAKER";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "WIRED_HEADSET";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "WIRED_HEADPHONES";
            case AudioDeviceInfo.TYPE_LINE_ANALOG: return "LINE_ANALOG";
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return "LINE_DIGITAL";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "BT_SCO";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "BT_A2DP";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB_DEVICE";
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return "USB_ACCESSORY";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "BUILTIN_MIC";
            case AudioDeviceInfo.TYPE_FM: return "FM";
            case AudioDeviceInfo.TYPE_FM_TUNER: return "FM_TUNER";
            case AudioDeviceInfo.TYPE_AUX_LINE: return "AUX_LINE";
            case AudioDeviceInfo.TYPE_BUS: return "BUS";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB_HEADSET";
            default: return "TYPE_" + t;
        }
    }

    public static JSONObject collectJson(Context ctx, UsbAudioHelper usbHelper, SyuDspClient dspClient) {
        JSONObject root = new JSONObject();
        try {
            PackageManager pm = ctx.getPackageManager();
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);

            JSONObject dev = new JSONObject();
            dev.put("manufacturer", Build.MANUFACTURER);
            dev.put("model", Build.MODEL);
            dev.put("device", Build.DEVICE);
            dev.put("board", Build.BOARD);
            dev.put("hardware", Build.HARDWARE);
            dev.put("android", Build.VERSION.RELEASE);
            dev.put("sdk", Build.VERSION.SDK_INT);
            dev.put("fingerprint", Build.FINGERPRINT);
            dev.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown");
            dev.put("uptime_s", SystemClock.elapsedRealtime() / 1000L);
            root.put("device", dev);

            JSONObject feats = new JSONObject();
            feats.put("low_latency", pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY));
            feats.put("pro_audio", pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_PRO));
            feats.put("audio_output", pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_OUTPUT));
            feats.put("microphone", pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE));
            feats.put("usb_host", pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST));
            feats.put("automotive", pm.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE));
            feats.put("aaudio_mmap_dlsym", NativeAudioEngine.nativeHasMMapApi());
            feats.put("aaudio_mmap_service", hasMediaAAudioService());
            root.put("features", feats);

            JSONObject props = new JSONObject();
            props.put("output_sample_rate", am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE));
            props.put("output_frames_per_buffer", am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER));
            props.put("support_unprocessed", am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
            props.put("mode", am.getMode());
            props.put("music_active", am.isMusicActive());
            props.put("mic_mute", am.isMicrophoneMute());
            root.put("audio_manager", props);

            // Devices
            JSONArray inputs = new JSONArray();
            JSONArray outputs = new JSONArray();
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_ALL)) {
                JSONObject o = new JSONObject();
                o.put("id", d.getId());
                o.put("type", deviceTypeName(d.getType()));
                o.put("type_code", d.getType());
                o.put("name", String.valueOf(d.getProductName()));
                o.put("address", d.getAddress());
                o.put("rates", Arrays.toString(d.getSampleRates()));
                o.put("channels", Arrays.toString(d.getChannelCounts()));
                o.put("encodings", Arrays.toString(d.getEncodings()));
                if (d.isSource()) inputs.put(o);
                if (d.isSink()) outputs.put(o);
            }
            root.put("input_devices", inputs);
            root.put("output_devices", outputs);

            // API 33 routing per usage
            if (Build.VERSION.SDK_INT >= 33) {
                JSONObject routing = new JSONObject();
                int[] usages = { AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                    AudioAttributes.USAGE_VOICE_COMMUNICATION };
                String[] names = { "MEDIA", "GAME", "NAV", "SONIFICATION", "VOICE_COMM" };
                for (int i = 0; i < usages.length; i++) {
                    AudioAttributes aa = new AudioAttributes.Builder().setUsage(usages[i]).build();
                    List<AudioDeviceInfo> devs = am.getAudioDevicesForAttributes(aa);
                    JSONArray arr = new JSONArray();
                    for (AudioDeviceInfo d : devs) {
                        arr.put(d.getId() + ":" + deviceTypeName(d.getType()) + "(" + d.getProductName() + ")");
                    }
                    routing.put(names[i], arr);
                }
                root.put("routing_per_usage", routing);
            }

            // Microphones
            try {
                List<MicrophoneInfo> mics = am.getMicrophones();
                JSONArray micArr = new JSONArray();
                for (MicrophoneInfo m : mics) {
                    JSONObject mo = new JSONObject();
                    mo.put("id", m.getId());
                    mo.put("desc", m.getDescription());
                    mo.put("type", deviceTypeName(m.getType()));
                    mo.put("address", m.getAddress());
                    mo.put("location", m.getLocation());
                    micArr.put(mo);
                }
                root.put("microphones", micArr);
            } catch (Throwable t) {
                root.put("microphones_error", t.getMessage());
            }

            // Active playback / recording
            try {
                JSONArray activeRec = new JSONArray();
                for (AudioRecordingConfiguration c : am.getActiveRecordingConfigurations()) {
                    activeRec.put("src=" + c.getClientAudioSource() + " dev="
                        + (c.getAudioDevice() != null ? deviceTypeName(c.getAudioDevice().getType()) : "null")
                        + " silenced=" + c.isClientSilenced());
                }
                root.put("active_recordings", activeRec);
                JSONArray activePlay = new JSONArray();
                for (AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations()) {
                    activePlay.put("usage=" + c.getAudioAttributes().getUsage());
                }
                root.put("active_playbacks", activePlay);
            } catch (Throwable ignored) {}

            // ALSA / /dev/snd check
            JSONObject alsa = new JSONObject();
            File sndDir = new File("/dev/snd");
            String[] sndList = sndDir.list();
            if (sndList != null) {
                int readable = 0;
                for (String s : sndList) if (new File(sndDir, s).canRead()) readable++;
                alsa.put("dev_snd_nodes", sndList.length);
                alsa.put("dev_snd_readable", readable);
            } else {
                alsa.put("dev_snd", "denied_or_empty");
            }
            alsa.put("proc_asound_cards", readSmallFile("/proc/asound/cards"));
            alsa.put("proc_asound_pcm", readSmallFile("/proc/asound/pcm"));
            root.put("alsa", alsa);

            // System props (filtered)
            root.put("sysprops", collectAudioProps());

            // USB audio
            root.put("usb_audio_summary", usbHelper != null ? usbHelper.buildDiagnosticSummary() : "n/a");

            // com.syu.ms + AK7739
            JSONObject dsp = new JSONObject();
            try {
                PackageInfo pi = pm.getPackageInfo("com.syu.ms", 0);
                dsp.put("syu_ms_installed", true);
                dsp.put("syu_ms_version", pi.versionName);
            } catch (Exception e) {
                dsp.put("syu_ms_installed", false);
            }
            if (dspClient != null) {
                dsp.put("bound", dspClient.isConnected());
                DspSnapshot snap = dspClient.captureCurrent();
                dsp.put("module_id", snap.getModuleId());
                dsp.put("mic_gain_db", snap.getMicGainDb());
                dsp.put("ta_summary", snap.taSummary());
                dsp.put("snapshot", snap.toJson());
            }
            root.put("ak7739", dsp);
        } catch (Throwable t) {
            try { root.put("error", t.getMessage()); } catch (Exception ignored) {}
        }
        return root;
    }

    public static String formatHumanReport(JSONObject j) {
        StringBuilder sb = new StringBuilder();
        try {
            JSONObject dev = j.optJSONObject("device");
            JSONObject f = j.optJSONObject("features");
            JSONObject am = j.optJSONObject("audio_manager");
            if (dev != null) {
                sb.append("=== DEVICE ===\n")
                  .append(dev.optString("manufacturer")).append(" ").append(dev.optString("model"))
                  .append(" (").append(dev.optString("device")).append(", Android ").append(dev.optString("android"))
                  .append(" API ").append(dev.optInt("sdk")).append(", ").append(dev.optString("abi")).append(")\n\n");
            }
            if (f != null && am != null) {
                sb.append("=== ANDROID AUDIO CAPABILITIES ===\n")
                  .append("LOW_LATENCY=").append(f.optBoolean("low_latency"))
                  .append("  PRO_AUDIO=").append(f.optBoolean("pro_audio"))
                  .append("  USB_HOST=").append(f.optBoolean("usb_host"))
                  .append("  MMAP_SVC=").append(f.optBoolean("aaudio_mmap_service")).append("\n")
                  .append("Native Rate=").append(am.optString("output_sample_rate"))
                  .append(" Hz   FramesPerBurst=").append(am.optString("output_frames_per_buffer"))
                  .append("   UNPROCESSED=").append(am.optString("support_unprocessed"))
                  .append("   Mode=").append(am.optInt("mode")).append("\n");
                JSONArray actRec = j.optJSONArray("active_recordings");
                if (actRec != null && actRec.length() > 0) {
                    sb.append("ACTIVE BG RECORDERS (").append(actRec.length()).append("): ").append(actRec.toString())
                      .append("\n  -> WARNING: Background mic client (e.g. Hey Google hotword) can lock Built-In Mic to 16 kHz / ~95 ms! Use USB mic or disable Hey Google.\n");
                }
                sb.append("\n");
            }
            JSONArray ins = j.optJSONArray("input_devices");
            if (ins != null) {
                sb.append("=== INPUT DEVICES (").append(ins.length()).append(") ===\n");
                for (int i = 0; i < ins.length(); i++) {
                    JSONObject o = ins.getJSONObject(i);
                    sb.append(String.format("  id=%-3d %-16s \"%s\" rates=%s ch=%s\n",
                        o.optInt("id"), o.optString("type"), o.optString("name"),
                        o.optString("rates"), o.optString("channels")));
                }
                sb.append("\n");
            }
            JSONArray outs = j.optJSONArray("output_devices");
            if (outs != null) {
                sb.append("=== OUTPUT DEVICES (").append(outs.length()).append(") ===\n");
                for (int i = 0; i < outs.length(); i++) {
                    JSONObject o = outs.getJSONObject(i);
                    sb.append(String.format("  id=%-3d %-16s \"%s\" rates=%s ch=%s\n",
                        o.optInt("id"), o.optString("type"), o.optString("name"),
                        o.optString("rates"), o.optString("channels")));
                }
                sb.append("\n");
            }
            JSONObject routing = j.optJSONObject("routing_per_usage");
            if (routing != null) {
                sb.append("=== API 33 ROUTING PER USAGE ===\n").append(routing.toString(2)).append("\n\n");
            }
            sb.append("=== USB AUDIO (DIRECT UAC1/UAC2) ===\n")
              .append(j.optString("usb_audio_summary")).append("\n\n");

            JSONObject dsp = j.optJSONObject("ak7739");
            if (dsp != null) {
                sb.append("=== AK7739 / com.syu.ms ===\n")
                  .append("installed=").append(dsp.optBoolean("syu_ms_installed"))
                  .append(" bound=").append(dsp.optBoolean("bound"))
                  .append(" moduleId=").append(dsp.optInt("module_id"))
                  .append(" micGain(C=93)=").append(dsp.optInt("mic_gain_db")).append("\n")
                  .append(dsp.optString("ta_summary")).append("\n\n");
            }
            JSONObject alsa = j.optJSONObject("alsa");
            if (alsa != null) {
                sb.append("=== ALSA / KERNEL VISIBILITY ===\n")
                  .append(alsa.toString(2)).append("\n\n");
            }
            String sysp = j.optString("sysprops");
            if (sysp != null && !sysp.isEmpty()) {
                sb.append("=== AUDIO / LSEC / AAUDIO SYSPROPS ===\n").append(sysp).append("\n\n");
            }
            sb.append("=== ADB CAR DIAGNOSTIC SCRIPT ===\n").append(ADB_COMMANDS);
        } catch (Throwable t) {
            sb.append("Format error: ").append(t.getMessage());
        }
        return sb.toString();
    }

    private static String readSmallFile(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            StringBuilder sb = new StringBuilder();
            String line;
            int n = 0;
            while ((line = br.readLine()) != null && n++ < 30) {
                sb.append(line).append("\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "denied (" + e.getClass().getSimpleName() + ")";
        }
    }

    private static String collectAudioProps() {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec(new String[] { "getprop" });
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            int count = 0;
            while ((line = br.readLine()) != null && count < 80) {
                String lo = line.toLowerCase();
                if (lo.contains("aaudio") || lo.contains("ro.audio") || lo.contains("vendor.audio")
                    || lo.contains("sys.lsec.dsp") || lo.contains("sys.lsec.tdm")
                    || lo.contains("dspmic") || lo.contains("ro.af.") || lo.contains("persist.audio")) {
                    sb.append(line).append("\n");
                    count++;
                }
            }
            br.close();
        } catch (Exception e) {
            sb.append("(getprop failed: ").append(e.getMessage()).append(")");
        }
        return sb.toString().trim();
    }
}
