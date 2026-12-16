package com.dudu.karaokelab;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ViewFlipper;
import com.dudu.karaokelab.audio.EngineConfig;
import com.dudu.karaokelab.audio.JavaAudioEngine;
import com.dudu.karaokelab.audio.NativeAudioEngine;
import com.dudu.karaokelab.audio.SweepRunner;
import com.dudu.karaokelab.diag.AudioDiagnostics;
import com.dudu.karaokelab.dsp.DspSnapshot;
import com.dudu.karaokelab.dsp.SyuDspClient;
import com.dudu.karaokelab.ui.CorrelogramView;
import com.dudu.karaokelab.ui.DecompositionBarView;
import com.dudu.karaokelab.ui.UiKit;
import com.dudu.karaokelab.ui.VuMeterView;
import com.dudu.karaokelab.usb.UsbAudioHelper;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements SyuDspClient.Listener {
    private static final String TAG = "KaraokeLabUI";
    private static final int REQ_RECORD_AUDIO = 42;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private UsbAudioHelper usbHelper;
    private SyuDspClient dspClient;
    private JavaAudioEngine javaEngine;
    private SweepRunner sweepRunner;

    private final EngineConfig activeConfig = new EngineConfig();
    private boolean engineOpen = false;
    private boolean karaokeOn = false;
    private boolean sweepActive = false;
    private double lastMeasuredRtMs = -1.0;

    // Vocal DSP state
    private boolean bypassVocalDsp = false;
    private float micGainDb = 6f;
    private float masterGainDb = 0f;
    private float reverbWet = 0.18f;
    private float slapbackWet = 0.0f;
    private float hpfHz = 90f;
    private float gateThrDb = -42f;
    private boolean gateEnabled = true;
    private float eqPresDb = 3f;
    private float eqAirDb = 2f;
    private boolean musicFriendly = true;
    private boolean howlGuardOn = true;

    // Tester settings
    private double speakerMicDistM = 1.0;
    private double cabinTempC = 22.0;
    private float testTxGainDb = -14.0f;
    private int testSignalType = 0; // 0=LogSweep, 1=GatedNoise, 2=Click
    private int testChanMask = 3;   // 3=Both, 1=L, 2=R

    // Global Header & Nav
    private ViewFlipper flipper;
    private final Button[] navButtons = new Button[4];
    private int currentTab = 0;
    private TextView headerStatusTv;
    private TextView headerEngineTv;
    private TextView headerLatencyBadge;

    // Tab 1: Live
    private Button bigKaraokeBtn;
    private TextView liveLastTestTv;
    private VuMeterView vuMeterView;
    private TextView liveGateHowlTv;
    private Button musicFriendlyBtn;
    private Button bypassDspBtn;
    private Spinner quickEngineSpinner;
    private final List<EngineConfig> quickConfigs = new ArrayList<>();
    private final List<String> quickLabels = new ArrayList<>();
    private TextView akMicGainLabel;

    // Tab 2: Lab
    private Spinner inDeviceSpinner;
    private Spinner outDeviceSpinner;
    private final List<Integer> inDeviceIds = new ArrayList<>();
    private final List<Integer> outDeviceIds = new ArrayList<>();
    private TextView usbLabStatusTv;
    private TextView telemetryTableTv;
    private Button akBypassBtn;

    // Tab 3: Tester
    private TextView testerProgressTv;
    private TextView distValTv;
    private Button cancelSweepBtn;
    private CorrelogramView correlogramView;
    private DecompositionBarView decompView;
    private LinearLayout resultsTableContainer;
    private final List<SweepRunner.SweepRow> sweepRows = new ArrayList<>();
    private String lastSummaryText = "";
    private String lastExportPath = "";

    // Tab 4: Diagnostics
    private TextView diagChipsTv;
    private TextView diagDspTv;
    private TextView diagBodyTv;
    private JSONObject lastDiagJson;

    // Meters loop
    private final float[] meterBuf = new float[16];
    private long lastMeterFrameNs = 0;
    private boolean metersActive = false;
    private final Choreographer.FrameCallback meterFrameCb = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!metersActive) return;
            if (frameTimeNanos - lastMeterFrameNs >= 33_000_000L) {
                lastMeterFrameNs = frameTimeNanos;
                updateLiveMeters();
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String act = intent.getAction();
            if (UsbAudioHelper.ACTION_USB_PERMISSION.equals(act)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                toast(granted ? "USB Audio permission granted!" : "USB Audio permission denied");
                refreshDevicesAndUsb();
                refreshDiagnostics();
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(act)
                    || UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                mainHandler.postDelayed(() -> {
                    refreshDevicesAndUsb();
                    refreshDiagnostics();
                }, 400);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        usbHelper = new UsbAudioHelper(this);
        dspClient = new SyuDspClient(this, this);
        javaEngine = new JavaAudioEngine(this);
        sweepRunner = new SweepRunner(this, usbHelper, dspClient, javaEngine);

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KaraokeLab::Audio");
        }

        buildUi();
        registerUsbReceiver();
        dspClient.connect();
        ensureRecordPermission();
        pushVocalParams();
        refreshDevicesAndUsb();
        refreshDiagnostics();
    }

    private void registerUsbReceiver() {
        IntentFilter f = new IntentFilter();
        f.addAction(UsbAudioHelper.ACTION_USB_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, f);
        }
    }

    private void ensureRecordPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, REQ_RECORD_AUDIO);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                toast("Microphone permission granted");
                refreshDevicesAndUsb();
            } else {
                toast("RECORD_AUDIO permission is required for mic capture & latency testing");
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        metersActive = true;
        Choreographer.getInstance().postFrameCallback(meterFrameCb);
    }

    @Override
    protected void onPause() {
        super.onPause();
        metersActive = false;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        metersActive = false;
        if (sweepRunner != null) sweepRunner.cancel();
        stopAndCloseAllEngines();
        if (dspClient != null) {
            dspClient.restoreMicPreampGain();
            if (dspClient.isNeutralActive()) dspClient.restoreBackup(null);
            dspClient.disconnect();
        }
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    // ==================== UI CONSTRUCTION ====================

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.BG);

        // 1. Global Header (always visible, includes PANIC MUTE)
        root.addView(buildGlobalHeader());

        // 2. Body: Left Nav Rail (122 dp) + ViewFlipper (4 tabs)
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        body.addView(buildNavRail());

        flipper = new ViewFlipper(this);
        flipper.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        flipper.addView(buildTabLive());
        flipper.addView(buildTabLab());
        flipper.addView(buildTabTester());
        flipper.addView(buildTabDiagnostics());
        body.addView(flipper);

        root.addView(body);
        setContentView(root);
        selectTab(0);
    }

    private View buildGlobalHeader() {
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setBackgroundColor(UiKit.PANEL);
        int p = UiKit.dp(this, 10);
        hdr.setPadding(p, p, p, p);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        headerStatusTv = UiKit.label(this, "KARAOKE LAB  ●  IDLE", 18, UiKit.TEXT, true);
        headerEngineTv = UiKit.mono(this, activeConfig.shortSummary() + "  (Passenger / Parked use)", 13, UiKit.SUBTEXT);
        info.addView(headerStatusTv);
        info.addView(headerEngineTv);
        hdr.addView(info);

        headerLatencyBadge = UiKit.mono(this, "  -- ms  ", 22, UiKit.BG);
        headerLatencyBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        headerLatencyBadge.setBackground(UiKit.roundedBg(this, UiKit.SUBTEXT, 0, 10));
        headerLatencyBadge.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 8), UiKit.dp(this, 14), UiKit.dp(this, 8));
        headerLatencyBadge.setOnClickListener(v -> {
            selectTab(2);
            runSingleTestAsync();
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.rightMargin = UiKit.dp(this, 12);
        headerLatencyBadge.setLayoutParams(blp);
        hdr.addView(headerLatencyBadge);

        Button panicBtn = UiKit.pillButton(this, "PANIC MUTE", UiKit.RED, 0xFFFFFFFF);
        panicBtn.setTextSize(16);
        panicBtn.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(this, 140), UiKit.dp(this, 56)));
        panicBtn.setOnClickListener(v -> triggerPanicMute());
        hdr.addView(panicBtn);
        return hdr;
    }

    private View buildNavRail() {
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setBackgroundColor(0xFF0E141C);
        rail.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10));
        rail.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(this, 118), LinearLayout.LayoutParams.MATCH_PARENT));

        String[] names = { "LIVE\nKaraoke", "LAB\nAPIs", "TESTER\nSweep", "DIAG\nHW/DSP" };
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(names[i]);
            b.setAllCaps(false);
            b.setTextSize(14);
            b.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
            if (i > 0) lp.topMargin = UiKit.dp(this, 8);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> selectTab(idx));
            navButtons[i] = b;
            rail.addView(b);
        }
        return rail;
    }

    private void selectTab(int idx) {
        currentTab = idx;
        flipper.setDisplayedChild(idx);
        for (int i = 0; i < navButtons.length; i++) {
            boolean active = (i == idx);
            navButtons[i].setBackground(UiKit.roundedBg(this, active ? UiKit.CYAN : UiKit.PANEL, active ? UiKit.CYAN : UiKit.BORDER, 10));
            navButtons[i].setTextColor(active ? UiKit.BG : UiKit.TEXT);
            navButtons[i].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        if (idx == 1) refreshTelemetryUi();
        if (idx == 3) refreshDiagnostics();
    }

    // ---------- TAB 1: KARAOKE LIVE ----------

    private View buildTabLive() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int pad = UiKit.dp(this, 12);
        row.setPadding(pad, pad, pad, pad);

        // Col 1: Giant ON/OFF + Last Test + Quick Switcher
        LinearLayout col1 = UiKit.card(this);
        col1.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams c1lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
        c1lp.rightMargin = UiKit.dp(this, 10);
        col1.setLayoutParams(c1lp);

        bigKaraokeBtn = new Button(this);
        bigKaraokeBtn.setText("MIC MONITOR\nOFF");
        bigKaraokeBtn.setAllCaps(false);
        bigKaraokeBtn.setTextSize(22);
        bigKaraokeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        bigKaraokeBtn.setTextColor(UiKit.TEXT);
        bigKaraokeBtn.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.CYAN, 90));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(UiKit.dp(this, 180), UiKit.dp(this, 180));
        btnLp.topMargin = UiKit.dp(this, 10);
        btnLp.bottomMargin = UiKit.dp(this, 12);
        bigKaraokeBtn.setLayoutParams(btnLp);
        bigKaraokeBtn.setOnClickListener(v -> toggleKaraokeMonitor());
        col1.addView(bigKaraokeBtn);

        liveLastTestTv = UiKit.mono(this, "Not tested yet — tap Re-Test", 13, UiKit.SUBTEXT);
        liveLastTestTv.setGravity(Gravity.CENTER);
        col1.addView(liveLastTestTv);

        Button quickRetestBtn = UiKit.pillButton(this, "Quick Latency Test (2s)", UiKit.PANEL_ALT, UiKit.CYAN);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 48));
        qlp.topMargin = UiKit.dp(this, 10);
        quickRetestBtn.setLayoutParams(qlp);
        quickRetestBtn.setOnClickListener(v -> {
            selectTab(2);
            runSingleTestAsync();
        });
        col1.addView(quickRetestBtn);

        col1.addView(UiKit.label(this, "\nQuick Engine Preset:", 13, UiKit.SUBTEXT, true));
        quickEngineSpinner = new Spinner(this);
        quickEngineSpinner.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 8));
        rebuildQuickPresets();
        quickEngineSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private boolean first = true;
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (first) { first = false; return; }
                if (pos >= 0 && pos < quickConfigs.size()) {
                    EngineConfig picked = quickConfigs.get(pos).copy();
                    copyIntoActive(picked);
                    applyActiveEngineAsync(karaokeOn);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        col1.addView(quickEngineSpinner);
        row.addView(col1);

        // Col 2: Meters, Gate/Howl, Mode Toggles
        LinearLayout col2 = UiKit.card(this);
        LinearLayout.LayoutParams c2lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.05f);
        c2lp.rightMargin = UiKit.dp(this, 10);
        col2.setLayoutParams(c2lp);

        col2.addView(UiKit.label(this, "LIVE METERS & SAFETY", 14, UiKit.SUBTEXT, true));
        vuMeterView = new VuMeterView(this);
        vuMeterView.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 78)));
        col2.addView(vuMeterView);

        liveGateHowlTv = UiKit.mono(this, "GATE: --   HOWL: OK   XRUN: 0/0", 13, UiKit.TEXT);
        liveGateHowlTv.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 10));
        col2.addView(liveGateHowlTv);

        musicFriendlyBtn = UiKit.pillButton(this, "Music-Friendly (Spotify Mix): ON", UiKit.GREEN, UiKit.BG);
        musicFriendlyBtn.setOnClickListener(v -> {
            musicFriendly = !musicFriendly;
            musicFriendlyBtn.setText("Music-Friendly (Spotify Mix): " + (musicFriendly ? "ON" : "OFF"));
            musicFriendlyBtn.setBackground(UiKit.roundedBg(this, musicFriendly ? UiKit.GREEN : UiKit.PANEL_ALT, 0, 10));
            musicFriendlyBtn.setTextColor(musicFriendly ? UiKit.BG : UiKit.TEXT);
            pushVocalParams();
        });
        col2.addView(musicFriendlyBtn);

        bypassDspBtn = UiKit.pillButton(this, "Vocal DSP: ACTIVE (0-sample dry)", UiKit.PANEL_ALT, UiKit.CYAN);
        LinearLayout.LayoutParams bdlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 48));
        bdlp.topMargin = UiKit.dp(this, 8);
        bypassDspBtn.setLayoutParams(bdlp);
        bypassDspBtn.setOnClickListener(v -> {
            bypassVocalDsp = !bypassVocalDsp;
            bypassDspBtn.setText(bypassVocalDsp ? "Vocal DSP: RAW BYPASS (wire)" : "Vocal DSP: ACTIVE (0-sample dry)");
            bypassDspBtn.setBackground(UiKit.roundedBg(this, bypassVocalDsp ? UiKit.AMBER : UiKit.PANEL_ALT, 0, 10));
            bypassDspBtn.setTextColor(bypassVocalDsp ? UiKit.BG : UiKit.CYAN);
            pushVocalParams();
        });
        col2.addView(bypassDspBtn);

        Button resetHowlBtn = UiKit.pillButton(this, "Reset Howl Guard / Unmute", UiKit.PANEL_ALT, UiKit.AMBER);
        LinearLayout.LayoutParams rhlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 48));
        rhlp.topMargin = UiKit.dp(this, 8);
        resetHowlBtn.setLayoutParams(rhlp);
        resetHowlBtn.setOnClickListener(v -> {
            NativeAudioEngine.nativeResetHowl();
            toast("Howl guard reset");
        });
        col2.addView(resetHowlBtn);

        // AK7739 Hardware Mic Preamp Gain (C=93) directly accessible!
        akMicGainLabel = UiKit.label(this, "\nAK7739 HW Mic Preamp (C=93): --", 13, UiKit.SUBTEXT, true);
        col2.addView(akMicGainLabel);
        col2.addView(UiKit.sliderRow(this, "AK7739 Mic Gain", -10f, 30f, 3f, 6f, "dB", val -> {
            if (dspClient != null && dspClient.isConnected()) {
                dspClient.setMicPreampGain(Math.round(val));
            }
        }));
        row.addView(col2);

        // Col 3: Scrollable Zero-Latency Vocal DSP Sliders
        ScrollView sv = new ScrollView(this);
        sv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.1f));
        LinearLayout col3 = UiKit.card(this);
        col3.addView(UiKit.label(this, "ZERO-LATENCY VOCAL DSP", 14, UiKit.SUBTEXT, true));
        col3.addView(UiKit.sliderRow(this, "Mic Input Gain", -12f, 30f, 1f, micGainDb, "dB", v -> { micGainDb = v; pushVocalParams(); }));
        col3.addView(UiKit.sliderRow(this, "Monitor Level", -30f, 6f, 1f, masterGainDb, "dB", v -> { masterGainDb = v; pushVocalParams(); }));
        col3.addView(UiKit.sliderRow(this, "Reverb (Parallel Wet)", 0f, 1f, 0.05f, reverbWet, "", v -> { reverbWet = v; pushVocalParams(); }));
        col3.addView(UiKit.sliderRow(this, "Slapback Echo (Mask)", 0f, 0.6f, 0.05f, slapbackWet, "", v -> { slapbackWet = v; pushVocalParams(); }));
        col3.addView(UiKit.sliderRow(this, "High-Pass Filter", 60f, 180f, 10f, hpfHz, "Hz", v -> { hpfHz = v; pushVocalParams(); }));
        col3.addView(UiKit.sliderRow(this, "Noise Gate Threshold", -66f, -18f, 3f, gateThrDb, "dB", v -> { gateThrDb = v; pushVocalParams(); }));
        col3.addView(UiKit.sliderRow(this, "EQ Presence (3.2kHz)", -6f, 9f, 1f, eqPresDb, "dB", v -> { eqPresDb = v; pushVocalParams(); }));
        col3.addView(UiKit.sliderRow(this, "EQ Air (10kHz)", -6f, 9f, 1f, eqAirDb, "dB", v -> { eqAirDb = v; pushVocalParams(); }));
        sv.addView(col3);
        row.addView(sv);

        return row;
    }

    // ---------- TAB 2: ENGINE LAB ----------

    private View buildTabLab() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int pad = UiKit.dp(this, 10);
        row.setPadding(pad, pad, pad, pad);

        // Left: Scrollable Knobs
        ScrollView sv = new ScrollView(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.25f);
        slp.rightMargin = UiKit.dp(this, 10);
        sv.setLayoutParams(slp);

        LinearLayout left = UiKit.card(this);
        left.addView(UiKit.segmentedRow(this, "AUDIO BACKEND",
            new String[] { "AAudio", "OpenSL", "USB→AA", "USB Dup", "Java" },
            new int[] { EngineConfig.BACKEND_AAUDIO, EngineConfig.BACKEND_OPENSL,
                        EngineConfig.BACKEND_USB_UAC_TO_AAUDIO, EngineConfig.BACKEND_USB_UAC_DUPLEX,
                        EngineConfig.BACKEND_JAVA_FAST },
            activeConfig.backend, v -> activeConfig.backend = v));

        left.addView(UiKit.segmentedRow(this, "INPUT PRESET (bypasses HAL AEC/NS/AGC)",
            new String[] { "V_PERF", "UNPROC", "V_REC", "MIC", "CAM", "V_COMM" },
            new int[] { EngineConfig.PRESET_VOICE_PERFORMANCE, EngineConfig.PRESET_UNPROCESSED,
                        EngineConfig.PRESET_VOICE_RECOGNITION, EngineConfig.PRESET_GENERIC,
                        EngineConfig.PRESET_CAMCORDER, EngineConfig.PRESET_VOICE_COMMUNICATION },
            activeConfig.inputPreset, v -> activeConfig.inputPreset = v));

        left.addView(UiKit.segmentedRow(this, "OUTPUT USAGE (Spotify mix & bus routing)",
            new String[] { "GAME", "MEDIA", "NAV", "SONIF" },
            new int[] { EngineConfig.USAGE_GAME, EngineConfig.USAGE_MEDIA,
                        EngineConfig.USAGE_NAV_GUIDANCE, EngineConfig.USAGE_SONIFICATION },
            activeConfig.outputUsage, v -> activeConfig.outputUsage = v));

        left.addView(UiKit.segmentedRow(this, "SAMPLE RATE",
            new String[] { "Native", "48 kHz", "44.1 kHz" },
            new int[] { 0, 48000, 44100 },
            activeConfig.sampleRate, v -> activeConfig.sampleRate = v));

        left.addView(UiKit.segmentedRow(this, "BUFFER MULTIPLIER & FORMAT",
            new String[] { "1× Burst", "2× Burst", "4× Burst" },
            new int[] { 1, 2, 4 },
            activeConfig.bufferBursts, v -> activeConfig.bufferBursts = v));

        left.addView(UiKit.segmentedRow(this, "PCM FORMAT / INPUT CHANNELS",
            new String[] { "FLOAT Mono", "I16 Mono", "FLOAT Stereo", "I16 Stereo" },
            new int[] { 21, 11, 22, 12 },
            21, v -> {
                activeConfig.format = (v / 10 == 1) ? EngineConfig.FORMAT_I16 : EngineConfig.FORMAT_FLOAT;
                activeConfig.inChannels = (v % 10 == 2) ? 2 : 1;
            }));

        left.addView(UiKit.segmentedRow(this, "AAUDIO SHARING / PERF / TOPOLOGY",
            new String[] { "Excl Dual", "Shrd Dual", "Excl FullDup", "Perf NONE" },
            new int[] { 1, 2, 3, 4 },
            1, v -> {
                activeConfig.perfMode = (v == 4) ? EngineConfig.PERF_NONE : EngineConfig.PERF_LOW_LATENCY;
                activeConfig.sharingMode = (v == 1 || v == 3) ? EngineConfig.SHARING_EXCLUSIVE : EngineConfig.SHARING_SHARED;
                activeConfig.topology = (v == 3) ? EngineConfig.TOPO_FULL_DUPLEX : EngineConfig.TOPO_DUAL_CALLBACK;
            }));

        left.addView(UiKit.segmentedRow(this, "AAUDIO MMAP POLICY (dlsym A/B)",
            new String[] { "AUTO", "NEVER (Legacy)", "ALWAYS" },
            new int[] { EngineConfig.MMAP_AUTO, EngineConfig.MMAP_NEVER, EngineConfig.MMAP_ALWAYS },
            activeConfig.mmapPolicy, v -> activeConfig.mmapPolicy = v));

        left.addView(UiKit.segmentedRow(this, "DIRECT USB UAC REAPING MODE",
            new String[] { "In AAudio RT Callback", "Dedicated Urgent Thread" },
            new int[] { 1, 0 },
            1, v -> activeConfig.usbReapInCallback = (v == 1)));

        // Device pickers
        left.addView(UiKit.label(this, "INPUT DEVICE (Built-in vs USB Mic):", 13, UiKit.SUBTEXT, true));
        inDeviceSpinner = new Spinner(this);
        inDeviceSpinner.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 8));
        inDeviceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos >= 0 && pos < inDeviceIds.size()) activeConfig.inDeviceId = inDeviceIds.get(pos);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        left.addView(inDeviceSpinner);

        left.addView(UiKit.label(this, "OUTPUT DEVICE (Car Speakers vs USB DAC):", 13, UiKit.SUBTEXT, true));
        outDeviceSpinner = new Spinner(this);
        outDeviceSpinner.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 8));
        outDeviceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos >= 0 && pos < outDeviceIds.size()) activeConfig.outDeviceId = outDeviceIds.get(pos);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        left.addView(outDeviceSpinner);

        usbLabStatusTv = UiKit.mono(this, "USB Audio: scanning...", 12, UiKit.SUBTEXT);
        usbLabStatusTv.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 6));
        left.addView(usbLabStatusTv);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        Button applyBtn = UiKit.pillButton(this, "APPLY & START ENGINE", UiKit.CYAN, UiKit.BG);
        applyBtn.setLayoutParams(new LinearLayout.LayoutParams(0, UiKit.dp(this, 52), 1.2f));
        applyBtn.setOnClickListener(v -> applyActiveEngineAsync(karaokeOn));

        Button usbPermBtn = UiKit.pillButton(this, "Grant USB Perm", UiKit.PANEL_ALT, UiKit.AMBER);
        LinearLayout.LayoutParams uplp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 52), 0.9f);
        uplp.leftMargin = UiKit.dp(this, 8);
        usbPermBtn.setLayoutParams(uplp);
        usbPermBtn.setOnClickListener(v -> requestFirstUsbPermission());

        akBypassBtn = UiKit.pillButton(this, "AK7739 DSP: Normal", UiKit.PANEL_ALT, UiKit.TEXT);
        LinearLayout.LayoutParams aklp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 52), 1.0f);
        aklp.leftMargin = UiKit.dp(this, 8);
        akBypassBtn.setLayoutParams(aklp);
        akBypassBtn.setOnClickListener(v -> toggleAk7739Bypass());

        actionRow.addView(applyBtn);
        actionRow.addView(usbPermBtn);
        actionRow.addView(akBypassBtn);
        left.addView(actionRow);

        sv.addView(left);
        row.addView(sv);

        // Right: Requested vs Actual Live Telemetry
        ScrollView rsv = new ScrollView(this);
        rsv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.95f));
        LinearLayout right = UiKit.card(this);
        right.addView(UiKit.label(this, "REQUESTED vs ACTUAL TELEMETRY", 14, UiKit.CYAN, true));
        telemetryTableTv = UiKit.mono(this, "Tap APPLY & START ENGINE to inspect granted HAL parameters.", 13, UiKit.TEXT);
        telemetryTableTv.setPadding(0, UiKit.dp(this, 8), 0, 0);
        right.addView(telemetryTableTv);

        Button refreshTelBtn = UiKit.pillButton(this, "Refresh Telemetry", UiKit.PANEL_ALT, UiKit.TEXT);
        LinearLayout.LayoutParams rtlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 44));
        rtlp.topMargin = UiKit.dp(this, 10);
        refreshTelBtn.setLayoutParams(rtlp);
        refreshTelBtn.setOnClickListener(v -> refreshTelemetryUi());
        right.addView(refreshTelBtn);

        rsv.addView(right);
        row.addView(rsv);
        return row;
    }

    // ---------- TAB 3: LATENCY TESTER & MATRIX SWEEP ----------

    private View buildTabTester() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 10);
        root.setPadding(pad, pad, pad, pad);

        // Top Control Bar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        Button singleBtn = UiKit.pillButton(this, "▶ Single Test", UiKit.CYAN, UiKit.BG);
        singleBtn.setOnClickListener(v -> runSingleTestAsync());

        Button quickBtn = UiKit.pillButton(this, "▶▶ Quick Sweep (~30s)", UiKit.GREEN, UiKit.BG);
        quickBtn.setOnClickListener(v -> startSweep(false));

        Button fullBtn = UiKit.pillButton(this, "▶▶▶ Full Sweep (~80s)", UiKit.AMBER, UiKit.BG);
        fullBtn.setOnClickListener(v -> startSweep(true));

        cancelSweepBtn = UiKit.pillButton(this, "Stop", UiKit.RED, 0xFFFFFFFF);
        cancelSweepBtn.setVisibility(View.GONE);
        cancelSweepBtn.setOnClickListener(v -> {
            sweepRunner.cancel();
            toast("Cancelling sweep...");
        });

        Button selfTestBtn = UiKit.pillButton(this, "Self-Test", UiKit.PANEL_ALT, UiKit.TEXT);
        selfTestBtn.setOnClickListener(v -> runSelfTestAsync());

        Button exportBtn = UiKit.pillButton(this, "Copy Summary", UiKit.PANEL_ALT, UiKit.CYAN);
        exportBtn.setOnClickListener(v -> {
            if (!lastSummaryText.isEmpty()) copyToClipboard("DUDU7 Sweep", lastSummaryText);
            else toast("Run a sweep first");
        });

        // Distance stepper
        Button dMinus = UiKit.pillButton(this, "−", UiKit.PANEL_ALT, UiKit.TEXT);
        distValTv = UiKit.mono(this, "1.0m", 14, UiKit.TEXT);
        distValTv.setPadding(UiKit.dp(this, 6), 0, UiKit.dp(this, 6), 0);
        Button dPlus = UiKit.pillButton(this, "+", UiKit.PANEL_ALT, UiKit.TEXT);
        dMinus.setOnClickListener(v -> {
            speakerMicDistM = Math.max(0.2, Math.round((speakerMicDistM - 0.2) * 10.0) / 10.0);
            distValTv.setText(String.format(Locale.US, "%.1fm", speakerMicDistM));
        });
        dPlus.setOnClickListener(v -> {
            speakerMicDistM = Math.min(3.0, Math.round((speakerMicDistM + 0.2) * 10.0) / 10.0);
            distValTv.setText(String.format(Locale.US, "%.1fm", speakerMicDistM));
        });

        addWithGap(bar, singleBtn, 0);
        addWithGap(bar, quickBtn, 6);
        addWithGap(bar, fullBtn, 6);
        addWithGap(bar, cancelSweepBtn, 6);
        addWithGap(bar, selfTestBtn, 6);
        addWithGap(bar, exportBtn, 6);
        addWithGap(bar, dMinus, 10);
        bar.addView(distValTv);
        bar.addView(dPlus);
        root.addView(bar);

        // Progress + Signal/Channel options bar
        LinearLayout subBar = new LinearLayout(this);
        subBar.setOrientation(LinearLayout.HORIZONTAL);
        subBar.setGravity(Gravity.CENTER_VERTICAL);
        subBar.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 6));

        testerProgressTv = UiKit.mono(this, "Ready. Set car volume ~45-55%, pause music during sweep.", 13, UiKit.SUBTEXT);
        testerProgressTv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        subBar.addView(testerProgressTv);

        Button sigToggle = UiKit.pillButton(this, "Sig: LogSweep", UiKit.PANEL_ALT, UiKit.TEXT);
        sigToggle.setMinHeight(UiKit.dp(this, 36));
        sigToggle.setMinimumHeight(UiKit.dp(this, 36));
        sigToggle.setOnClickListener(v -> {
            testSignalType = (testSignalType + 1) % 3;
            String[] names = { "LogSweep", "GatedNoise", "Click" };
            sigToggle.setText("Sig: " + names[testSignalType]);
        });
        Button chToggle = UiKit.pillButton(this, "Ch: L+R", UiKit.PANEL_ALT, UiKit.TEXT);
        chToggle.setMinHeight(UiKit.dp(this, 36));
        chToggle.setMinimumHeight(UiKit.dp(this, 36));
        chToggle.setOnClickListener(v -> {
            testChanMask = (testChanMask == 3) ? 1 : (testChanMask == 1 ? 2 : 3);
            chToggle.setText(testChanMask == 3 ? "Ch: L+R" : (testChanMask == 1 ? "Ch: Left" : "Ch: Right"));
        });
        addWithGap(subBar, sigToggle, 6);
        addWithGap(subBar, chToggle, 6);
        root.addView(subBar);

        // Middle Row: Correlogram (left) + Decomposition (right)
        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.HORIZONTAL);
        mid.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.05f));

        correlogramView = new CorrelogramView(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.35f);
        clp.rightMargin = UiKit.dp(this, 8);
        correlogramView.setLayoutParams(clp);
        mid.addView(correlogramView);

        decompView = new DecompositionBarView(this);
        decompView.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f));
        mid.addView(decompView);
        root.addView(mid);

        // Bottom: Scrollable Sweep Results Table
        ScrollView tableSv = new ScrollView(this);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.95f);
        tlp.topMargin = UiKit.dp(this, 8);
        tableSv.setLayoutParams(tlp);
        tableSv.setBackground(UiKit.roundedBg(this, UiKit.PANEL, UiKit.BORDER, 8));

        resultsTableContainer = new LinearLayout(this);
        resultsTableContainer.setOrientation(LinearLayout.VERTICAL);
        resultsTableContainer.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 8), UiKit.dp(this, 6));
        resultsTableContainer.addView(UiKit.mono(this,
            "ID   CONFIG                         RT_ms  conf  Lout   Lin   U_ms  MMAP  VERDICT", 12, UiKit.SUBTEXT));
        tableSv.addView(resultsTableContainer);
        root.addView(tableSv);

        return root;
    }

    // ---------- TAB 4: DIAGNOSTICS ----------

    private View buildTabDiagnostics() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 10);
        root.setPadding(pad, pad, pad, pad);

        diagChipsTv = UiKit.mono(this, "Scanning device audio features...", 13, UiKit.CYAN);
        diagChipsTv.setBackground(UiKit.roundedBg(this, UiKit.PANEL, UiKit.BORDER, 8));
        diagChipsTv.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8));
        root.addView(diagChipsTv);

        diagDspTv = UiKit.mono(this, "AK7739 / com.syu.ms: connecting...", 13, UiKit.TEXT);
        diagDspTv.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 6));
        root.addView(diagDspTv);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        Button refBtn = UiKit.pillButton(this, "Refresh", UiKit.PANEL_ALT, UiKit.TEXT);
        refBtn.setOnClickListener(v -> refreshDiagnostics());

        Button usbBtn = UiKit.pillButton(this, "Grant USB Perm", UiKit.PANEL_ALT, UiKit.AMBER);
        usbBtn.setOnClickListener(v -> requestFirstUsbPermission());

        Button neutBtn = UiKit.pillButton(this, "AK7739 Neutral", UiKit.PANEL_ALT, UiKit.CYAN);
        neutBtn.setOnClickListener(v -> {
            if (dspClient.isConnected()) dspClient.applyNeutralMinLatency(() -> { toast("AK7739 TA=0 Neutral applied"); refreshDiagnostics(); });
            else toast("com.syu.ms not connected");
        });

        Button restBtn = UiKit.pillButton(this, "AK7739 Restore", UiKit.PANEL_ALT, UiKit.GREEN);
        restBtn.setOnClickListener(v -> {
            if (dspClient.isConnected()) dspClient.restoreBackup(() -> { toast("AK7739 DSP restored"); refreshDiagnostics(); });
            else toast("com.syu.ms not connected");
        });

        Button copyBtn = UiKit.pillButton(this, "Copy Report", UiKit.PANEL_ALT, UiKit.TEXT);
        copyBtn.setOnClickListener(v -> copyToClipboard("DUDU7 Diagnostics", diagBodyTv.getText().toString()));

        Button adbBtn = UiKit.pillButton(this, "Copy ADB Script", UiKit.PANEL_ALT, UiKit.TEXT);
        adbBtn.setOnClickListener(v -> copyToClipboard("DUDU7 ADB Commands", AudioDiagnostics.ADB_COMMANDS));

        Button expDiagBtn = UiKit.pillButton(this, "Export JSON", UiKit.CYAN, UiKit.BG);
        expDiagBtn.setOnClickListener(v -> exportDiagnosticsJson());

        addWithGap(btns, refBtn, 0);
        addWithGap(btns, usbBtn, 6);
        addWithGap(btns, neutBtn, 6);
        addWithGap(btns, restBtn, 6);
        addWithGap(btns, copyBtn, 6);
        addWithGap(btns, adbBtn, 6);
        addWithGap(btns, expDiagBtn, 6);
        root.addView(btns);

        ScrollView sv = new ScrollView(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        slp.topMargin = UiKit.dp(this, 8);
        sv.setLayoutParams(slp);
        sv.setBackground(UiKit.roundedBg(this, UiKit.PANEL, UiKit.BORDER, 8));

        diagBodyTv = UiKit.mono(this, "", 12, UiKit.TEXT);
        diagBodyTv.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 10), UiKit.dp(this, 10), UiKit.dp(this, 10));
        diagBodyTv.setTextIsSelectable(true);
        sv.addView(diagBodyTv);
        root.addView(sv);

        return root;
    }

    private void addWithGap(LinearLayout parent, View child, int leftGapDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = UiKit.dp(this, leftGapDp);
        child.setLayoutParams(lp);
        parent.addView(child);
    }

    // ==================== ENGINE CONTROL & KARAOKE ====================

    private void toggleKaraokeMonitor() {
        if (sweepActive) {
            toast("Wait for latency sweep to finish");
            return;
        }
        if (karaokeOn) {
            setKaraokeActive(false);
            return;
        }
        // Latency gate warning if >80ms (DAF speech-jammer zone)
        if (lastMeasuredRtMs > 80.0) {
            new AlertDialog.Builder(this)
                .setTitle("High Latency Warning")
                .setMessage(String.format(Locale.US,
                    "Measured latency is %.0f ms (delayed-auditory-feedback zone — singing will echo badly).\n\nEnable live monitoring anyway?",
                    lastMeasuredRtMs))
                .setPositiveButton("Enable Anyway", (d, w) -> setKaraokeActive(true))
                .setNegativeButton("Cancel", null)
                .show();
        } else {
            setKaraokeActive(true);
        }
    }

    private void setKaraokeActive(boolean on) {
        karaokeOn = on;
        if (on) {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(60 * 60 * 1000L);
            if (!engineOpen) {
                applyActiveEngineAsync(true);
                return;
            }
            NativeAudioEngine.nativeResetHowl();
            if (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST) javaEngine.setKaraokeEnabled(true);
            else NativeAudioEngine.nativeSetKaraokeEnabled(true);
        } else {
            if (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST) javaEngine.setKaraokeEnabled(false);
            else NativeAudioEngine.nativeSetKaraokeEnabled(false);
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        }
        updateKaraokeUi();
    }

    private void triggerPanicMute() {
        karaokeOn = false;
        NativeAudioEngine.nativePanicMute();
        javaEngine.setKaraokeEnabled(false);
        updateKaraokeUi();
        toast("PANIC MUTE ENGAGED");
    }

    private void updateKaraokeUi() {
        bigKaraokeBtn.setText(karaokeOn ? "MIC MONITOR\n● ON" : "MIC MONITOR\nOFF");
        bigKaraokeBtn.setBackground(UiKit.roundedBg(this, karaokeOn ? UiKit.GREEN : UiKit.PANEL_ALT,
            karaokeOn ? UiKit.GREEN : UiKit.CYAN, 90));
        bigKaraokeBtn.setTextColor(karaokeOn ? UiKit.BG : UiKit.TEXT);
        headerStatusTv.setText(karaokeOn ? "KARAOKE LAB  ●  LIVE MONITORING" : (engineOpen ? "KARAOKE LAB  ●  ENGINE READY" : "KARAOKE LAB  ●  IDLE"));
        headerEngineTv.setText(activeConfig.shortSummary());
    }

    private void pushVocalParams() {
        NativeAudioEngine.nativeSetVocalParams(
            bypassVocalDsp, micGainDb, masterGainDb,
            reverbWet, slapbackWet, hpfHz,
            gateThrDb, gateEnabled,
            eqPresDb, eqAirDb,
            musicFriendly, howlGuardOn
        );
    }

    private void applyActiveEngineAsync(boolean enableKaraokeAfter) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ensureRecordPermission();
            return;
        }
        headerStatusTv.setText("KARAOKE LAB  ●  OPENING ENGINE...");
        new Thread(() -> {
            stopAndCloseAllEngines();
            EngineConfig c = activeConfig.copy();
            boolean ok = false;
            String err = "";

            if (c.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO || c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX) {
                List<UsbDevice> devs = usbHelper.listAudioDevices();
                if (devs.isEmpty()) {
                    err = "No USB Audio device attached";
                } else {
                    UsbDevice dev = devs.get(0);
                    if (!usbHelper.hasPermission(dev)) {
                        mainHandler.post(() -> usbHelper.requestPermission(dev));
                        err = "Requesting USB permission — tap Apply again after approving";
                    } else {
                        String claimErr = usbHelper.claimAndConfigure(dev, c, c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX);
                        if (claimErr != null) {
                            err = claimErr;
                        } else {
                            ok = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                            if (!ok) usbHelper.releaseClaimed(true);
                        }
                    }
                }
            } else if (c.backend == EngineConfig.BACKEND_JAVA_FAST) {
                ok = javaEngine.open(c) && javaEngine.start();
            } else {
                ok = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
            }

            final boolean finalOk = ok;
            final String finalErr = err;
            mainHandler.post(() -> {
                engineOpen = finalOk;
                if (finalOk) {
                    pushVocalParams();
                    karaokeOn = enableKaraokeAfter;
                    if (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST) javaEngine.setKaraokeEnabled(enableKaraokeAfter);
                    else NativeAudioEngine.nativeSetKaraokeEnabled(enableKaraokeAfter);
                    toast("Engine active: " + activeConfig.shortSummary());
                } else {
                    karaokeOn = false;
                    toast("Engine open failed" + (finalErr.isEmpty() ? "" : ": " + finalErr));
                }
                updateKaraokeUi();
                refreshTelemetryUi();
            });
        }, "EngineOpener").start();
    }

    private void stopAndCloseAllEngines() {
        NativeAudioEngine.nativeClose();
        javaEngine.close();
        usbHelper.releaseClaimed(true);
        engineOpen = false;
    }

    // ==================== SINGLE TEST & MATRIX SWEEP ====================

    private void runSingleTestAsync() {
        if (sweepActive) { toast("Sweep already running"); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ensureRecordPermission();
            return;
        }
        testerProgressTv.setText("Running acoustic chirp test on " + activeConfig.shortSummary() + " ...");
        new Thread(() -> {
            if (!engineOpen) {
                EngineConfig c = activeConfig.copy();
                boolean ok;
                if (c.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO || c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX) {
                    List<UsbDevice> devs = usbHelper.listAudioDevices();
                    String claimErr = devs.isEmpty() ? "No USB device" : usbHelper.claimAndConfigure(devs.get(0), c, c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX);
                    ok = (claimErr == null) && NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                } else if (c.backend == EngineConfig.BACKEND_JAVA_FAST) {
                    ok = javaEngine.open(c) && javaEngine.start();
                } else {
                    ok = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                }
                engineOpen = ok;
                if (!ok) {
                    mainHandler.post(() -> testerProgressTv.setText("Failed to open engine for test."));
                    return;
                }
                try { Thread.sleep(250); } catch (InterruptedException ignored) {}
            }

            String js = (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST)
                ? javaEngine.runSingleLatencyTest(testSignalType, speakerMicDistM, cabinTempC, testChanMask, testTxGainDb, 1000.0)
                : NativeAudioEngine.nativeRunSingleLatencyTest(testSignalType, speakerMicDistM, cabinTempC, testChanMask, testTxGainDb, 1000.0);

            mainHandler.post(() -> displaySingleTrialJson(js));
        }, "SingleLatencyTest").start();
    }

    private void displaySingleTrialJson(String js) {
        try {
            JSONObject j = new JSONObject(js);
            correlogramView.setTrialJson(j);
            boolean ok = j.optBoolean("ok", false);
            double rt = j.optDouble("rt_app_ms", -1);
            double lOut = j.optDouble("l_out_rep_ms", 0);
            double lIn = j.optDouble("l_in_rep_ms", 0);
            double air = j.optDouble("air_ms", 2.9);
            double u = j.optDouble("u_ms", 0);
            boolean tsValid = j.optBoolean("ts_valid", false);
            String verdict = j.optString("verdict", "");
            String reason = j.optString("reason", "");

            decompView.setDecomposition(ok ? rt : 0, lOut, lIn, air, u, tsValid,
                ok ? verdict : ("FAILED: " + reason + " (rxPeak=" + String.format(Locale.US, "%.1fdBFS", j.optDouble("rx_peak_dbfs", -99)) + ")"));

            if (ok) {
                lastMeasuredRtMs = rt;
                updateLatencyBadge(rt);
                liveLastTestTv.setText(String.format(Locale.US, "Last: %.1f ms (conf %.2f, U=%.1f ms)", rt, j.optDouble("conf"), u));
                testerProgressTv.setText(String.format(Locale.US,
                    "DONE: RT=%.2f ms (FA=%.2f, MAX=%.2f)  conf=%.2f  PNR=%.1f dB  U=%.1f ms  [%s]",
                    rt, j.optDouble("first_arrival_ms"), j.optDouble("max_peak_ms"),
                    j.optDouble("conf"), j.optDouble("pnr_db"), u, verdict));
            } else {
                testerProgressTv.setText("Test failed: " + reason + " — increase car speaker volume & ensure quiet cabin.");
            }
            refreshTelemetryUi();
        } catch (Exception e) {
            testerProgressTv.setText("Parse error: " + e.getMessage());
        }
    }

    private void startSweep(boolean full) {
        if (sweepActive) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ensureRecordPermission();
            return;
        }
        sweepActive = true;
        karaokeOn = false;
        stopAndCloseAllEngines();
        updateKaraokeUi();
        sweepRows.clear();
        rebuildResultsTable();
        cancelSweepBtn.setVisibility(View.VISIBLE);

        sweepRunner.runSweep(full, speakerMicDistM, cabinTempC, testTxGainDb, testSignalType, new SweepRunner.Callback() {
            @Override public void onProgress(int idx, int total, String message) {
                mainHandler.post(() -> testerProgressTv.setText(String.format(Locale.US, "[%d/%d] %s", idx, total, message)));
            }

            @Override public void onRowFinished(SweepRunner.SweepRow row) {
                mainHandler.post(() -> {
                    sweepRows.add(row);
                    rebuildResultsTable();
                    if (row.lastTrialJson != null) {
                        correlogramView.setTrialJson(row.lastTrialJson);
                        decompView.setDecomposition(row.ok ? row.medianRtMs : 0, row.lOutMs, row.lInMs,
                            row.airMs, row.uMs, row.lastTrialJson.optBoolean("ts_valid", false),
                            row.ok ? row.verdict : ("FAIL: " + row.error));
                    }
                });
            }

            @Override public void onSweepComplete(List<SweepRunner.SweepRow> rows, String summaryText, String exportPath) {
                mainHandler.post(() -> {
                    sweepActive = false;
                    cancelSweepBtn.setVisibility(View.GONE);
                    lastSummaryText = summaryText;
                    lastExportPath = exportPath;

                    // Pick winner and update badge + quick presets!
                    SweepRunner.SweepRow best = null;
                    for (SweepRunner.SweepRow r : rows) {
                        if (r.ok && (best == null || r.medianRtMs < best.medianRtMs)) best = r;
                    }
                    if (best != null) {
                        lastMeasuredRtMs = best.medianRtMs;
                        updateLatencyBadge(best.medianRtMs);
                        liveLastTestTv.setText(String.format(Locale.US, "Sweep BEST: %s -> %.1f ms", best.id, best.medianRtMs));
                    }
                    rebuildQuickPresets();
                    testerProgressTv.setText("SWEEP COMPLETE! Saved: " + exportPath + " (tap any row to inspect or Load)");
                    toast("Saved results to " + exportPath);
                });
            }
        });
    }

    private void rebuildResultsTable() {
        resultsTableContainer.removeAllViews();
        resultsTableContainer.addView(UiKit.mono(this,
            "ID   CONFIG                         RT_ms  conf  Lout   Lin   U_ms  MMAP  VERDICT", 12, UiKit.SUBTEXT));

        SweepRunner.SweepRow best = null;
        for (SweepRunner.SweepRow r : sweepRows) {
            if (r.ok && (best == null || r.medianRtMs < best.medianRtMs)) best = r;
        }
        for (SweepRunner.SweepRow r : sweepRows) {
            boolean isBest = (r == best);
            LinearLayout rowView = new LinearLayout(this);
            rowView.setOrientation(LinearLayout.HORIZONTAL);
            rowView.setGravity(Gravity.CENTER_VERTICAL);
            rowView.setPadding(UiKit.dp(this, 6), UiKit.dp(this, 6), UiKit.dp(this, 6), UiKit.dp(this, 6));
            rowView.setBackground(UiKit.roundedBg(this, isBest ? 0xFF173326 : UiKit.PANEL_ALT, isBest ? UiKit.GREEN : 0, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = UiKit.dp(this, 4);
            rowView.setLayoutParams(lp);

            String line;
            if (r.ok) {
                line = String.format(Locale.US, "%-4s %-30s %6.1f %5.2f %5.1f %5.1f %6.1f %s/%-2s %s",
                    r.id, r.label.length() > 30 ? r.label.substring(0, 29) + "…" : r.label,
                    r.medianRtMs, r.confMedian, r.lOutMs, r.lInMs, r.uMs,
                    r.mmapIn ? "Y" : "-", r.mmapOut ? "Y" : "-", r.verdict);
            } else {
                line = String.format(Locale.US, "%-4s %-30s  FAIL (%s)", r.id, r.label, r.error);
            }
            TextView tv = UiKit.mono(this, line, 12, isBest ? UiKit.GREEN : (r.ok ? UiKit.TEXT : UiKit.RED));
            tv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            rowView.addView(tv);

            if (r.ok) {
                Button useBtn = UiKit.pillButton(this, "Use", UiKit.CYAN, UiKit.BG);
                useBtn.setTextSize(12);
                useBtn.setMinHeight(UiKit.dp(this, 32));
                useBtn.setMinimumHeight(UiKit.dp(this, 32));
                useBtn.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 2), UiKit.dp(this, 10), UiKit.dp(this, 2));
                useBtn.setOnClickListener(v -> {
                    copyIntoActive(r.config);
                    lastMeasuredRtMs = r.medianRtMs;
                    updateLatencyBadge(r.medianRtMs);
                    applyActiveEngineAsync(false);
                    selectTab(0);
                });
                rowView.addView(useBtn);
            }

            rowView.setOnClickListener(v -> {
                if (r.lastTrialJson != null) {
                    correlogramView.setTrialJson(r.lastTrialJson);
                    decompView.setDecomposition(r.ok ? r.medianRtMs : 0, r.lOutMs, r.lInMs, r.airMs, r.uMs,
                        r.lastTrialJson.optBoolean("ts_valid", false), r.ok ? r.verdict : r.error);
                }
            });
            resultsTableContainer.addView(rowView);
        }
    }

    private void runSelfTestAsync() {
        testerProgressTv.setText("Running native C++ FFT digital + synthetic car cabin self-test...");
        new Thread(() -> {
            String js = NativeAudioEngine.nativeRunDigitalSelfTest();
            mainHandler.post(() -> {
                try {
                    JSONObject j = new JSONObject(js);
                    testerProgressTv.setText(String.format(Locale.US,
                        "SELF-TEST %s | Digital: %.3f/%.0f samp | Synthetic Cabin: FA=%.3fms (true %.3f) MAX=%.3fms | FFT=%.1fms",
                        j.optBoolean("passed") ? "PASS" : "FAIL",
                        j.optDouble("digital_measured"), j.optDouble("digital_expected"),
                        j.optDouble("cabin_fa_ms"), j.optDouble("cabin_true_ms"),
                        j.optDouble("cabin_max_ms"), j.optDouble("analysis_ms")));
                } catch (Exception e) {
                    testerProgressTv.setText("Self-test error: " + e.getMessage());
                }
            });
        }).start();
    }

    // ==================== METERS, TELEMETRY & DIAGNOSTICS ====================

    private void updateLiveMeters() {
        NativeAudioEngine.nativeGetMeters(meterBuf);
        if (currentTab == 0 && vuMeterView != null) {
            vuMeterView.setLevels(meterBuf[0], meterBuf[2]);
            boolean gateOpen = meterBuf[4] > 0.5f;
            boolean howling = meterBuf[5] > 0.5f;
            boolean muted = meterBuf[6] > 0.5f;
            String howlTxt = muted ? "MUTED (HOWL/PANIC)" : (howling ? "HOWL DUCK!" : "OK");
            liveGateHowlTv.setText(String.format(Locale.US,
                "GATE: %s  |  HOWL: %s  |  XRUN: %.0f/%.0f  |  RING: %.1fms",
                gateOpen ? "OPEN" : "closed", howlTxt, meterBuf[7], meterBuf[8], meterBuf[9]));
            liveGateHowlTv.setTextColor(muted ? UiKit.RED : (howling ? UiKit.AMBER : UiKit.TEXT));
        }
    }

    private void updateLatencyBadge(double ms) {
        if (ms < 0) return;
        String tag;
        int col;
        if (ms < 20.0) { tag = "GREAT"; col = UiKit.GREEN; }
        else if (ms < 35.0) { tag = "OK"; col = UiKit.AMBER; }
        else if (ms < 70.0) { tag = "ECHO"; col = 0xFFFF8A00; }
        else { tag = "SLOW"; col = UiKit.RED; }
        headerLatencyBadge.setText(String.format(Locale.US, " %.0f ms %s ", ms, tag));
        headerLatencyBadge.setBackground(UiKit.roundedBg(this, col, 0, 10));
        headerLatencyBadge.setTextColor(col == UiKit.RED ? 0xFFFFFFFF : UiKit.BG);
    }

    private void refreshTelemetryUi() {
        if (telemetryTableTv == null) return;
        String raw = (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST)
            ? javaEngine.getTelemetryJson()
            : NativeAudioEngine.nativeGetTelemetryJson();
        try {
            JSONObject j = new JSONObject(raw);
            JSONObject a = j.optJSONObject("actual");
            JSONObject rt = j.optJSONObject("runtime");
            StringBuilder sb = new StringBuilder();
            sb.append("Backend:  ").append(j.optString("backend")).append("\n");
            sb.append("State:    open=").append(j.optBoolean("open"))
              .append("  running=").append(j.optBoolean("running"))
              .append(String.format(Locale.US, "  (%.0f ms)\n", j.optDouble("open_ms", 0)));
            String err = j.optString("error", "");
            if (!err.isEmpty()) sb.append("Note/Err: ").append(err).append("\n");
            if (a != null) {
                sb.append("\nFIELD          IN (ACTUAL)     OUT (ACTUAL)\n");
                sb.append("────────────────────────────────────────────\n");
                sb.append(String.format(Locale.US, "Sample Rate    %-14d  %d Hz\n", a.optInt("rate_in"), a.optInt("rate_out")));
                sb.append(String.format(Locale.US, "Burst Frames   %-14d  %d\n", a.optInt("burst_in"), a.optInt("burst_out")));
                sb.append(String.format(Locale.US, "Buffer Size    %-14d  %d (cap %d)\n", a.optInt("buf_in"), a.optInt("buf_out"), a.optInt("cap_out")));
                sb.append(String.format(Locale.US, "Perf Mode      %-14s  %s\n",
                    perfLabel(a.optInt("perf_in")), perfLabel(a.optInt("perf_out"))));
                sb.append(String.format(Locale.US, "Sharing        %-14s  %s\n",
                    a.optInt("sharing_in") == 0 ? "EXCLUSIVE" : "SHARED",
                    a.optInt("sharing_out") == 0 ? "EXCLUSIVE" : "SHARED"));
                sb.append(String.format(Locale.US, "MMAP Active    %-14s  %s\n",
                    a.optBoolean("mmap_in") ? "YES (MMAP)" : "no (legacy)",
                    a.optBoolean("mmap_out") ? "YES (MMAP)" : "no (legacy)"));
                sb.append(String.format(Locale.US, "Channels       %-14d  %d\n", a.optInt("ch_in"), a.optInt("ch_out")));
                sb.append(String.format(Locale.US, "Device ID      %-14d  %d\n", a.optInt("device_in"), a.optInt("device_out")));
                sb.append(String.format(Locale.US, "ADPF Hint      %s\n", a.optBoolean("adpf_active") ? "ACTIVE" : "unavailable"));
            }
            if (rt != null) {
                sb.append("\nRUNTIME\n");
                sb.append(String.format(Locale.US, "Reported Lat:  in=%.1f ms (%s)  out=%.1f ms (%s)\n",
                    rt.optDouble("rep_in_ms", -1), rt.optString("ts_source_in"),
                    rt.optDouble("rep_out_ms", -1), rt.optString("ts_source_out")));
                sb.append(String.format(Locale.US, "XRuns:         in=%d  out=%d\n", rt.optInt("xruns_in"), rt.optInt("xruns_out")));
                sb.append(String.format(Locale.US, "Ring / Drift:  %.1f ms   %+.1f ppm\n",
                    rt.optDouble("ring_fill_ms", 0), rt.optDouble("drift_ppm", 0)));
                sb.append(String.format(Locale.US, "USB Iso Pkts:  ok=%d  err=%d\n",
                    rt.optLong("usb_pkts_ok", 0), rt.optLong("usb_pkts_err", 0)));
                sb.append(String.format(Locale.US, "Callback:      period=%.1fms (max %.1f)  work=%.2fms\n",
                    rt.optDouble("cb_mean_ms", 0), rt.optDouble("cb_max_ms", 0), rt.optDouble("cb_work_max_ms", 0)));
            }
            telemetryTableTv.setText(sb.toString());
        } catch (Exception e) {
            telemetryTableTv.setText(raw);
        }
    }

    private static String perfLabel(int p) {
        if (p == 12) return "LOW_LATENCY";
        if (p == 10) return "NONE (SLOW!)";
        return "P" + p;
    }

    private void refreshDevicesAndUsb() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        List<String> inNames = new ArrayList<>();
        inDeviceIds.clear();
        inNames.add("Default Input");
        inDeviceIds.add(0);
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            inNames.add("id=" + d.getId() + " " + AudioDiagnostics.deviceTypeName(d.getType()) + " (" + d.getProductName() + ")");
            inDeviceIds.add(d.getId());
        }
        ArrayAdapter<String> inAd = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, inNames);
        inDeviceSpinner.setAdapter(inAd);

        List<String> outNames = new ArrayList<>();
        outDeviceIds.clear();
        outNames.add("Default Output");
        outDeviceIds.add(0);
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            outNames.add("id=" + d.getId() + " " + AudioDiagnostics.deviceTypeName(d.getType()) + " (" + d.getProductName() + ")");
            outDeviceIds.add(d.getId());
        }
        ArrayAdapter<String> outAd = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, outNames);
        outDeviceSpinner.setAdapter(outAd);

        usbLabStatusTv.setText(usbHelper.buildDiagnosticSummary());
    }

    private void requestFirstUsbPermission() {
        List<UsbDevice> list = usbHelper.listAudioDevices();
        if (list.isEmpty()) {
            toast("No USB Audio device detected. Plug a USB mic or USB DAC.");
            return;
        }
        usbHelper.requestPermission(list.get(0));
    }

    private void toggleAk7739Bypass() {
        if (!dspClient.isConnected()) {
            toast("com.syu.ms.sound not connected (not on DUDU7?)");
            return;
        }
        if (dspClient.isNeutralActive()) {
            dspClient.restoreBackup(() -> {
                activeConfig.ak7739Bypass = false;
                akBypassBtn.setText("AK7739 DSP: Normal");
                akBypassBtn.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, 0, 10));
                akBypassBtn.setTextColor(UiKit.TEXT);
                toast("AK7739 Time Alignment & EQ restored");
            });
        } else {
            dspClient.applyNeutralMinLatency(() -> {
                activeConfig.ak7739Bypass = true;
                akBypassBtn.setText("AK7739 DSP: NEUTRAL");
                akBypassBtn.setBackground(UiKit.roundedBg(this, UiKit.AMBER, 0, 10));
                akBypassBtn.setTextColor(UiKit.BG);
                toast("AK7739 TA=0 & EQ/Surround bypassed");
            });
        }
    }

    private void refreshDiagnostics() {
        new Thread(() -> {
            JSONObject j = AudioDiagnostics.collectJson(this, usbHelper, dspClient);
            String txt = AudioDiagnostics.formatHumanReport(j);
            mainHandler.post(() -> {
                lastDiagJson = j;
                diagBodyTv.setText(txt);
                JSONObject f = j.optJSONObject("features");
                JSONObject am = j.optJSONObject("audio_manager");
                if (f != null && am != null) {
                    diagChipsTv.setText(String.format(Locale.US,
                        "LOW_LATENCY:%s  PRO:%s  UNPROC:%s  USB_HOST:%s  MMAP_API:%s  |  Native: %s Hz / %s frames",
                        f.optBoolean("low_latency") ? "YES" : "NO",
                        f.optBoolean("pro_audio") ? "YES" : "NO",
                        am.optString("support_unprocessed", "?"),
                        f.optBoolean("usb_host") ? "YES" : "NO",
                        f.optBoolean("aaudio_mmap_dlsym") ? "YES" : "NO",
                        am.optString("output_sample_rate", "?"),
                        am.optString("output_frames_per_buffer", "?")));
                }
            });
        }).start();
    }

    private void exportDiagnosticsJson() {
        if (lastDiagJson == null) { toast("Refreshing first..."); refreshDiagnostics(); return; }
        String path = SweepRunner.saveToDownloadsAndAppDir(this, "dudu_karaoke_diagnostics.json",
            "application/json", lastDiagJson.toString());
        toast("Diagnostics exported to " + path);
    }

    private void rebuildQuickPresets() {
        quickConfigs.clear();
        quickLabels.clear();

        // Add top sweep results first!
        List<SweepRunner.SweepRow> okRows = new ArrayList<>();
        for (SweepRunner.SweepRow r : sweepRows) if (r.ok) okRows.add(r);
        okRows.sort((a, b) -> Double.compare(a.medianRtMs, b.medianRtMs));
        for (int i = 0; i < Math.min(5, okRows.size()); i++) {
            SweepRunner.SweepRow r = okRows.get(i);
            quickConfigs.add(r.config.copy());
            quickLabels.add(String.format(Locale.US, "★ %.0fms %s (%s)", r.medianRtMs, r.id, r.label));
        }

        // Default built-in presets
        EngineConfig p1 = new EngineConfig();
        quickConfigs.add(p1);
        quickLabels.add("AAudio Excl · VOICE_PERF · GAME");

        EngineConfig p2 = new EngineConfig();
        p2.topology = EngineConfig.TOPO_FULL_DUPLEX;
        quickConfigs.add(p2);
        quickLabels.add("AAudio Full-Duplex (1-CB)");

        EngineConfig p3 = new EngineConfig();
        p3.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
        quickConfigs.add(p3);
        quickLabels.add("Direct USB UAC → Car Speakers");

        EngineConfig p4 = new EngineConfig();
        p4.backend = EngineConfig.BACKEND_OPENSL;
        quickConfigs.add(p4);
        quickLabels.add("OpenSL ES Fast (2-buf)");

        EngineConfig p5 = new EngineConfig();
        p5.backend = EngineConfig.BACKEND_JAVA_FAST;
        quickConfigs.add(p5);
        quickLabels.add("Java AudioTrack LL + AudioRecord");

        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, quickLabels);
        quickEngineSpinner.setAdapter(ad);
    }

    private void copyIntoActive(EngineConfig src) {
        activeConfig.backend = src.backend;
        activeConfig.topology = src.topology;
        activeConfig.perfMode = src.perfMode;
        activeConfig.sharingMode = src.sharingMode;
        activeConfig.mmapPolicy = src.mmapPolicy;
        activeConfig.inputPreset = src.inputPreset;
        activeConfig.outputUsage = src.outputUsage;
        activeConfig.sampleRate = src.sampleRate;
        activeConfig.format = src.format;
        activeConfig.inChannels = src.inChannels;
        activeConfig.outChannels = src.outChannels;
        activeConfig.bufferBursts = src.bufferBursts;
        activeConfig.inDeviceId = src.inDeviceId;
        activeConfig.outDeviceId = src.outDeviceId;
        activeConfig.usbReapInCallback = src.usbReapInCallback;
        headerEngineTv.setText(activeConfig.shortSummary());
    }

    // ==================== SYU AK7739 CALLBACKS ====================

    @Override
    public void onDspConnectionChanged(boolean connected) {
        String status = connected ? "AK7739 / com.syu.ms: CONNECTED" : "AK7739 / com.syu.ms: not available on this device";
        if (diagDspTv != null) diagDspTv.setText(status);
    }

    @Override
    public void onDspStateUpdated(DspSnapshot live) {
        String summary = String.format(Locale.US, "AK7739 (mod=%d) | MicPreamp(C=93)=%d dB | %s",
            live.getModuleId(), live.getMicGainDb(), live.taSummary());
        if (diagDspTv != null) diagDspTv.setText(summary);
        if (akMicGainLabel != null) akMicGainLabel.setText("\nAK7739 HW Mic Preamp (C=93): " + live.getMicGainDb() + " dB");
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            toast("Copied " + label + " to clipboard");
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
